"""
Builds CARO's offline place-search file from Overture Maps Places (open data, CDLA-Permissive-2.0).

Output: places-my.db.gz  -- SQLite with an FTS4 index, Peninsular Malaysia + Singapore box.
  places(id, name, cat -> cats.id, addr, lat, lon)
  places_fts(alt)         -- contentless FTS4; alt = name with Malaysian short forms expanded (SMK -> sekolah menengah kebangsaan)

Run:  python build_places.py [--release 2026-11-18.0] [--out dist]
Needs: pyarrow. Reads straight from the public Overture S3 bucket (anonymous).
"""
import argparse, gzip, os, re, shutil, sqlite3, sys, time, urllib.request
import pyarrow.compute as pc
import pyarrow.dataset as ds
import pyarrow.fs as pafs

BUCKET = "overturemaps-us-west-2"
BBOX = (99.5, 1.1, 104.7, 6.8)   # lon_min, lat_min, lon_max, lat_max

# Keep in sync with core/src/main/kotlin/app/caro/core/search/MalaysianQuery.kt
SHORT_TO_LONG = {
    "smk": "sekolah menengah kebangsaan", "smjk": "sekolah menengah jenis kebangsaan",
    "sk": "sekolah kebangsaan", "sjkc": "sekolah jenis kebangsaan cina", "sjk(c)": "sekolah jenis kebangsaan cina",
    "sjkt": "sekolah jenis kebangsaan tamil", "sjk(t)": "sekolah jenis kebangsaan tamil",
    "sma": "sekolah menengah agama", "smka": "sekolah menengah kebangsaan agama", "sra": "sekolah rendah agama",
    "sbp": "sekolah berasrama penuh", "mrsm": "maktab rendah sains mara", "ipg": "institut pendidikan guru",
    "kk": "klinik kesihatan", "hosp": "hospital", "ipd": "ibu pejabat polis daerah", "jpj": "jabatan pengangkutan jalan",
    "jln": "jalan", "jl": "jalan", "tmn": "taman", "kg": "kampung", "kpg": "kampung", "kampong": "kampung",
    "bdr": "bandar", "bkt": "bukit", "sg": "sungai", "sgai": "sungai", "bt": "batu", "lrg": "lorong",
    "psn": "persiaran", "pej": "pejabat",
}

def expand(name: str) -> str:
    words = re.split(r"\s+", (name or "").strip().lower())
    return " ".join(SHORT_TO_LONG.get(w.strip(".,"), w) for w in words if w)

