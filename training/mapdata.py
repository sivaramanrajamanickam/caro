"""Monthly: speed cameras and toll plazas for Peninsular Malaysia from OpenStreetMap (Overpass API) into Supabase.

Speed cameras: highway=speed_camera nodes, plus camera devices in enforcement relations (maxspeed).
Toll plazas: barrier=toll_booth nodes and ways (centre point).
Rows that disappeared from OSM are removed (only the OSM-sourced ones; drivers' camera reports are kept).
"""
from __future__ import annotations

import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

import nightly

SERVERS = ["https://overpass-api.de/api/interpreter", "https://overpass.kumi.systems/api/interpreter",
           "https://overpass.private.coffee/api/interpreter"]
BBOX = "1.15,99.55,6.75,104.65"   # Peninsular Malaysia (south, west, north, east)


def overpass(q: str) -> list[dict]:
    for attempt in range(6):
        server = SERVERS[attempt % len(SERVERS)]
        try:
            req = urllib.request.Request(server, data=urllib.parse.urlencode({"data": q}).encode(),
                                         headers={"User-Agent": "caro-monthly-map-data/1.0 (github.com/sivaramanrajamanickam/caro)",
                                                  "Accept": "application/json"})
            with urllib.request.urlopen(req, timeout=300) as r:
                return json.loads(r.read().decode())["elements"]
        except urllib.error.HTTPError as e:
            body = e.read().decode(errors="replace")[:300].replace("\n", " ")
            print(f"{server}: HTTP {e.code} {body}")
            if e.code == 400:
                raise
        except Exception as e:
            print(f"{server}: {type(e).__name__} {e}")
        time.sleep(20 * (attempt + 1))
    raise RuntimeError("Overpass unavailable")


def cameras() -> list[tuple]:
    els = overpass(f"""[out:json][timeout:240];
        (node[highway=speed_camera]({BBOX});
         relation[type=enforcement][enforcement~"maxspeed|average_speed"]({BBOX});)->.a;
        (.a; node(r.a:"device"););
        out center tags;""")
    out = {}
    for e in els:
        if e["type"] != "node" or "lat" not in e:
            continue
        out[e["id"]] = (e["id"], e["lat"], e["lon"])
    return list(out.values())


def tolls() -> list[tuple]:
    els = overpass(f"""[out:json][timeout:240];
        (node[barrier=toll_booth]({BBOX}); way[barrier=toll_booth]({BBOX}););
        out center tags;""")
    out = []
    for e in els:
        lat = e.get("lat") or (e.get("center") or {}).get("lat")
        lon = e.get("lon") or (e.get("center") or {}).get("lon")
        if lat is None:
            continue
        t = e.get("tags", {})
        oid = e["id"] if e["type"] == "node" else -e["id"]   # ways negative so ids never clash
        out.append((oid, lat, lon, t.get("name") or t.get("name:en") or t.get("name:ms"), t.get("operator")))
    return out


def main() -> int:
    url = nightly.clean_db_url(os.environ.get("SUPABASE_DB_URL", ""))
    if not url:
        print("SUPABASE_DB_URL not set: nothing to do")
        return 0
    cams = cameras()
    time.sleep(5)
    tps = tolls()
    print(f"OSM: {len(cams)} speed cameras, {len(tps)} toll booths")
    if len(cams) < 20 or len(tps) < 50:
        print("::warning::Suspiciously few results; not replacing existing data")
        return 0
    with nightly.connect(url) as conn:
        nightly.apply_schema(conn)
        for oid, lat, lon in cams:
            conn.execute("""insert into speed_cameras (lat, lon, source, osm_id) values (%s, %s, 'osm', %s)
                            on conflict (osm_id) where osm_id is not null do update set lat = excluded.lat, lon = excluded.lon, last_seen = now()""",
                         (lat, lon, oid))
        gone = conn.execute("delete from speed_cameras where source = 'osm' and not (osm_id = any(%s))", ([c[0] for c in cams],)).rowcount
        for row in tps:
            conn.execute("""insert into toll_plazas (osm_id, lat, lon, name, operator) values (%s, %s, %s, %s, %s)
                            on conflict (osm_id) do update set lat = excluded.lat, lon = excluded.lon, name = excluded.name,
                                operator = excluded.operator, updated_at = now()""", row)
        gone_t = conn.execute("delete from toll_plazas where updated_at < now() - interval '1 hour'").rowcount
        conn.commit()
    print(f"Saved. Removed {gone} cameras and {gone_t} toll booths no longer in OSM.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
