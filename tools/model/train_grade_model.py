#!/usr/bin/env python3
"""
Trains PokéGrade's grading model: a small image model that looks at the card
(cut out of the photo by the app's own outline finder) and predicts the grade
a professional grader gave it.

    ./gradlew :tools:run --args="crops samples/ebay   --out samples/crops/ebay"
    ./gradlew :tools:run --args="crops samples/graded --out samples/crops/dataset"
    python tools/model/train_grade_model.py samples/crops/ebay samples/crops/dataset --out build/grade-model

Each crops folder holds cards/*.jpg and crops.csv (file, grade, source,
measured, measured_low, measured_high, ...), written by the tools CLI.

How it works
- MobileNetV3-Small (ImageNet weights), input 256 x 358 (card shape).
- Output: one probability per grade 1..10. Training targets are soft: a bell
  curve around the real grade, so predicting 8 for a 9 costs less than 3.
- Photos are split by source photo into train 70% / validation 15% / test 15%.
  The test photos are never used for training or tuning.
- The app blends the model with its measured grade. The blend weight is
  chosen on the validation photos; the test photos then show whether the
  measured grade, the model or the blend is closest to the real grades.

Output (--out):
    grade_model.tflite   the model (float input 0-255 RGB, output 10 probabilities)
    grade_model.json     settings the app reads (input size, grades, blend weight, test results)
    report.md            test-set results, measured vs model vs blend
    test_predictions.csv per test photo
"""
from __future__ import annotations

import argparse
import csv
import datetime
import hashlib
import json
import math
import os
import sys
from pathlib import Path

import numpy as np

os.environ.setdefault("TF_CPP_MIN_LOG_LEVEL", "2")
import tensorflow as tf  # noqa: E402
import keras  # noqa: E402

GRADES = np.arange(1, 11, dtype=np.float32)
W, H = 256, 358
SIGMA = 0.8


# ------------------------------------------------------------------ data

def load_rows(dirs: list[str]) -> list[dict]:
    rows = []
    for d in dirs:
        p = Path(d) / "crops.csv"
        if not p.exists():
            print(f"skip {d}: no crops.csv", file=sys.stderr)
            continue
        with p.open(newline="", encoding="utf-8") as f:
            for r in csv.DictReader(f):
                r["path"] = str(Path(d) / r["file"])
                r["grade"] = float(r["grade"])
                r["measured"] = float(r["measured"])
                r["measured_low"] = float(r["measured_low"])
                r["measured_high"] = float(r["measured_high"])
                r["key"] = f"{d}:{r['source']}"
                if 1 <= r["grade"] <= 10:
                    rows.append(r)
    return rows


def split_of(key: str) -> str:
    h = int(hashlib.sha1(key.encode()).hexdigest()[:8], 16) % 100
    return "train" if h < 70 else "val" if h < 85 else "test"


def soft_target(g: float) -> np.ndarray:
    t = np.exp(-0.5 * ((GRADES - g) / SIGMA) ** 2)
    return (t / t.sum()).astype(np.float32)


def read_image(path):
    img = tf.io.decode_jpeg(tf.io.read_file(path), channels=3)
    return tf.image.resize(img, (H, W))


def augment(img):
    # Photos differ in light, colour, sharpness and framing; grades don't.
    img = tf.image.random_brightness(img, 25.0)
    img = tf.image.random_contrast(img, 0.8, 1.2)
    img = tf.image.random_saturation(img, 0.8, 1.2)
    # Slight framing jitter: the outline finder is a few pixels off at times.
    pad = 8
    img = tf.image.resize_with_crop_or_pad(img, H + 2 * pad, W + 2 * pad)
    img = tf.image.random_crop(img, (H, W, 3))
    # Cards may be photographed upside down; 180° keeps the card shape.
    img = tf.cond(tf.random.uniform(()) < 0.5, lambda: tf.image.rot90(img, 2), lambda: img)
    return tf.clip_by_value(img, 0.0, 255.0)


