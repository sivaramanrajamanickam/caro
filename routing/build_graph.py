"""Builds CARO's offline road network for Peninsular Malaysia (+ Singapore) from an OpenStreetMap extract.

The phone uses it to find routes when there is no internet (A* search, see core/route/OfflineRouter.kt) and to show
speed limits. Car and motorcycle roads, cut into edges between junctions, with drive times from road class / maxspeed (plus a
wait at each traffic light), one-way rules, turn bans, roundabouts, speed limits and road names.
Binary, little-endian, memory-mappable (version 4):

  header  b"CARG", then 9 x int32: version, nNodes, nEdges, nGeom, nNames, namesBytes, nCells, nBans, 0
  nodes   lat[n] int32 (1e-6 deg), lon[n] int32, osm[n] int64, firstEdge[n+1] int32 (outgoing edges, CSR),
          arms[n] int8 (distinct roads meeting there, capped at 127; + padding to 4 bytes)
  edges   to[m] int32, timeS[m] float32, distM[m] float32, geomStart[m] int32, geomLen[m] int32 (len<<1 | reversed),
          name[m] int32, cls[m] uint8 (class code 0-15 | 0x10 no motorcycles | 0x20 no cars | 0x40 toll | 0x80 roundabout;
          + padding to 4 bytes),
          limit[m] uint8 (signed speed limit km/h, 0 = not mapped; + padding to 4 bytes)
  geom    lat[g] int32, lon[g] int32 (every edge's shape, both end points included)
  from    from[m] int32 (start junction of each edge)
  names   offsets[nNames+1] int32, utf-8 bytes (+ padding to 8 bytes)
  index   cellKey[nCells] int64 (sorted; lat cell << 32 | lon cell, cells of 0.01 deg), cellStart[nCells+1] int32,
          cellEdges[] int32 (every edge whose shape has a point in the cell)
  bans    (a, via, b)[nBans] int32 x 3: driving a -> via -> b is not allowed (turn restrictions, "only" ones expanded)

Shapes are simplified (points closer than ~2 m to the straight line are dropped) to keep the file small.
"""
from __future__ import annotations

import math
import struct
import sys
from array import array

SOUTH, WEST, NORTH, EAST = 1.15, 99.55, 6.75, 104.65

# road class -> (code, default km/h). Close to OSRM's car profile, a bit lower for Malaysian traffic.
CLASSES = {
    "motorway": (1, 90), "motorway_link": (2, 50), "trunk": (3, 75), "trunk_link": (4, 45),
    "primary": (5, 60), "primary_link": (6, 40), "secondary": (7, 50), "secondary_link": (8, 35),
    "tertiary": (9, 40), "tertiary_link": (10, 30), "unclassified": (11, 30), "residential": (12, 25),
    "living_street": (13, 10), "service": (14, 15),
}
NO_CAR = {"no", "private", "agricultural", "forestry", "delivery"}

# Motorcycles. Low 4 bits of an edge's class byte are the road class; these two bits say who may NOT use it
# (format v4). Narrow lanes, kampung tracks and motorcycle-only links are kept for riders only.
NO_MOTO_BIT, NO_CAR_BIT = 0x10, 0x20
MOTO_TRACK = (15, 20)   # path / track / footway that riders may use (explicit motorcycle=yes)
MOTO_YES = {"yes", "designated", "permissive"}
MOTO_PATHS = {"track", "path", "footway", "cycleway", "pedestrian", "bridleway"}


def access_of(tags, hw: str, skip_service: bool = True):
    """(class code, default km/h, car allowed, motorcycle allowed), or None when neither may use the way."""
    moto_tag = tags.get("motorcycle", "")
    if hw in CLASSES:
        code, default = CLASSES[hw]
    elif hw in MOTO_PATHS and moto_tag in MOTO_YES:
        code, default = MOTO_TRACK
    else:
        return None
    general_no = tags.get("access") in NO_CAR or tags.get("motor_vehicle") in NO_CAR
    car = hw in CLASSES and not general_no and tags.get("motorcar") not in NO_CAR
    if skip_service and hw == "service":
        car = False      # driveways and car-park aisles: too many, and not for through traffic
    if moto_tag in MOTO_YES:
        moto = True
    elif moto_tag in NO_CAR:
        moto = False
    elif hw == "service":
        moto = not general_no and tags.get("service") == "alley"   # back lanes (lorong belakang)
    else:
        moto = not general_no
    if not car and not moto:
        return None
    return code, default, car, moto


