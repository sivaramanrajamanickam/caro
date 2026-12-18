"""Nightly check of flyovers the app GUESSED from road shapes (table structure_flags).

For each new flag, fetch the exact OpenStreetMap roads within 120 m from the Overpass API (the app only
sees simplified map tiles) and look at every pair of roads that cross within 60 m of the flagged spot:

* every crossing shares a junction node  -> ordinary at-grade junction: the guess was a false alarm.
  A weighted "no structure here" vote (0.6) goes into structure_reports, so the warning stops for
  everyone, while one driver who answers "yes, there is a flyover" (weight 1) still wins.
* two roads cross with no shared node    -> really grade-separated (the map just lacks bridge tags):
  keep the guess, leave it to drivers' answers.
* the exact map does have bridge/tunnel/layer tags there -> the tiles were out of date: keep the guess.

Google search / Google Maps can't be used for this (their terms forbid storing or re-using map data),
so the check uses the full OpenStreetMap data instead (the Geofabrik extract the workflow downloads,
or Overpass when it is missing).
"""
from __future__ import annotations

import json
import math
import os
import time
import urllib.parse
import urllib.request

OVERPASS = "https://overpass-api.de/api/interpreter"
CAR_ROADS = "motorway|trunk|primary|secondary|tertiary|unclassified|residential|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link|service"


def _xy(lat0, lon0, lat, lon):
    kx = 111_320.0 * math.cos(math.radians(lat0))
    return (lon - lon0) * kx, (lat - lat0) * 110_540.0


def _intersect(a1, a2, b1, b2):
    d = (a2[0] - a1[0]) * (b2[1] - b1[1]) - (a2[1] - a1[1]) * (b2[0] - b1[0])
    if abs(d) < 1e-9:
        return None
    t = ((b1[0] - a1[0]) * (b2[1] - b1[1]) - (b1[1] - a1[1]) * (b2[0] - b1[0])) / d
    u = ((b1[0] - a1[0]) * (a2[1] - a1[1]) - (b1[1] - a1[1]) * (a2[0] - a1[0])) / d
    if 0 <= t <= 1 and 0 <= u <= 1:
        return a1[0] + t * (a2[0] - a1[0]), a1[1] + t * (a2[1] - a1[1])
    return None


def _angle(a1, a2, b1, b2):
    ha = math.atan2(a2[1] - a1[1], a2[0] - a1[0]); hb = math.atan2(b2[1] - b1[1], b2[0] - b1[0])
    d = abs(math.degrees(ha - hb)) % 180
    return min(d, 180 - d)


def classify(lat: float, lon: float, ways: list[dict]) -> str:
    """ways: Overpass 'out geom' elements. Returns 'map-has-structure', 'crossing-without-junction', 'at-grade' or 'no-crossing'."""
    near_tagged = False
    segs = []
    for w in ways:
        tags = w.get("tags", {})
        if tags.get("bridge", "no") != "no" or tags.get("tunnel", "no") != "no" or tags.get("layer", "0") not in ("0", ""):
            near_tagged = True
        nodes, geom = w.get("nodes", []), w.get("geometry", [])
        for i in range(min(len(nodes), len(geom)) - 1):
            segs.append((w["id"], nodes[i], nodes[i + 1], _xy(lat, lon, geom[i]["lat"], geom[i]["lon"]), _xy(lat, lon, geom[i + 1]["lat"], geom[i + 1]["lon"])))
    if near_tagged:
        return "map-has-structure"
    found_crossing = False
    for i in range(len(segs)):
        wa, na1, na2, a1, a2 = segs[i]
        for j in range(i + 1, len(segs)):
            wb, nb1, nb2, b1, b2 = segs[j]
            if wa == wb:
                continue
            if {na1, na2} & {nb1, nb2}:
                continue  # touching at a shared node = a junction, not a crossing
            p = _intersect(a1, a2, b1, b2)
            if p is None or math.hypot(*p) > 60 or _angle(a1, a2, b1, b2) < 30:
                continue
            found_crossing = True
            # Crossing in the middle of both segments: if no node of one way sits on the other here, it's grade-separated.
            return "crossing-without-junction"
    return "at-grade" if not found_crossing else "crossing-without-junction"


