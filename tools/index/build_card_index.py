#!/usr/bin/env python3
"""
Builds the picture index the app uses to recognise cards from a photo.

For every card it downloads the official image, computes two image
fingerprints with the same MediaPipe embedder model the app runs
(app/src/main/assets/card_embedder.tflite): one of the whole card and one of
the artwork area. The fingerprints are compressed with PCA to 256 numbers,
stored as int8, and written with the card details to a gzip file.

    python tools/index/build_card_index.py pokemon --out pokemon_index.bin.gz
    python tools/index/build_card_index.py magic   --out magic_index.bin.gz

Pokémon cards come from the PokemonTCG/pokemon-tcg-data repository (English
prints); Magic artworks from Scryfall's "unique artwork" bulk file.

File format (little-endian, inside gzip):
    "PGCI" u16 version=1, u16 views, u32 count, u16 dim, u16 k
    per view: f32[4] crop (left, top, right, bottom as fractions),
              f32[dim] mean, f32[k*dim] components
    i8[count * views * k] fingerprints (card-major)
    u32 length + UTF-8 JSON {"game", "model", "built", "fields", "entries": [[...], ...]}
"""
import argparse
import concurrent.futures as cf
import datetime
import gzip
import io
import json
import os
import struct
import sys
import time
import urllib.request

import numpy as np
from PIL import Image

import mediapipe as mp
from mediapipe.tasks import python as mpt
from mediapipe.tasks.python import vision

UA = {"User-Agent": "PokeGrade-index-builder/1.0", "Accept": "*/*"}
# Same boxes the app crops (CardIndex.kt). Full card, then the artwork area.
VIEWS = [(0.0, 0.0, 1.0, 1.0), (0.08, 0.10, 0.92, 0.55)]
K = 256
REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
DEFAULT_MODEL = os.path.join(REPO_ROOT, "app", "src", "main", "assets", "card_embedder.tflite")


def http(url, attempts=4):
    for i in range(attempts):
        try:
            return urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60).read()
        except Exception:
            if i == attempts - 1:
                raise
            time.sleep(2 ** i)


# ------------------------------------------------------------------ sources

def pokemon_cards():
    """English Pokémon cards: (fields, image url)."""
    base = "https://raw.githubusercontent.com/PokemonTCG/pokemon-tcg-data/master/"
    sets = {s["id"]: s for s in json.loads(http(base + "sets/en.json"))}
    out = []
    for sid, s in sets.items():
        try:
            cards = json.loads(http(base + f"cards/en/{sid}.json"))
        except Exception as e:
            print(f"skip set {sid}: {e}", file=sys.stderr)
            continue
        for c in cards:
            img = (c.get("images") or {}).get("small")
            if not img:
                continue
            out.append(([c["name"], c.get("number", ""), s["name"], sid, str(s.get("printedTotal", "")),
                         c.get("hp", ""), img], img))
    return out


def magic_cards(bulk_file=None):
    """One entry per Magic artwork: (fields, image url)."""
    if bulk_file is None:
        meta = json.loads(http("https://api.scryfall.com/bulk-data"))
        uri = next(d for d in meta["data"] if d["type"] == "unique_artwork")
        uri = uri.get("jsonl_download_uri") or uri["download_uri"]
        raw = http(uri)
        text = gzip.decompress(raw).decode() if uri.endswith(".gz") else raw.decode()
    else:
        opener = gzip.open if bulk_file.endswith(".gz") else open
        with opener(bulk_file, "rt") as f:
            text = f.read()
    text = text.strip()
    objs = json.loads(text) if text.startswith("[") else [json.loads(l) for l in text.splitlines() if l.strip()]
    out = []
    for o in objs:
        if o.get("digital") or o.get("layout") in ("art_series", "token", "double_faced_token", "emblem"):
            continue
        uris = o.get("image_uris") or ((o.get("card_faces") or [{}])[0].get("image_uris"))
        if not uris or not uris.get("normal"):
            continue
        out.append(([o["name"], o.get("collector_number", ""), o.get("set_name", ""), o.get("set", ""), "", "",
                     uris.get("small") or uris["normal"], o["id"]], uris["normal"]))
    return out