SIGNAL_WAIT_S = 12.0      # average extra time at a traffic light (some green, some red)


def limit_of(tags, direction: str = "") -> int:
    """Signed speed limit in km/h, 0 if not mapped. direction: "forward" / "backward" for maxspeed:forward etc."""
    ms = (tags.get(f"maxspeed:{direction}") if direction else None) or tags.get("maxspeed", "")
    try:
        v = float(ms.split()[0])
        if "mph" in ms:
            v *= 1.609
        return int(round(v)) if 5 <= v <= 130 else 0
    except (ValueError, IndexError):
        return 0


def speed_of(limit: int, default: float) -> float:
    return min(limit * 0.85, default * 1.3) if limit else default


def oneway_of(tags, hw: str) -> int:
    o = tags.get("oneway", "")
    if o in ("yes", "true", "1"):
        return 1
    if o == "-1":
        return -1
    if o == "no":
        return 0
    if hw in ("motorway", "motorway_link") or tags.get("junction") in ("roundabout", "circular"):
        return 1
    return 0


def haversine(a, b) -> float:
    la1, lo1 = map(math.radians, a); la2, lo2 = map(math.radians, b)
    h = math.sin((la2 - la1) / 2) ** 2 + math.cos(la1) * math.cos(la2) * math.sin((lo2 - lo1) / 2) ** 2
    return 2 * 6371000 * math.asin(math.sqrt(h))


def simplify(pts, tol_m: float = 2.0):
    """Douglas-Peucker on a short polyline, in local metres."""
    if len(pts) <= 2:
        return pts
    lat0 = math.radians(pts[0][0])
    kx, ky = 111320.0 * math.cos(lat0), 110540.0
    xy = [((lo - pts[0][1]) * kx, (la - pts[0][0]) * ky) for la, lo in pts]
    keep = [False] * len(pts); keep[0] = keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        a, b = stack.pop()
        (ax, ay), (bx, by) = xy[a], xy[b]
        dx, dy = bx - ax, by - ay
        L = math.hypot(dx, dy) or 1e-9
        best, bi = -1.0, -1
        for i in range(a + 1, b):
            d = abs((xy[i][0] - ax) * dy - (xy[i][1] - ay) * dx) / L
            if d > best:
                best, bi = d, i
        if best > tol_m:
            keep[bi] = True
            stack += [(a, bi), (bi, b)]
    return [p for p, k in zip(pts, keep) if k]


