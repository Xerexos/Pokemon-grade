#!/usr/bin/env python3
"""
Builds PokéGrade's price history: one snapshot of every Pokémon card's market
prices per day, kept as a growing history per set, for the app's price charts.

    python tools/prices/price_history.py --state history.tar.gz --out build/price-history

Each run fetches today's TCGplayer (USD) and Cardmarket (EUR) prices for all
cards from the Pokémon TCG API (pokemontcg.io), adds them to the history in
--state (if it exists), and writes:

    <out>/history.tar.gz    the whole history, read back by the next run
    <out>/index.json        {"updated", "sets": {set id: {"name", "tcgdex", "file"}}}
    <out>/<set id>.json.gz  one file per set (what the app downloads)

Set file format (JSON, gzip):
    {"set": "sv3pt5", "name": "151", "updated": "2026-12-11",
     "cards": {"199": {"tcgplayer:holofoil": [[day, price], ...], "cardmarket": [...]}}}
day = days since 1970-01-01. A point is stored only when the price changes,
so the line is flat between points; "updated" is the last day checked.
Cardmarket's 30/7/1-day averages seed a card's first Cardmarket points (marked
in "seeded"), so charts show a trend from the first day.
"""
from __future__ import annotations

import argparse
import concurrent.futures as cf
import datetime
import gzip
import io
import json
import re
import sys
import tarfile
import time
import urllib.request
from pathlib import Path

API = "https://api.pokemontcg.io/v2"
TCGDEX_SETS = "https://api.tcgdex.net/v2/en/sets"
UA = {"User-Agent": "PokeGrade-prices/1.0", "Accept": "application/json"}


def http_json(url: str, attempts: int = 8):
    for i in range(attempts):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=120) as r:
                return json.load(r)
        except Exception as e:  # noqa: BLE001 - the API has frequent 5xx
            if i == attempts - 1:
                raise
            wait = min(60, 2 ** i)
            print(f"  retry in {wait}s ({e})", flush=True)
            time.sleep(wait)


SELECT = "id,number,set,tcgplayer,cardmarket"


def fetch_set(sid: str) -> list[dict]:
    """One set's cards; big pages first, smaller ones if the API keeps failing."""
    last = None
    for size in (250, 50, 10):
        try:
            cards, page = [], 1
            while True:
                d = http_json(f"{API}/cards?q=set.id:{sid}&page={page}&pageSize={size}&select={SELECT}", attempts=4)
                cards += d.get("data") or []
                if not d.get("data") or len(cards) >= (d.get("totalCount") or 0):
                    return cards
                page += 1
        except Exception as e:  # noqa: BLE001
            last = e
            print(f"  {sid}: failed with pages of {size} ({e})", flush=True)
    raise RuntimeError(f"{sid}: {last}")


def fetch_cards() -> tuple[list[dict], list[str]]:
    """Every card, set by set (one failing set doesn't stop the rest). Returns (cards, failed set ids)."""
    sets = http_json(f"{API}/sets?pageSize=250&select=id,name")["data"]
    print(f"{len(sets)} sets", flush=True)
    cards, failed = [], []
    with cf.ThreadPoolExecutor(4) as ex:
        futures = {ex.submit(fetch_set, s["id"]): s["id"] for s in sets}
        for i, f in enumerate(cf.as_completed(futures), 1):
            try:
                cards += f.result()
            except Exception as e:  # noqa: BLE001
                failed.append(futures[f])
                print(f"  skipped {e}", flush=True)
            if i % 25 == 0:
                print(f"  {i}/{len(sets)} sets, {len(cards)} cards", flush=True)
    return cards, failed


def norm_number(n: str) -> str:
    """'001' -> '1', 'TG05' -> 'TG5', 'SWSH050' -> 'SWSH50'; matches the app's normalisation."""
    m = re.match(r"^([A-Za-z]*)0*(\d+)(.*)$", n.strip())
    return f"{m.group(1).upper()}{m.group(2)}{m.group(3)}" if m else n.strip().upper()


def norm_name(s: str) -> str:
    return re.sub(r"[^a-z0-9]", "", s.lower().replace("&", "and"))


def today_prices(card: dict) -> dict[str, float]:
    out = {}
    for variant, p in ((card.get("tcgplayer") or {}).get("prices") or {}).items():
        v = p.get("market") or p.get("mid")
        if isinstance(v, (int, float)) and v > 0:
            out[f"tcgplayer:{variant}"] = round(float(v), 2)
    cm = (card.get("cardmarket") or {}).get("prices") or {}
    if isinstance(cm.get("trendPrice"), (int, float)) and cm["trendPrice"] > 0:
        out["cardmarket"] = round(float(cm["trendPrice"]), 2)
    if isinstance(cm.get("reverseHoloTrend"), (int, float)) and cm["reverseHoloTrend"] > 0:
        out["cardmarket:reverse"] = round(float(cm["reverseHoloTrend"]), 2)
    return out