FIELDS = {
    "pokemon": ["name", "number", "set_name", "set_id", "set_total", "hp", "image"],
    "magic": ["name", "number", "set_name", "set_code", "set_total", "hp", "image", "scryfall_id"],
}


# ------------------------------------------------------------------ embedding

class Embedder:
    def __init__(self, model):
        opts = vision.ImageEmbedderOptions(base_options=mpt.BaseOptions(model_asset_path=model),
                                           l2_normalize=True, quantize=False)
        self.e = vision.ImageEmbedder.create_from_options(opts)

    def one(self, pil):
        arr = np.ascontiguousarray(np.asarray(pil.convert("RGB")))
        r = self.e.embed(mp.Image(image_format=mp.ImageFormat.SRGB, data=arr))
        return np.asarray(r.embeddings[0].embedding, dtype=np.float32)

    def views(self, pil):
        w, h = pil.size
        out = []
        for (l, t, r, b) in VIEWS:
            crop = pil if (l, t, r, b) == (0, 0, 1, 1) else pil.crop((round(l * w), round(t * h), round(r * w), round(b * h)))
            out.append(self.one(crop))
        return out


def build(game, entries, model, out_path, workers, limit=None):
    if limit:
        entries = entries[:limit]
    emb = Embedder(model)
    meta, vecs = [], [[] for _ in VIEWS]
    t0 = time.time()

    def fetch(e):
        try:
            return e, Image.open(io.BytesIO(http(e[1]))).convert("RGB")
        except Exception as ex:
            return e, ex

    failed = 0
    with cf.ThreadPoolExecutor(workers) as ex:
        for i, (e, img) in enumerate(ex.map(fetch, entries)):
            if isinstance(img, Exception):
                failed += 1
                continue
            for v, x in zip(vecs, emb.views(img)):
                v.append(x)
            meta.append(e[0])
            if (i + 1) % 1000 == 0:
                print(f"{i + 1}/{len(entries)} cards, {time.time() - t0:.0f}s", flush=True)
    n = len(meta)
    print(f"embedded {n} cards ({failed} failed) in {time.time() - t0:.0f}s")
    if n < 16:
        sys.exit("too few cards for the index")
    k = min(K, n)

    dim = len(vecs[0][0])
    header = io.BytesIO()
    header.write(b"PGCI" + struct.pack("<HHIHH", 1, len(VIEWS), n, dim, k))
    codes = []
    for crop, v in zip(VIEWS, vecs):
        X = np.stack(v)
        mean = X.mean(0)
        comps = np.linalg.svd(X - mean, full_matrices=False)[2][:k].astype(np.float32)
        P = (X - mean) @ comps.T
        P /= np.linalg.norm(P, axis=1, keepdims=True) + 1e-9
        codes.append(np.clip(np.round(P * 127), -127, 127).astype(np.int8))
        header.write(struct.pack("<4f", *crop))
        header.write(mean.astype("<f4").tobytes())
        header.write(comps.astype("<f4").tobytes())
    body = np.concatenate(codes, axis=1).tobytes()  # card-major: view0 then view1 for each card
    info = json.dumps({
        "game": game, "model": os.path.basename(model), "built": datetime.date.today().isoformat(),
        "fields": FIELDS[game], "entries": meta,
    }, ensure_ascii=False, separators=(",", ":")).encode()
    with gzip.open(out_path, "wb", compresslevel=9) as f:
        f.write(header.getvalue())
        f.write(body)
        f.write(struct.pack("<I", len(info)))
        f.write(info)
    print(f"wrote {out_path}: {os.path.getsize(out_path) / 1e6:.1f} MB")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("game", choices=["pokemon", "magic"])
    ap.add_argument("--out", required=True)
    ap.add_argument("--model", default=DEFAULT_MODEL)
    ap.add_argument("--workers", type=int, default=16)
    ap.add_argument("--limit", type=int, help="only the first N cards (for testing)")
    ap.add_argument("--magic-bulk", help="a Scryfall unique_artwork file instead of downloading it")
    a = ap.parse_args()
    entries = pokemon_cards() if a.game == "pokemon" else magic_cards(a.magic_bulk)
    print(f"{len(entries)} {a.game} cards")
    build(a.game, entries, a.model, a.out, a.workers, a.limit)


if __name__ == "__main__":
    main()
