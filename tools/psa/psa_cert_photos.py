#!/usr/bin/env python3
"""
PSA's own photos of certified cards, through the official PSA Public API.

    export PSA_API_TOKEN=...
    python3 tools/psa/psa_cert_photos.py --check 12345678       # does the token work? what comes back?
    python3 tools/psa/psa_cert_photos.py --certs certs.txt --out samples/psa

--certs takes a file with one PSA cert number per line (anything after the
number is ignored). Each cert costs two API calls (cert details, then
images), so the free daily allowance (25 calls) covers about 12 certs; the script stops
cleanly when PSA says the quota is used up and skips certs it already has on
the next run.

Output: <out>/<grade>/<cert>.jpg (front) and <out>/backs/<cert>.jpg, plus
<out>/certs.csv (cert, grade, card grade text, category, subject, year).
The <grade>/ folders are what `tools:run crops` reads.
"""
from __future__ import annotations

import argparse
import csv
import io
import os
import re
import sys
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "dataset"))
from pull_dataset import PsaQuotaExceeded, find_image_urls, grade_folder, psa_get, verify_cert  # noqa: E402


def fetch(url: str) -> bytes | None:
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "pokegrade-dataset/1.0"})
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.read()
    except Exception as e:  # noqa: BLE001
        print(f"    image download failed: {e}")
        return None


def size_of(data: bytes) -> str:
    try:
        from PIL import Image
        w, h = Image.open(io.BytesIO(data)).size
        return f"{w}x{h}"
    except Exception:  # noqa: BLE001
        return f"{len(data) // 1024} KB"


def check(cert: str, token: str) -> None:
    print(f"Looking up cert {cert}…")
    try:
        info = verify_cert(cert, token, {})
    except PsaQuotaExceeded as e:
        sys.exit(f"Token works, but today's quota is used up: {e}")
    except Exception as e:  # noqa: BLE001
        sys.exit(f"Cert lookup failed: {e}\n(HTTP 401/403 means the token isn't accepted.)")
    print("Token accepted.")
    if not info["found"]:
        print("PSA has no cert with that number (the token still works). Try a real cert number.")
        return
    print(f"  {info.get('year')} {info.get('brand')} {info.get('subject')} #{info.get('cardNumber')}"
          f" | {info.get('category')} | grade: {info.get('cardGrade')}")
    imgs = psa_get(f"/cert/GetImagesByCertNumber/{cert}", token)
    urls = find_image_urls(imgs)
    print(f"  images: {len(urls)}")
    for url, side in urls:
        data = fetch(url)
        print(f"    {side or 'unknown side'}: {size_of(data) if data else 'download failed'}")


def collect(certs: list[str], token: str, out: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    index = out / "certs.csv"
    done: dict[str, dict] = {}
    if index.exists():
        with index.open(newline="", encoding="utf-8") as f:
            done = {r["cert"]: r for r in csv.DictReader(f)}
    todo = [c for c in certs if c not in done]
    print(f"{len(certs)} certs, {len(done)} already collected, {len(todo)} to fetch")
    try:
        for cert in todo:
            info = verify_cert(cert, token, {})
            row = {"cert": cert, "grade": "", "card_grade": info.get("cardGrade") or "",
                   "category": info.get("category") or "", "subject": info.get("subject") or "",
                   "year": info.get("year") or ""}
            if info["found"] and info.get("grade"):
                row["grade"] = f"{info['grade']:g}"
                urls = find_image_urls(psa_get(f"/cert/GetImagesByCertNumber/{cert}", token))
                for url, side in urls:
                    data = fetch(url)
                    if not data or len(data) < 5000:
                        continue
                    if side == "back":
                        dest = out / "backs" / f"{cert}.jpg"
                    else:
                        dest = out / grade_folder(info["grade"]) / f"{cert}.jpg"
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    dest.write_bytes(data)
            print(f"  {cert}: {row['card_grade'] or 'not found / no grade'} {row['subject']}")
            done[cert] = row
    except PsaQuotaExceeded:
        print("PSA's daily quota is used up: stopping. Run again tomorrow to continue.")
    finally:
        with index.open("w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=["cert", "grade", "card_grade", "category", "subject", "year"])
            w.writeheader()
            w.writerows(done.values())
    fronts = sum(1 for _ in out.glob("*/*.jpg")) - sum(1 for _ in (out / "backs").glob("*.jpg"))
    print(f"Done: {fronts} graded fronts in {out}")


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--check", metavar="CERT", help="look up one cert and report what comes back")
    ap.add_argument("--certs", help="file with one cert number per line")
    ap.add_argument("--out", default="samples/psa")
    a = ap.parse_args()
    token = os.environ.get("PSA_API_TOKEN")
    if not token:
        sys.exit("Set PSA_API_TOKEN.")
    if a.check:
        check(a.check, token)
    elif a.certs:
        certs = []
        for line in Path(a.certs).read_text().splitlines():
            m = re.match(r"\s*(\d{6,10})\b", line)
            if m:
                certs.append(m.group(1))
        collect(list(dict.fromkeys(certs)), token, out=Path(a.out))
    else:
        ap.error("use --check CERT or --certs FILE")


if __name__ == "__main__":
    main()