def dataset(rows, training: bool, batch: int, weights: dict | None = None):
    paths = [r["path"] for r in rows]
    targets = np.stack([soft_target(r["grade"]) for r in rows])
    w = np.array([weights[r["grade"]] if weights else 1.0 for r in rows], dtype=np.float32)
    ds = tf.data.Dataset.from_tensor_slices((paths, targets, w))
    if training:
        ds = ds.shuffle(len(rows), reshuffle_each_iteration=True)
    ds = ds.map(lambda p, t, w: (read_image(p), t, w), num_parallel_calls=tf.data.AUTOTUNE)
    if training:
        ds = ds.map(lambda x, t, w: (augment(x), t, w), num_parallel_calls=tf.data.AUTOTUNE)
    return ds.batch(batch).prefetch(tf.data.AUTOTUNE)


# ------------------------------------------------------------------ model

def build_model(pretrained: bool = True) -> tuple[keras.Model, keras.Model]:
    base = keras.applications.MobileNetV3Small(
        input_shape=(H, W, 3), include_top=False, weights="imagenet" if pretrained else None,
        include_preprocessing=True, minimalistic=False)
    inp = keras.Input((H, W, 3), name="card")
    x = base(inp)
    x = keras.layers.GlobalAveragePooling2D()(x)
    x = keras.layers.Dropout(0.3)(x)
    out = keras.layers.Dense(len(GRADES), activation="softmax", name="grade")(x)
    return keras.Model(inp, out), base


def expected(p: np.ndarray) -> np.ndarray:
    return p @ GRADES


def quantile(p: np.ndarray, q: float) -> np.ndarray:
    return GRADES[np.argmax(np.cumsum(p, axis=1) >= q - 1e-6, axis=1)]


# ------------------------------------------------------------------ metrics (same as GradeAccuracy.kt)

def metrics(app: np.ndarray, truth: np.ndarray, low: np.ndarray, high: np.ndarray) -> dict:
    err = app - truth
    half = truth % 1 != 0
    rounded = np.where(half, np.round(app * 2) / 2, np.round(app))
    corr = float(np.corrcoef(app, truth)[0, 1]) if len(app) > 2 and app.std() > 0 and truth.std() > 0 else 0.0
    return {
        "n": int(len(app)),
        "exact": float(np.mean(rounded == truth)),
        "within_half": float(np.mean(np.abs(err) <= 0.5)),
        "within_one": float(np.mean(np.abs(err) <= 1.0)),
        "within_two": float(np.mean(np.abs(err) <= 2.0)),
        "range_hit": float(np.mean((truth >= low) & (truth <= high))),
        "mae": float(np.mean(np.abs(err))),
        "bias": float(np.mean(err)),
        "correlation": corr,
    }


def half_step(v):
    return np.clip(np.round(v * 2) / 2, 1, 10)


def blend(rows, p, w):
    m = np.array([r["measured"] for r in rows])
    lo = np.array([r["measured_low"] for r in rows])
    hi = np.array([r["measured_high"] for r in rows])
    g = half_step(m * (1 - w) + expected(p) * w)
    low = np.minimum(np.floor((lo * (1 - w) + quantile(p, 0.15) * w) * 2) / 2, g)
    high = np.maximum(np.ceil((hi * (1 - w) + quantile(p, 0.85) * w) * 2) / 2, g)
    return g, low, high