def build(pbf: str, out: str, tile_deg: float | None = 0.2, skip_service: bool = True) -> None:
    import osmium

    ways = []          # (way id, node ids, coords, code, (limit fwd, limit back), oneway, name)
    use = {}           # node id -> number of ways using it
    signals = set()    # traffic light nodes
    restrictions = []  # (only?, from way, via node, to way)

    class H(osmium.SimpleHandler):
        def node(self, n):
            if n.tags.get("highway") == "traffic_signals":
                signals.add(n.id)

        def way(self, w):
            hw = w.tags.get("highway")
            acc = access_of(w.tags, hw, skip_service)
            if acc is None:
                return
            if w.tags.get("area") == "yes":
                return
            ids, pts = [], []
            for nd in w.nodes:
                if not nd.location.valid():
                    return
                ids.append(nd.ref); pts.append((nd.location.lat, nd.location.lon))
            if len(ids) < 2 or not any(SOUTH <= la <= NORTH and WEST <= lo <= EAST for la, lo in pts):
                return
            code, default, car_ok, moto_ok = acc
            if not car_ok:
                code |= NO_CAR_BIT
            if not moto_ok:
                code |= NO_MOTO_BIT
            name = w.tags.get("name") or w.tags.get("ref") or ""
            if w.tags.get("toll") == "yes":
                code |= 0x40
            if w.tags.get("junction") in ("roundabout", "circular"):
                code |= 0x80
            limits = (limit_of(w.tags, "forward"), limit_of(w.tags, "backward"))
            ways.append((w.id, ids, pts, code, default, limits, oneway_of(w.tags, hw), name))
            for i, n in enumerate(ids):
                use[n] = use.get(n, 0) + (2 if i in (0, len(ids) - 1) else 1)

        def relation(self, r):
            t = r.tags
            if t.get("type") != "restriction":
                return
            kind = t.get("restriction") or t.get("restriction:motorcar") or ""
            if not (kind.startswith("no_") or kind.startswith("only_")):
                return
            if "motorcar" in t.get("except", ""):
                return
            fr = [m.ref for m in r.members if m.role == "from" and m.type == "w"]
            via = [m.ref for m in r.members if m.role == "via" and m.type == "n"]
            to = [m.ref for m in r.members if m.role == "to" and m.type == "w"]
            if len(fr) == 1 and len(via) == 1 and len(to) == 1:
                restrictions.append((kind.startswith("only_"), fr[0], via[0], to[0]))

    H().apply_file(pbf, locations=True)
    print(f"{len(ways)} roads ({sum(1 for w in ways if w[3] & NO_CAR_BIT)} motorcycle only, {sum(1 for w in ways if w[3] & NO_MOTO_BIT)} no motorcycles), {len(signals)} traffic lights, {len(restrictions)} turn restrictions")

    # Junctions: nodes shared by 2+ ways, and way ends. Edges run from junction to junction.
    node_index: dict[int, int] = {}
    node_lat, node_lon, node_osm = array("i"), array("i"), array("q")

    def nid(osm: int, p) -> int:
        k = node_index.get(osm)
        if k is None:
            k = node_index[osm] = len(node_osm)
            node_lat.append(round(p[0] * 1e6)); node_lon.append(round(p[1] * 1e6)); node_osm.append(osm)
        return k

    names: dict[str, int] = {"": 0}
    edges = []          # (from, to, time, dist, geomStart, geomLen, reversed, name, cls, limit)
    edge_way = array("q")
    geom_lat, geom_lon = array("i"), array("i")
    for way_id, ids, pts, code, default, (lim_f, lim_b), oneway, name in ways:
        ni = names.setdefault(name, len(names))
        start = 0
        for i in range(1, len(ids)):
            if i != len(ids) - 1 and use.get(ids[i], 0) < 2:
                continue
            seg = pts[start:i + 1]
            dist = sum(haversine(seg[k], seg[k + 1]) for k in range(len(seg) - 1))
            if dist < 0.5:
                start = i; continue
            # Lights on the way and at the far end (the start belongs to the road before).
            lights_f = min(2, sum(1 for n in ids[start + 1:i + 1] if n in signals))
            lights_b = min(2, sum(1 for n in ids[start:i] if n in signals))
            a, b = nid(ids[start], pts[start]), nid(ids[i], pts[i])
            g0 = len(geom_lat)
            seg = simplify(seg)
            for la, lo in seg:
                geom_lat.append(round(la * 1e6)); geom_lon.append(round(lo * 1e6))
            if oneway >= 0:
                t = dist / (speed_of(lim_f, default) / 3.6) + lights_f * SIGNAL_WAIT_S
                edges.append((a, b, t, dist, g0, len(seg), 0, ni, code, lim_f)); edge_way.append(way_id)
            if oneway <= 0:
                t = dist / (speed_of(lim_b, default) / 3.6) + lights_b * SIGNAL_WAIT_S
                edges.append((b, a, t, dist, g0, len(seg), 1, ni, code, lim_b)); edge_way.append(way_id)
            start = i

    # Turn bans as (from junction, via junction, to junction) triples.
    into: dict[tuple[int, int], list[int]] = {}     # (way, via osm) -> edges of that way arriving at via
    out_of: dict[tuple[int, int], list[int]] = {}   # (way, via osm) -> edges of that way leaving via
    leaving: dict[int, list[int]] = {}              # node index -> edges leaving it
    for k, e in enumerate(edges):
        into.setdefault((edge_way[k], node_osm[e[1]]), []).append(k)
        out_of.setdefault((edge_way[k], node_osm[e[0]]), []).append(k)
        leaving.setdefault(e[0], []).append(k)
    bans = set()
    for only, fw, via, tw in restrictions:
        if via not in node_index:
            continue
        v = node_index[via]
        froms = into.get((fw, via), []); tos = out_of.get((tw, via), [])
        if not froms or not tos:
            continue
        for f in froms:
            if only:
                for o in leaving.get(v, []):
                    if o not in tos and edges[o][1] not in {edges[t][1] for t in tos}:
                        bans.add((edges[f][0], v, edges[o][1]))
            else:
                for t in tos:
                    bans.add((edges[f][0], v, edges[t][1]))
    bans = sorted(bans)
    del into, out_of, leaving
    n, m = len(node_osm), len(edges)
    print(f"{n} junctions, {m} directed edges, {len(geom_lat)} shape points, {len(names)} names, {len(bans)} banned turns")
    name_list = sorted(names, key=names.get)
    if tile_deg is None:
        write_graph(out, node_lat, node_lon, node_osm, edges, geom_lat, geom_lon, name_list, bans)
        return
    write_tiles(out, tile_deg, node_lat, node_lon, node_osm, edges, geom_lat, geom_lon, name_list, bans)