def seed_points(card: dict, today: int) -> list[list]:
    """Cardmarket's rolling averages, as rough earlier points for a new card."""
    cm = (card.get("cardmarket") or {}).get("prices") or {}
    pts = []
    for key, back in (("avg30", 15), ("avg7", 4), ("avg1", 1)):
        v = cm.get(key)
        if isinstance(v, (int, float)) and v > 0:
            pts.append([today - back, round(float(v), 2)])
    return pts


def load_state(path: Path) -> dict[str, dict]:
    sets: dict[str, dict] = {}
    if not path.exists():
        return sets
    with tarfile.open(path, "r:gz") as tar:
        for m in tar.getmembers():
            if m.isfile() and m.name.endswith(".json"):
                d = json.load(tar.extractfile(m))
                sets[d["set"]] = d
    return sets


def update(sets: dict[str, dict], cards: list[dict], today: int) -> int:
    changed = 0
    for c in cards:
        s = c.get("set") or {}
        sid = s.get("id")
        if not sid:
            continue
        hist = sets.setdefault(sid, {"set": sid, "name": s.get("name", ""), "cards": {}})
        hist["name"] = s.get("name", hist.get("name", ""))
        num = norm_number(c.get("number", ""))
        entry = hist["cards"].setdefault(num, {})
        for series, price in today_prices(c).items():
            pts = entry.get(series)
            if pts is None:
                pts = seed_points(c, today) if series == "cardmarket" else []
                if pts:
                    hist.setdefault("seeded", {})[num] = True
                entry[series] = pts
            if not pts or pts[-1][1] != price:
                if pts and pts[-1][0] == today:
                    pts[-1][1] = price
                else:
                    pts.append([today, price])
                changed += 1
    return changed


def tcgdex_map(sets: dict[str, dict]) -> dict[str, str]:
    """Our set id -> TCGdex set id, matched by set name (the app looks cards up on TCGdex)."""
    try:
        tsets = http_json(TCGDEX_SETS, attempts=4)
    except Exception as e:  # noqa: BLE001
        print(f"TCGdex set list unavailable ({e}); the app will match by set name only")
        return {}
    by_name: dict[str, list[str]] = {}
    for t in tsets:
        by_name.setdefault(norm_name(t.get("name", "")), []).append(t["id"])
    out = {}
    for sid, h in sets.items():
        ids = by_name.get(norm_name(h.get("name", "")), [])
        if len(ids) == 1:
            out[sid] = ids[0]
        elif ids:  # same name in several eras: prefer the id that shares letters with ours
            out[sid] = max(ids, key=lambda t: len(set(t) & set(sid)))
    return out


def write(sets: dict[str, dict], out: Path, day: str) -> None:
    out.mkdir(parents=True, exist_ok=True)
    tmap = tcgdex_map(sets)
    index = {"updated": day, "sets": {}}
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w:gz") as tar:
        for sid, h in sorted(sets.items()):
            h["updated"] = day
            data = json.dumps(h, separators=(",", ":")).encode()
            info = tarfile.TarInfo(f"{sid}.json")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))
            (out / f"{sid}.json.gz").write_bytes(gzip.compress(data, 9))
            index["sets"][sid] = {"name": h.get("name", ""), "tcgdex": tmap.get(sid), "file": f"{sid}.json.gz"}
    (out / "history.tar.gz").write_bytes(buf.getvalue())
    (out / "index.json").write_text(json.dumps(index, separators=(",", ":"), ensure_ascii=False))


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--state", default="history.tar.gz", help="the previous run's history.tar.gz (missing = start fresh)")
    ap.add_argument("--out", default="build/price-history")
    ap.add_argument("--cards-json", help="use a saved card list instead of downloading (testing)")
    ap.add_argument("--day", help="pretend today is YYYY-MM-DD (testing)")
    a = ap.parse_args()

    day = datetime.date.fromisoformat(a.day) if a.day else datetime.datetime.now(datetime.timezone.utc).date()
    today = (day - datetime.date(1970, 1, 1)).days
    sets = load_state(Path(a.state))
    print(f"history: {len(sets)} sets")
    failed: list[str] = []
    if a.cards_json:
        cards = json.loads(Path(a.cards_json).read_text())
    else:
        cards, failed = fetch_cards()
        if len(cards) < 1000:
            sys.exit(f"only {len(cards)} cards came back: not updating the history")
        if failed:
            print(f"{len(failed)} sets couldn't be fetched today (their lines stay flat): {', '.join(sorted(failed))}")
    changed = update(sets, cards, today)
    write(sets, Path(a.out), day.isoformat())
    n_cards = sum(len(h["cards"]) for h in sets.values())
    print(f"{day}: {len(cards)} cards fetched, {changed} price changes, history covers {n_cards} cards in {len(sets)} sets")


if __name__ == "__main__":
    main()