def latest_release() -> str:
    url = f"https://{BUCKET}.s3.amazonaws.com/?list-type=2&prefix=release/&delimiter=/"
    xml = urllib.request.urlopen(url, timeout=60).read().decode()
    rels = sorted(re.findall(r"<Prefix>release/([^<]+)/</Prefix>", xml))
    if not rels:
        sys.exit("No Overture releases found")
    return rels[-1]

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--release")
    ap.add_argument("--out", default="dist")
    ap.add_argument("--min-confidence", type=float, default=0.6)
    a = ap.parse_args()
    rel = a.release or latest_release()
    print("Overture release", rel, flush=True)
    os.makedirs(a.out, exist_ok=True)

    proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    s3 = pafs.S3FileSystem(anonymous=True, region="us-west-2", **({"proxy_options": proxy} if proxy else {}))
    d = ds.dataset(f"{BUCKET}/release/{rel}/theme=places/type=place/", filesystem=s3, format="parquet")
    x0, y0, x1, y1 = BBOX
    flt = ((pc.field("bbox", "xmin") >= x0) & (pc.field("bbox", "xmin") <= x1) &
           (pc.field("bbox", "ymin") >= y0) & (pc.field("bbox", "ymin") <= y1) &
           (pc.field("confidence") >= a.min_confidence))
    cols = ["names", "basic_category", "addresses", "bbox", "confidence", "operating_status"]
    t = time.time()
    db_path = os.path.join(a.out, "places-my.db")
    if os.path.exists(db_path):
        os.remove(db_path)
    con = sqlite3.connect(db_path)
    con.executescript("""
        PRAGMA page_size=4096; PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF;
        CREATE TABLE places(id INTEGER PRIMARY KEY, name TEXT NOT NULL, cat INTEGER, addr TEXT, lat REAL NOT NULL, lon REAL NOT NULL);
        CREATE TABLE cats(id INTEGER PRIMARY KEY, name TEXT NOT NULL);
        CREATE TABLE meta(k TEXT PRIMARY KEY, v TEXT);
    """)
    n = 0
    seen = set()
    catids = {}
    for batch in d.to_batches(filter=flt, columns=cols, batch_size=50_000):
        rows = []
        for r in batch.to_pylist():
            if (r.get("operating_status") or "open") not in ("open", None):
                continue
            name = ((r.get("names") or {}).get("primary") or "").strip()
            if len(name) < 2:
                continue
            bb = r["bbox"]
            lat, lon = round(bb["ymin"], 6), round(bb["xmin"], 6)
            key = (name.lower(), round(lat, 4), round(lon, 4))
            if key in seen:
                continue
            seen.add(key)
            addr = ""
            ad = (r.get("addresses") or [])
            if ad:
                a0 = ad[0] or {}
                street = (a0.get("freeform") or "").strip()
                if len(street) > 48:
                    street = street[:48].rsplit(" ", 1)[0]
                parts = [street, " ".join(p for p in [a0.get("postcode"), a0.get("locality")] if p)]
                addr = ", ".join(p.strip() for p in parts if p and p.strip())
            cat = (r.get("basic_category") or "").replace("_", " ")
            cid = catids.setdefault(cat, len(catids) + 1)
            rows.append((name, cid, addr, lat, lon))
        con.executemany("INSERT INTO places(name,cat,addr,lat,lon) VALUES(?,?,?,?,?)", rows)
        n += len(rows)
        print(f"  {n} places ({round(time.time() - t)} s)", flush=True)

    con.executemany("INSERT INTO cats VALUES(?,?)", [(i, c) for c, i in catids.items()])
    print("Building search index", flush=True)
    # Contentless FTS4: only the index is stored (the text lives in places.name).
    con.execute("CREATE VIRTUAL TABLE places_fts USING fts4(content=\"\", alt)")
    cur = con.execute("SELECT p.id, p.name, c.name FROM places p LEFT JOIN cats c ON c.id = p.cat")
    while True:
        chunk = cur.fetchmany(20_000)
        if not chunk:
            break
        con.executemany("INSERT INTO places_fts(docid, alt) VALUES(?,?)",
                        [(i, expand(nm) + (" " + c.lower() if c else "")) for i, nm, c in chunk])
    con.execute("INSERT INTO places_fts(places_fts) VALUES('optimize')")
    con.executemany("INSERT INTO meta VALUES(?,?)", [("release", rel), ("count", str(n)), ("built", time.strftime("%Y-%m-%d")),
                                                    ("attribution", "Overture Maps Foundation, CDLA-Permissive-2.0 (includes OpenStreetMap ODbL, Meta, Microsoft data)")])
    con.commit()
    con.execute("VACUUM")
    con.close()
    gz = db_path + ".gz"
    with open(db_path, "rb") as f, gzip.open(gz, "wb", compresslevel=9) as g:
        shutil.copyfileobj(f, g)
    with open(os.path.join(a.out, "places-my.json"), "w") as f:
        f.write('{"release":"%s","count":%d,"dbBytes":%d,"gzBytes":%d,"built":"%s"}\n' % (
            rel, n, os.path.getsize(db_path), os.path.getsize(gz), time.strftime("%Y-%m-%d")))
    print(open(os.path.join(a.out, "places-my.json")).read())

if __name__ == "__main__":
    main()
