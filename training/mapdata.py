"""Monthly: speed cameras and toll plazas for Peninsular Malaysia from OpenStreetMap (Geofabrik extract) into Supabase.

Speed cameras: highway=speed_camera nodes, plus camera devices in enforcement relations (maxspeed).
Toll plazas: barrier=toll_booth nodes and ways (centre point).
Rows that disappeared from OSM are removed (only the OSM-sourced ones; drivers' camera reports are kept).
"""
from __future__ import annotations

import os
import sys
import time
import urllib.request

import nightly

PBF_URL = "https://download.geofabrik.de/asia/malaysia-singapore-brunei-latest.osm.pbf"
PBF_PATH = "/tmp/my.osm.pbf"
SOUTH, WEST, NORTH, EAST = 1.15, 99.55, 6.75, 104.65   # Peninsular Malaysia


def peninsular(lat: float, lon: float) -> bool:
    # Singapore sits inside the box; keep it, it is harmless (drivers cross the causeway).
    return SOUTH <= lat <= NORTH and WEST <= lon <= EAST


def download() -> str:
    """The Geofabrik extract (updated daily). The workflow downloads it with curl first; this is the fallback."""
    if os.path.exists(PBF_PATH) and os.path.getsize(PBF_PATH) > 10 << 20:
        return PBF_PATH
    for attempt in range(4):
        try:
            req = urllib.request.Request(PBF_URL, headers={"User-Agent": "caro-monthly-map-data/1.0"})
            with urllib.request.urlopen(req, timeout=600) as r, open(PBF_PATH, "wb") as f:
                while chunk := r.read(1 << 20):
                    f.write(chunk)
            print(f"Downloaded {os.path.getsize(PBF_PATH) // (1 << 20)} MB")
            return PBF_PATH
        except Exception as e:
            print(f"download failed ({type(e).__name__} {e}), retrying")
            time.sleep(30 * (attempt + 1))
    raise RuntimeError("OSM extract unavailable")


def read(path: str) -> tuple[list[tuple], list[tuple]]:
    import osmium

    devices: set[int] = set()

    class Relations(osmium.SimpleHandler):
        def relation(self, r):
            if r.tags.get("type") == "enforcement" and r.tags.get("enforcement", "") in ("maxspeed", "average_speed"):
                for m in r.members:
                    if m.type == "n" and m.role == "device":
                        devices.add(m.ref)

    Relations().apply_file(path)

    cams: dict[int, tuple] = {}
    tolls: list[tuple] = []

    def toll_row(oid, lat, lon, tags):
        tolls.append((oid, lat, lon, tags.get("name") or tags.get("name:en") or tags.get("name:ms"), tags.get("operator")))

    class Points(osmium.SimpleHandler):
        def node(self, n):
            if not n.location.valid():
                return
            lat, lon = n.location.lat, n.location.lon
            if not peninsular(lat, lon):
                return
            if n.tags.get("highway") == "speed_camera" or n.id in devices:
                cams[n.id] = (n.id, lat, lon)
            if n.tags.get("barrier") == "toll_booth":
                toll_row(n.id, lat, lon, n.tags)

        def way(self, w):
            if w.tags.get("barrier") != "toll_booth":
                return
            pts = [(nd.location.lat, nd.location.lon) for nd in w.nodes if nd.location.valid()]
            if not pts:
                return
            lat = sum(p[0] for p in pts) / len(pts)
            lon = sum(p[1] for p in pts) / len(pts)
            if peninsular(lat, lon):
                toll_row(-w.id, lat, lon, w.tags)   # ways negative so ids never clash

    Points().apply_file(path, locations=True)
    return list(cams.values()), tolls


def main() -> int:
    url = nightly.clean_db_url(os.environ.get("SUPABASE_DB_URL", ""))
    if not url:
        print("SUPABASE_DB_URL not set: nothing to do")
        return 0
    cams, tps = read(download())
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
