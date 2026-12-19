"""Toll prices for CARO: entry -> exit rates per vehicle class for Malaysian highways, with the toll plazas placed on the
map, so the app can price a route.

Rates: the open dataset github.com/mohdsyahid/kadar-tol-malaysia (MIT licence), which is built from the official
LLM (Lembaga Lebuhraya Malaysia) toll calculator. We read its published JSON files; we don't query LLM ourselves.
Plaza positions: OpenStreetMap toll booths (barrier=toll_booth), matched by name.

Output (gzip'd JSON):
  {"generated": ..., "source": ..., "ratesFrom": <date of the rate data>,
   "highways": {"1": "Lebuhraya Utara-Selatan (PLUS)", ...},
   "plazas": [[highwayId, plazaId, "NAME", [[lat, lon], ...]], ...],        # only plazas found on the map
   "rates":  [[highwayId, entryId, exitId, sen1, sen2, sen3, sen4, sen5], ...]}   # sen = RM x 100, -1 = none
Entry == exit pairs are left out: on closed systems they are the "no ticket" maximum fare, not a real trip.
"""
from __future__ import annotations

import difflib
import gzip
import json
import math
import re
import sys
import time
import urllib.request

UPSTREAM = "https://raw.githubusercontent.com/mohdsyahid/kadar-tol-malaysia/main/docs/data"
SOUTH, WEST, NORTH, EAST = 1.15, 99.55, 6.75, 104.65


def get_json(url: str):
    for attempt in range(4):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "caro-toll-build"}), timeout=60) as r:
                return json.loads(r.read().decode("utf-8-sig"))
        except Exception:
            if attempt == 3:
                raise
            time.sleep(5 * (attempt + 1))


SIDES = {"S": "selatan", "U": "utara", "N": "utara", "T": "timur", "B": "barat", "E": "timur", "W": "barat"}
DROP = {"plaza", "tol", "toll", "lebuhraya", "highway", "expressway", "the", "tl"}


def norm(name: str) -> str:
    s = name.lower()
    # "ALOR SETAR (S)" -> "alor setar selatan"; other bracketed notes are dropped.
    s = re.sub(r"\(\s*([sunbtew])\s*\)", lambda m: " " + SIDES[m.group(1).upper()], s)
    s = re.sub(r"\([^)]*\)", " ", s)
    s = s.replace("kg ", "kampung ").replace("bdr ", "bandar ").replace("jln ", "jalan ").replace("sg ", "sungai ")
    words = [w for w in re.split(r"[^a-z0-9]+", s) if w and w not in DROP]
    return " ".join(words)


def load_booths(pbf: str):
    import osmium
    booths = []

    class H(osmium.SimpleHandler):
        def node(self, n):
            if n.tags.get("barrier") == "toll_booth" and n.location.valid():
                add(n.tags, n.location.lat, n.location.lon)

        def way(self, w):
            if w.tags.get("barrier") == "toll_booth":
                pts = [(nd.location.lat, nd.location.lon) for nd in w.nodes if nd.location.valid()]
                if pts:
                    add(w.tags, sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts))

    def add(tags, lat, lon):
        name = tags.get("name") or tags.get("name:ms") or tags.get("name:en") or ""
        if name and SOUTH <= lat <= NORTH and WEST <= lon <= EAST:
            booths.append((norm(name), name, lat, lon))

    H().apply_file(pbf, locations=True)
    return booths


def dist_m(a, b):
    return math.hypot((a[0] - b[0]) * 111_000, (a[1] - b[1]) * 111_000 * math.cos(math.radians(a[0])))


def match(plaza_name: str, booths, by_name):
    key = norm(plaza_name)
    if not key:
        return []
    if key in by_name:
        best_key = key
    else:
        cands = difflib.get_close_matches(key, by_name.keys(), n=1, cutoff=0.86)
        if not cands:
            # "bukit tambun utara" vs "bukit tambun": all words of the shorter one in the longer one.
            words = set(key.split())
            cands = [k for k in by_name if len(words) >= 2 and (words <= set(k.split()) or set(k.split()) <= words) and len(set(k.split())) >= 2]
            if len(cands) != 1:
                return []
        best_key = cands[0]
    pts = by_name[best_key]
    # Booths of one plaza (both directions, ramps) sit together; a far one with the same name is another place.
    first = pts[0]
    return [p for p in pts if dist_m(p, first) < 3_000][:6]


def main(pbf: str, out: str) -> None:
    index = get_json(f"{UPSTREAM}/highways.json")
    booths = load_booths(pbf)
    by_name: dict[str, list] = {}
    for k, _, lat, lon in booths:
        by_name.setdefault(k, []).append((round(lat, 6), round(lon, 6)))
    print(f"{len(booths)} named toll booths on the map, {len(by_name)} names")

    highways, plazas, rates = {}, [], []
    rates_from = None
    for h in index.get("highways", []):
        hid = int(h["id"]) if isinstance(h, dict) and "id" in h else None
        if hid is None:
            continue
        data = get_json(f"{UPSTREAM}/{hid}.json")
        routes = data.get("routes", [])
        rates_from = rates_from or data.get("generatedAt")
        if not routes:
            continue
        highways[str(hid)] = data.get("highway", "")
        names = {}
        for r in routes:
            names[r["entryPlazaId"]] = r["entryPlaza"]; names[r["exitPlazaId"]] = r["exitPlaza"]
            if r["entryPlazaId"] == r["exitPlazaId"]:
                continue
            sen = {x["vehicleClass"]: int(round(x["rateRM"] * 100)) for x in r.get("rates", []) if x.get("rateRM") is not None}
            rates.append([hid, r["entryPlazaId"], r["exitPlazaId"]] + [sen.get(c, -1) for c in range(1, 6)])
        found = 0
        for pid, name in names.items():
            pts = match(name, booths, by_name)
            if pts:
                found += 1
                plazas.append([hid, pid, name, [[p[0], p[1]] for p in pts]])
        print(f"{data.get('highway', hid)}: {len(routes)} prices, {found}/{len(names)} plazas placed on the map")

    doc = {"generated": time.strftime("%Y-%m-%d"), "ratesFrom": rates_from,
           "source": "Rates: LLM toll calculator via github.com/mohdsyahid/kadar-tol-malaysia (MIT). Plazas: OpenStreetMap.",
           "highways": highways, "plazas": plazas, "rates": rates}
    with gzip.open(out, "wt", encoding="utf-8") as f:
        json.dump(doc, f, separators=(",", ":"), ensure_ascii=False)
    print(f"{len(plazas)} plazas placed, {len(rates)} prices")


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