def write_tiles(out_dir, tile_deg, node_lat, node_lon, node_osm, edges, geom_lat, geom_lon, name_list, bans):
    """One file per tile_deg x tile_deg cell, holding the edges that START in it (so every edge is in exactly one
    tile). The phone downloads the tiles along a route and joins them on the OSM node ids."""
    import gzip, json, os, time
    os.makedirs(out_dir, exist_ok=True)
    def tile_of(v):
        return (math.floor(node_lat[v] / 1e6 / tile_deg), math.floor(node_lon[v] / 1e6 / tile_deg))
    by_tile: dict[tuple[int, int], list] = {}
    for e in edges:
        by_tile.setdefault(tile_of(e[0]), []).append(e)
    bans_by_tile: dict[tuple[int, int], list] = {}
    for ban in bans:      # kept with the junction they happen at
        bans_by_tile.setdefault(tile_of(ban[1]), []).append(ban)
    listing = {}
    for (ty, tx), tes in sorted(by_tile.items()):
        local: dict[int, int] = {}
        t_lat, t_lon, t_osm = array("i"), array("i"), array("q")
        t_glat, t_glon = array("i"), array("i")
        t_names: dict[str, int] = {"": 0}
        t_edges = []
        def li(v):
            k = local.get(v)
            if k is None:
                k = local[v] = len(t_osm)
                t_lat.append(node_lat[v]); t_lon.append(node_lon[v]); t_osm.append(node_osm[v])
            return k
        for (u, v, t, d, g0, gl, rev, ni, code, lim) in tes:
            ng = len(t_glat)
            t_glat.extend(geom_lat[g0:g0 + gl]); t_glon.extend(geom_lon[g0:g0 + gl])
            nm = t_names.setdefault(name_list[ni], len(t_names))
            t_edges.append((li(u), li(v), t, d, ng, gl, rev, nm, code, lim))
        t_bans = [(li(a), li(v), li(b)) for a, v, b in bans_by_tile.get((ty, tx), [])]
        name = f"tile_{ty}_{tx}.bin"
        path = os.path.join(out_dir, name)
        write_graph(path, t_lat, t_lon, t_osm, t_edges, t_glat, t_glon, sorted(t_names, key=t_names.get), t_bans, quiet=True)
        with open(path, "rb") as f, gzip.open(path + ".gz", "wb", compresslevel=9) as g:
            g.write(f.read())
        os.remove(path)
        listing[f"{ty}_{tx}"] = os.path.getsize(path + ".gz")
    with open(os.path.join(out_dir, "tiles.json"), "w") as f:
        json.dump({"release": time.strftime("%Y-%m-%d"), "tileDeg": tile_deg, "tiles": listing}, f, separators=(",", ":"))
    print(f"{len(listing)} tiles, {sum(listing.values()) / 1e6:.1f} MB in all")


