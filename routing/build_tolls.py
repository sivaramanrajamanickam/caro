"""Toll prices for CARO: entry -> exit rates per vehicle class for Malaysian highways, with the toll plazas placed on the
map, so the app can price a route.

Rates, closed systems (PLUS, LPT1, LEKAS, SDE, SKVE, WCE: priced entry -> exit): the open dataset
github.com/mohdsyahid/kadar-tol-malaysia (MIT licence), built from the official LLM (Lembaga Lebuhraya Malaysia)
toll calculator.
Rates, open systems (KESAS, SMART, DUKE, MEX, LDP, Penang bridges ... : a flat toll at each plaza): read straight from
LLM's calculator (about 70 small requests), with routing/llm-open-rates.json as the fallback when LLM can't be reached.
Plaza positions: OpenStreetMap toll booths (barrier=toll_booth), matched by name.

Output (gzip'd JSON):
  {"generated": ..., "source": ..., "ratesFrom": <date of the rate data>,
   "highways": {"1": "Lebuhraya Utara-Selatan (PLUS)", ...},
   "plazas": [[highwayId, plazaId, "NAME", [[lat, lon], ...]], ...],        # only plazas found on the map
   "rates":  [[highwayId, entryId, exitId, sen1, sen2, sen3, sen4, sen5], ...],  # sen = RM x 100, -1 = none
   "flat":   [[highwayId, plazaId, sen1, sen2, sen3, sen4, sen5], ...]}           # open-system plazas
Classes: 1 car, 2 van / two-axle lorry, 3 lorry 3+ axles, 4 taxi, 5 bus (motorcycles ride free).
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
LLM = "https://www.llm.gov.my/Calculator/"
FALLBACK = __file__.rsplit("/", 1)[0] + "/llm-open-rates.json"

# LLM's own class codes -> ours (1 car, 2 van/2-axle lorry, 3 lorry 3+ axles, 4 taxi, 5 bus). The Penang Bridge (5)
# numbers its classes differently (1 motorcycle, 2 car, 3 van, 4 lorry, 5-7 bigger lorries; no bus or taxi class).
CLASS_MAP = {5: {2: 1, 3: 2, 4: 3}}   # LLM code -> our class; taxis pay the car rate there

# Rough area of each open-system highway (S, W, N, E), so a plaza name like "AMPANG" or "BATU" is only matched to toll
# booths where that highway is.
KLANG_VALLEY = (2.75, 101.25, 3.45, 101.95)
AREA = {2: KLANG_VALLEY, 4: KLANG_VALLEY, 7: (3.15, 101.6, 3.55, 102.0), 8: KLANG_VALLEY, 9: KLANG_VALLEY,
        11: KLANG_VALLEY, 13: KLANG_VALLEY, 15: KLANG_VALLEY, 17: KLANG_VALLEY, 18: KLANG_VALLEY, 20: KLANG_VALLEY,
        22: KLANG_VALLEY, 23: KLANG_VALLEY, 25: KLANG_VALLEY, 27: KLANG_VALLEY, 29: (3.0, 101.3, 3.5, 101.7),
        34: KLANG_VALLEY, 35: KLANG_VALLEY, 36: KLANG_VALLEY, 37: KLANG_VALLEY,
        5: (5.2, 100.2, 5.55, 100.5), 31: (5.15, 100.25, 5.4, 100.6), 10: (5.3, 100.35, 5.5, 100.65),
        21: (5.25, 100.33, 5.5, 100.5), 6: (2.4, 101.75, 2.8, 102.0), 12: (1.3, 103.4, 1.7, 103.8)}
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
ENGLISH = {"north": "utara", "south": "selatan", "east": "timur", "west": "barat"}
DROP = {"plaza", "tol", "toll", "lebuhraya", "highway", "expressway", "the", "tl"}


def norm(name: str) -> str:
    s = name.lower()
    # "ALOR SETAR (S)" -> "alor setar selatan"; other bracketed notes are dropped.
    s = re.sub(r"\(\s*([sunbtew])\s*\)", lambda m: " " + SIDES[m.group(1).upper()], s)
    s = re.sub(r"\([^)]*\)", " ", s)
    s = s.replace("kg ", "kampung ").replace("bdr ", "bandar ").replace("jln ", "jalan ").replace("sg ", "sungai ")
    s = s.replace("tg ", "tanjung ").replace("bt ", "batu ").replace("granduer", "grandeur")
    words = [ENGLISH.get(w, w) for w in re.split(r"[^a-z0-9]+", s) if w and w not in DROP]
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


def llm_get(path: str):
    for attempt in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(LLM + path, headers={"User-Agent": "caro-toll-build"}), timeout=30) as r:
                return json.loads(r.read().decode("utf-8-sig"))
        except Exception:
            time.sleep(2 * (attempt + 1))
    return None


def open_rates(skip: set[int]):
    """{highway id: (name, [(plaza id, plaza name, {class: sen})])} for open-system highways, from LLM or the fallback."""
    out = {}
    highways = llm_get("getHighway")
    if highways:
        for h in highways:
            if h.get("id") in ("", None) or int(h["id"]) in skip:
                continue
            hid = int(h["id"])
            entries = [p for p in (llm_get(f"getPlazaEnter/{hid}") or []) if p.get("id") != ""]
            plazas = []
            for e in entries:
                exits = [p for p in (llm_get(f"getPlazaExit/{hid}/{e['id']}") or []) if p.get("id") != ""]
                time.sleep(0.1)
                if exits:
                    continue          # a closed system: priced from entry to exit, not here
                rates = llm_get(f"getTollRate/{hid}/{e['id']}/null") or []
                time.sleep(0.1)
                sen = {}
                for r in rates:
                    if isinstance(r, dict) and isinstance(r.get("rate"), (int, float)):
                        c = CLASS_MAP.get(hid, {}).get(r.get("transCode"), r.get("transCode") if hid not in CLASS_MAP else None)
                        if c in (1, 2, 3, 4, 5):
                            sen[c] = int(round(r["rate"] * 100))
                if hid in CLASS_MAP and 1 in sen:
                    sen.setdefault(4, sen[1])
                if sen:
                    plazas.append((int(e["id"]), e["name"], sen))
            if plazas:
                out[hid] = (h["name"], plazas)
        print(f"LLM: open-system rates for {len(out)} highways, {sum(len(v[1]) for v in out.values())} plazas")
    if len(out) < 10:
        print("LLM calculator not reachable (or incomplete): using the saved copy routing/llm-open-rates.json")
        saved = json.load(open(FALLBACK))
        out = {int(k): (v["name"], [(p[0], p[1], {int(c): x for c, x in p[2].items()}) for p in v["plazas"]]) for k, v in saved["highways"].items()}
    return out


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

    # Open-system highways: a flat toll at each plaza.
    flat = []
    open_plazas = []
    for hid, (hname, items) in sorted(open_rates({int(k) for k in highways}).items()):
        highways[str(hid)] = hname
        area = AREA.get(hid)
        local: dict[str, list] = {}
        for k, pts in by_name.items():
            keep = [p for p in pts if area is None or (area[0] <= p[0] <= area[2] and area[1] <= p[1] <= area[3])]
            if keep:
                local[k] = keep
        found = 0
        for pid, name, sen in items:
            flat.append([hid, pid] + [sen.get(c, -1) for c in range(1, 6)])
            pts = match(name, booths, local)
            if pts:
                found += 1
                open_plazas.append([hid, pid, name, [[p[0], p[1]] for p in pts]])
        print(f"{hname}: {len(items)} flat-rate plazas, {found} placed on the map")
    # Two open plazas matched to the same booths (e.g. "AMPANG" on SUKE and on SPE) can't both be right: drop them,
    # the route then shows "+" there rather than a wrong price.
    owner: dict[tuple, list] = {}
    for pl in open_plazas:
        for p in pl[3]:
            owner.setdefault((p[0], p[1]), []).append((pl[0], pl[1]))
    clash = {o for v in owner.values() if len(set(v)) > 1 for o in v}
    if clash:
        print(f"{len(clash)} open plazas share booths with another highway's plaza: left unplaced")
    plazas += [pl for pl in open_plazas if (pl[0], pl[1]) not in clash]

    doc = {"generated": time.strftime("%Y-%m-%d"), "ratesFrom": rates_from,
           "source": "Rates: LLM toll calculator (open systems directly; closed systems via github.com/mohdsyahid/kadar-tol-malaysia, MIT). Plazas: OpenStreetMap.",
           "highways": highways, "plazas": plazas, "rates": rates, "flat": flat}
    with gzip.open(out, "wt", encoding="utf-8") as f:
        json.dump(doc, f, separators=(",", ":"), ensure_ascii=False)
    print(f"{len(plazas)} plazas placed, {len(rates)} entry-exit prices, {len(flat)} flat-rate plazas")


def save_fallback() -> None:
    """Refreshes routing/llm-open-rates.json from LLM (run by hand when LLM's rates change)."""
    closed = {1, 19, 24, 26, 28, 33}
    data = open_rates(closed)
    doc = {"saved": time.strftime("%Y-%m-%d"), "source": "LLM toll calculator (www.llm.gov.my)",
           "highways": {str(h): {"name": n, "plazas": [[pid, name, sen] for pid, name, sen in items]} for h, (n, items) in sorted(data.items())}}
    with open(FALLBACK, "w") as f:
        json.dump(doc, f, ensure_ascii=False, indent=1)
    print(f"saved {FALLBACK}")


if __name__ == "__main__":
    if sys.argv[1:] == ["--save-fallback"]:
        save_fallback()
    else:
        main(sys.argv[1], sys.argv[2])