def report_md(results: dict, counts: dict, title: str) -> str:
    def pct(v):
        return f"{round(v * 100)}%"
    names = [("measured", "Measured (current app)"), ("model", "Trained model alone"), ("blend", "**Blend (what the app will use)**")]
    lines = [f"## {title}", "",
             f"Photos: {counts['train']} training, {counts['val']} validation, **{counts['test']} test** "
             "(test photos were never used for training or tuning).", "",
             "| Measure | " + " | ".join(n for _, n in names) + " |",
             "|---|" + "---|" * len(names)]
    rows = [("Exact grade", "exact", pct), ("Within 0.5", "within_half", pct), ("**Within 1 grade**", "within_one", pct),
            ("Within 2 grades", "within_two", pct), ("Real grade inside likely range", "range_hit", pct),
            ("Average error", "mae", lambda v: f"{v:.2f}"), ("Bias (+ = too high)", "bias", lambda v: f"{v:+.2f}"),
            ("Correlation", "correlation", lambda v: f"{v:.2f}")]
    for label, key, fmt in rows:
        lines.append(f"| {label} | " + " | ".join(fmt(results[k][key]) for k, _ in names) + " |")
    lines += ["", f"Blend weight (share from the model, chosen on validation photos): **{results['weight']:.2f}**"]
    lines += ["", "### Test photos by real grade", "", "| Real | Photos | Measured avg | Model avg | Blend avg |", "|---|---|---|---|---|"]
    for g, d in sorted(results["by_grade"].items(), key=lambda kv: -float(kv[0])):
        lines.append(f"| {float(g):g} | {d['n']} | {d['measured']:.1f} | {d['model']:.1f} | {d['blend']:.1f} |")
    return "\n".join(lines) + "\n"


# ------------------------------------------------------------------ main