def write_graph(out, node_lat, node_lon, node_osm, edges, geom_lat, geom_lon, name_list, bans, quiet=False):
    n, m = len(node_osm), len(edges)
    edges = sorted(edges, key=lambda e: e[0])
    first = array("i", [0] * (n + 1))
    for e in edges:
        first[e[0] + 1] += 1
    for i in range(n):
        first[i + 1] += first[i]
    nbrs = [set() for _ in range(n)]
    for e in edges:
        nbrs[e[0]].add(e[1]); nbrs[e[1]].add(e[0])
    arms = bytes(min(len(x), 127) for x in nbrs)
    del nbrs
    blobs = [s.encode("utf-8") for s in name_list]
    offs = array("i", [0])
    for bl in blobs:
        offs.append(offs[-1] + len(bl))
    names_bytes = b"".join(blobs)

    cells: dict[int, list[int]] = {}
    for k, e in enumerate(edges):
        g0, gl, rev = e[4], e[5], e[6]
        last = None
        for i in range(g0, g0 + gl):
            key = (math.floor(geom_lat[i] / 1e6 / 0.01) << 32) | (math.floor(geom_lon[i] / 1e6 / 0.01) & 0xffffffff)
            if key != last:
                lst = cells.setdefault(key, [])
                if not lst or lst[-1] != k:
                    lst.append(k)
                last = key
    keys = sorted(cells)
    cell_start = array("i", [0]); cell_edges = array("i")
    for key in keys:
        cell_edges.extend(sorted(set(cells[key]))); cell_start.append(len(cell_edges))
    if not quiet:
        print(f"{len(keys)} index cells, {len(cell_edges)} index entries")

    def pad(f, size, to):
        f.write(b"\0" * ((to - size % to) % to))

    with open(out, "wb") as f:
        f.write(b"CARG" + struct.pack("<9i", 4, n, m, len(geom_lat), len(name_list), len(names_bytes), len(keys), len(bans), 0))
        for arr in (node_lat, node_lon):
            f.write(arr.tobytes())
        f.write(node_osm.tobytes()); f.write(first.tobytes())
        f.write(arms); pad(f, n, 4)
        f.write(array("i", [e[1] for e in edges]).tobytes())
        f.write(array("f", [e[2] for e in edges]).tobytes())
        f.write(array("f", [e[3] for e in edges]).tobytes())
        f.write(array("i", [e[4] for e in edges]).tobytes())
        f.write(array("i", [(e[5] << 1) | e[6] for e in edges]).tobytes())
        f.write(array("i", [e[7] for e in edges]).tobytes())
        f.write(bytes(e[8] for e in edges)); pad(f, m, 4)
        f.write(bytes(max(0, min(255, e[9])) for e in edges)); pad(f, m, 4)
        f.write(geom_lat.tobytes()); f.write(geom_lon.tobytes())
        f.write(array("i", [e[0] for e in edges]).tobytes())
        f.write(offs.tobytes()); f.write(names_bytes)
        pos = f.tell(); pad(f, pos, 8)
        f.write(array("q", keys).tobytes()); f.write(cell_start.tobytes()); f.write(cell_edges.tobytes())
        f.write(array("i", [x for ban in bans for x in ban]).tobytes())


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("pbf")
    ap.add_argument("out", help="folder for tiles, or a .bin file with --single")
    ap.add_argument("--single", action="store_true", help="one file for the whole area (tests)")
    ap.add_argument("--tile", type=float, default=0.2, help="tile size in degrees")
    a = ap.parse_args()
    if sys.byteorder != "little":
        raise SystemExit("must run on a little-endian machine")
    build(a.pbf, a.out, None if a.single else a.tile)