def fetch(lat: float, lon: float) -> list[dict]:
    q = f'[out:json][timeout:25];way(around:120,{lat},{lon})[highway~"^({CAR_ROADS})$"];out geom;'
    req = urllib.request.Request(OVERPASS, data=urllib.parse.urlencode({"data": q}).encode(), headers={"User-Agent": "caro-nightly-structure-check"})
    with urllib.request.urlopen(req, timeout=60) as r:
        return json.loads(r.read().decode())["elements"]


PBF_PATH = "/tmp/my.osm.pbf"   # downloaded by the workflow (Overpass refuses GitHub's runners)


def load_local(points: list[tuple[float, float]], path: str = PBF_PATH) -> dict[tuple, list[dict]]:
    """One pass over the OSM extract: car roads within 120 m of each point, in the same shape Overpass gives."""
    import osmium

    cell = 0.002   # about 220 m
    wanted = {}
    for lat, lon in points:
        for dy in (-1, 0, 1):
            for dx in (-1, 0, 1):
                wanted.setdefault((int(lat // cell) + dy, int(lon // cell) + dx), []).append((lat, lon))
    roads = set(CAR_ROADS.split("|"))
    found: dict[tuple, list[dict]] = {p: [] for p in points}

    class Ways(osmium.SimpleHandler):
        def way(self, w):
            if w.tags.get("highway") not in roads:
                return
            geom, nodes, near = [], [], set()
            for nd in w.nodes:
                if not nd.location.valid():
                    return
                la, lo = nd.location.lat, nd.location.lon
                geom.append({"lat": la, "lon": lo}); nodes.append(nd.ref)
                for p in wanted.get((int(la // cell), int(lo // cell)), ()):
                    if math.hypot(*_xy(p[0], p[1], la, lo)) <= 120:
                        near.add(p)
            if near:
                el = {"id": w.id, "tags": dict(w.tags), "nodes": nodes, "geometry": geom}
                for p in near:
                    found[p].append(el)

    Ways().apply_file(path, locations=True)
    return found


def run(conn, limit: int = 150) -> str:
    rows = conn.execute("select id, lat, lon, approach_deg, side from structure_flags where checked_at is null order by id limit %s", (limit,)).fetchall()
    if not rows:
        return "structure check: nothing new"
    counts: dict[str, int] = {}
    done: dict[tuple, str] = {}
    local = None
    if os.path.exists(PBF_PATH):
        local = load_local([(lat, lon) for _, lat, lon, _, _ in rows])
    for fid, lat, lon, approach, side in rows:
        key = (round(lat, 4), round(lon, 4), approach // 30, side)
        result = done.get(key)
        if result is None:
            try:
                result = classify(lat, lon, local[(lat, lon)] if local is not None else fetch(lat, lon))
            except Exception as e:  # network or Overpass busy: try again tomorrow
                print(f"structure check: flag {fid} skipped ({type(e).__name__})")
                continue
            done[key] = result
            if result == "at-grade":
                conn.execute(
                    "insert into structure_reports (driver_hash, lat, lon, approach_deg, side, level, weight, source) values ('osm-check', %s, %s, %s, %s, 9, 0.6, 'osm-check')",
                    (lat, lon, approach, side))
            if local is None:
                time.sleep(1.5)  # be polite to the free Overpass server
        conn.execute("update structure_flags set checked_at = now(), check_result = %s where id = %s", (result, fid))
        counts[result] = counts.get(result, 0) + 1
    conn.commit()
    return "structure check: " + ", ".join(f"{k} {v}" for k, v in sorted(counts.items()))