def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("crops", nargs="+", help="folders written by `tools:run crops`")
    ap.add_argument("--out", default="build/grade-model")
    ap.add_argument("--epochs", type=int, default=40)
    ap.add_argument("--batch", type=int, default=32)
    ap.add_argument("--no-pretrained", action="store_true", help="random start (offline tests only)")
    ap.add_argument("--title", default="Trained grading model")
    ap.add_argument("--trained-on", default="")
    a = ap.parse_args()

    tf.keras.utils.set_random_seed(7)
    rows = load_rows(a.crops)
    parts = {s: [r for r in rows if split_of(r["key"]) == s] for s in ("train", "val", "test")}
    counts = {s: len(v) for s, v in parts.items()}
    print(f"{len(rows)} card photos: {counts}")
    grade_counts = {}
    for r in parts["train"]:
        grade_counts[r["grade"]] = grade_counts.get(r["grade"], 0) + 1
    print("training photos per grade:", dict(sorted(grade_counts.items())))
    if counts["train"] < 50 or counts["val"] < 10 or counts["test"] < 10:
        sys.exit("Not enough photos to train (need at least ~100 with a clean outline).")

    # Rare grades count more, so the model doesn't just predict the common ones.
    mean_count = np.mean(list(grade_counts.values()))
    weights = {g: float(np.clip(mean_count / c, 0.3, 4.0)) for g, c in grade_counts.items()}
    for r in parts["val"] + parts["test"]:
        weights.setdefault(r["grade"], 1.0)

    train = dataset(parts["train"], True, a.batch, weights)
    val = dataset(parts["val"], False, a.batch)
    model, base = build_model(not a.no_pretrained)
    loss = keras.losses.KLDivergence()

    # Stage 1: only the new output layer learns; stage 2: the top of the backbone too.
    head_epochs = max(1, a.epochs // 5)
    base.trainable = False
    model.compile(keras.optimizers.Adam(1e-3), loss)
    model.fit(train, validation_data=val, epochs=head_epochs, verbose=2)
    base.trainable = True
    for layer in base.layers[: int(len(base.layers) * 0.6)]:
        layer.trainable = False
    for layer in base.layers:
        if isinstance(layer, keras.layers.BatchNormalization):
            layer.trainable = False
    model.compile(keras.optimizers.Adam(1e-4), loss)
    stop = keras.callbacks.EarlyStopping(patience=8, restore_best_weights=True)
    model.fit(train, validation_data=val, epochs=a.epochs - head_epochs, verbose=2, callbacks=[stop])

    def predict(rs):
        return model.predict(dataset(rs, False, a.batch), verbose=0)

    pv, pt = predict(parts["val"]), predict(parts["test"])
    vt = np.array([r["grade"] for r in parts["val"]])
    best_w = min(np.linspace(0, 1, 21), key=lambda w: np.mean(np.abs(blend(parts["val"], pv, w)[0] - vt)))

    test = parts["test"]
    truth = np.array([r["grade"] for r in test])
    measured = np.array([r["measured"] for r in test])
    m_lo = np.array([r["measured_low"] for r in test])
    m_hi = np.array([r["measured_high"] for r in test])
    model_g = expected(pt)
    b_g, b_lo, b_hi = blend(test, pt, best_w)
    results = {
        "measured": metrics(measured, truth, m_lo, m_hi),
        "model": metrics(model_g, truth, quantile(pt, 0.15), quantile(pt, 0.85)),
        "blend": metrics(b_g, truth, b_lo, b_hi),
        "weight": float(best_w),
        "by_grade": {},
    }
    for g in sorted(set(truth)):
        i = truth == g
        results["by_grade"][str(g)] = {"n": int(i.sum()), "measured": float(measured[i].mean()),
                                       "model": float(model_g[i].mean()), "blend": float(b_g[i].mean())}
    better = results["blend"]["mae"] < results["measured"]["mae"] and best_w > 0
    results["better_than_measured"] = bool(better)

    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    md = report_md(results, counts, a.title)
    md += ("\n**The blend beats the measured grade on the test photos.**\n" if better else
           "\n**The model does not beat the measured grade yet**: it won't be published. More photos should help.\n")
    (out / "report.md").write_text(md, encoding="utf-8")
    (out / "results.json").write_text(json.dumps(results, indent=2))
    with (out / "test_predictions.csv").open("w", newline="") as f:
        w = csv.writer(f)
        w.writerow(["source", "real", "measured", "model", "blend"] + [f"p{int(g)}" for g in GRADES])
        for r, mg, bg, p in zip(test, model_g, b_g, pt):
            w.writerow([r["source"], r["grade"], r["measured"], round(float(mg), 2), bg] + [round(float(x), 3) for x in p])

    # TFLite with weights stored as int8 (about 4x smaller, near-identical output).
    conv = tf.lite.TFLiteConverter.from_keras_model(model)
    conv.optimizations = [tf.lite.Optimize.DEFAULT]
    tfl = conv.convert()
    (out / "grade_model.tflite").write_bytes(tfl)

    # The exported model must give what Keras gives.
    interp = tf.lite.Interpreter(model_content=tfl)
    interp.allocate_tensors()
    inp, outp = interp.get_input_details()[0], interp.get_output_details()[0]
    sample = next(iter(dataset(test[:4], False, 4)))[0].numpy()
    lite = []
    for x in sample:
        interp.set_tensor(inp["index"], x[None].astype(np.float32))
        interp.invoke()
        lite.append(interp.get_tensor(outp["index"])[0])
    drift = float(np.abs(expected(np.array(lite)) - expected(model.predict(sample, verbose=0))).max())
    print(f"TFLite vs Keras: largest grade difference {drift:.3f}")
    if drift > 0.25:
        sys.exit("The exported model disagrees with the trained one.")

    info = {
        "version": 1, "input_width": W, "input_height": H, "grades": GRADES.tolist(),
        "blend_weight": round(float(best_w), 2), "built": datetime.date.today().isoformat(),
        "trained_on": a.trained_on or f"{len(rows)} graded card photos",
        "test": {k: round(v, 3) for k, v in results["blend"].items() if k != "n"},
    }
    (out / "grade_model.json").write_text(json.dumps(info, indent=2))
    print(md)
    print(f"wrote {out}/grade_model.tflite ({len(tfl) / 1e6:.1f} MB)")


if __name__ == "__main__":
    main()
