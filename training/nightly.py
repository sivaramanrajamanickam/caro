"""Nightly CARO job (run by GitHub Actions): schema, partitions, layers 4-5, evaluation, LightGBM, cleanup.

Needs SUPABASE_DB_URL (the database connection string; a GitHub secret, never in the app).
"""
from __future__ import annotations

import datetime as dt
import math
import os
import sys
import time
from pathlib import Path

import psycopg

import consensus as cs

RETENTION_DAYS = int(os.environ.get("CARO_RETENTION_DAYS", "14"))   # full raw summaries (the learned weights are kept)
SAMPLE_DAYS = 90        # after that, 1 in 5 raw summaries is kept up to this age, for LightGBM training
FREE_LIMIT_MB = 500     # Supabase free plan
LGBM_MIN_ROWS = int(os.environ.get("CARO_LGBM_MIN_ROWS", "20000"))


def apply_schema(conn: psycopg.Connection) -> None:
    folder = Path(os.environ.get("CARO_MIGRATIONS_DIR", Path(__file__).parent.parent / "supabase" / "migrations"))
    for f in sorted(folder.glob("*.sql")):
        conn.execute(f.read_text())
    conn.commit()


def ensure_partitions(conn) -> None:
    today = dt.date.today().replace(day=1)
    for k in range(-1, 3):
        m = (today.month - 1 + k) % 12 + 1
        y = today.year + (today.month - 1 + k) // 12
        conn.execute("select caro_ensure_partition(%s)", (dt.date(y, m, 1),))
    conn.commit()


def load_batch(conn, limit=200_000) -> list[cs.Obs]:
    rows = conn.execute(
        """select id, driver_hash, journey_hash, segment_id, (extract(epoch from entry_at)*1000)::bigint, day_key, bucket, condition,
                  normalised_s, base_s, quality, plausibility
           from segment_observations where not consumed order by received_at limit %s""", (limit,)).fetchall()
    # Duplicate uploads (same journey + segment) count once.
    seen, out = set(), []
    for r in rows:
        k = (r[2], r[3])
        if k in seen:
            continue
        seen.add(k)
        out.append(cs.Obs(*r))
    return out


def load_existing(conn, segment_ids: list[str]):
    stats, drivers = {}, set()
    for i in range(0, len(segment_ids), 5000):
        chunk = segment_ids[i:i + 5000]
        for r in conn.execute(
            """select segment_id, day_key, bucket, condition, weight, mean_log, m2_log, journeys, drivers, outliers,
                      (extract(epoch from updated_at)*1000)::bigint from segment_weights
               where segment_id = any(%s) and condition <> 'MODEL'""", (chunk,)):
            stats[(r[0], r[1], r[2], r[3])] = cs.Stat(*r)
        for r in conn.execute("select segment_id, day_key, bucket, condition, driver_hash from segment_drivers where segment_id = any(%s)", (chunk,)):
            drivers.add(tuple(r))
    return stats, drivers


def save(conn, before: dict, after: dict, new_drivers: set, consumed_ids: list[int]) -> int:
    changed = [s for k, s in after.items() if before.get(k) != s]
    with conn.cursor() as cur:
        # History snapshot of the previous values, so no correction erases what was believed before.
        old = [before[(s.segment_id, s.day_key, s.bucket, s.condition)] for s in changed if (s.segment_id, s.day_key, s.bucket, s.condition) in before]
        cur.executemany(
            """insert into segment_weights_history (segment_id, day_key, bucket, condition, weight, mean_log, m2_log, journeys, drivers, outliers, updated_at, model_version)
               values (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s, to_timestamp(%s/1000.0), %s)""",
            [(s.segment_id, s.day_key, s.bucket, s.condition, s.weight, s.mean_log, s.m2_log, s.journeys, s.drivers, s.outliers, s.updated_ms, cs.MODEL_VERSION) for s in old])
        cur.executemany(
            """insert into segment_weights (segment_id, day_key, bucket, condition, weight, mean_log, m2_log, journeys, drivers, outliers, updated_at, model_version)
               values (%s,%s,%s,%s,%s,%s,%s,%s,%s,%s, to_timestamp(%s/1000.0), %s)
               on conflict (segment_id, day_key, bucket, condition) do update set weight=excluded.weight, mean_log=excluded.mean_log,
                 m2_log=excluded.m2_log, journeys=excluded.journeys, drivers=excluded.drivers, outliers=excluded.outliers,
                 updated_at=excluded.updated_at, model_version=excluded.model_version""",
            [(s.segment_id, s.day_key, s.bucket, s.condition, s.weight, s.mean_log, s.m2_log, s.journeys, s.drivers, s.outliers, s.updated_ms, cs.MODEL_VERSION) for s in changed])
        cur.executemany("insert into segment_drivers values (%s,%s,%s,%s,%s) on conflict do nothing", list(new_drivers))
        cur.execute("update segment_observations set consumed = true where id = any(%s)", (consumed_ids,))
        cur.execute(
            """insert into road_segments (segment_id, road_name, length_m, base_s)
               select distinct on (segment_id) segment_id, road_name, length_m, base_s from segment_observations where id = any(%s)
               on conflict (segment_id) do update set last_seen = now(), road_name = coalesce(excluded.road_name, road_segments.road_name)""", (consumed_ids,))
    conn.commit()
    return len(changed)


def train_lightgbm(conn) -> str:
    """Trains a LightGBM correction model once there is enough data; deploys only if it beats consensus on later data."""
    rows = conn.execute(
        """select day_key, bucket, case condition when 'WET' then 1 else 0 end, length_m, base_s, ln(normalised_s / greatest(base_s, 1)),
                  extract(epoch from entry_at), segment_id
           from segment_observations where plausibility <> 'EXTREME' and entry_at > now() - interval '90 days'""").fetchall()
    if len(rows) < LGBM_MIN_ROWS:
        return f"LightGBM skipped: {len(rows)} observations (needs {LGBM_MIN_ROWS})"
    import lightgbm as lgb
    import numpy as np
    rows.sort(key=lambda r: r[6])
    cut = int(len(rows) * 0.8)            # temporal split: validate on the most recent 20%
    X = np.array([[r[0], r[1], r[2], r[3], r[3] / max(r[4], 1.0)] for r in rows], dtype=float)
    y = np.array([r[5] for r in rows])
    model = lgb.LGBMRegressor(n_estimators=300, learning_rate=0.05, num_leaves=31, min_child_samples=50, verbose=-1)
    model.fit(X[:cut], y[:cut], categorical_feature=[0])
    base = np.array([r[4] for r in rows[cut:]])
    actual = base * np.exp(y[cut:])
    pred = base * np.exp(model.predict(X[cut:]))
    mae = float(np.mean(np.abs(pred - actual)))
    # Baseline: the training-period median ratio per (day, bucket) — what plain statistics would say.
    from collections import defaultdict
    groups = defaultdict(list)
    for r in rows[:cut]:
        groups[(r[0], r[1])].append(r[5])
    med = {k: float(np.median(v)) for k, v in groups.items()}
    base_pred = np.array([r[4] * math.exp(med.get((r[0], r[1]), 0.0)) for r in rows[cut:]])
    base_mae = float(np.mean(np.abs(base_pred - actual)))
    version = "lgbm-" + dt.datetime.now(dt.timezone.utc).strftime("%Y%m%d%H%M")
    deploy = mae < base_mae * 0.98
    conn.execute("insert into model_versions (version, kind, train_rows, valid_rows, mae_s, baseline_mae_s, deployed, notes) values (%s,'lightgbm',%s,%s,%s,%s,%s,%s)",
                 (version, cut, len(rows) - cut, mae, base_mae, deploy, "deployed as weak prior" if deploy else "kept previous model (not better on recent data)"))
    if deploy:
        conn.execute("update model_versions set deployed = false where kind = 'lightgbm' and version <> %s", (version,))
        # Write predictions as a weak prior (worth ~1 trip) only where real data is thin.
        thin = conn.execute(
            """select r.segment_id, r.length_m, r.base_s, d.day_key, b.bucket from road_segments r
               cross join generate_series(1,8) d(day_key) cross join generate_series(0,95,4) b(bucket)
               where not exists (select 1 from segment_weights w where w.segment_id = r.segment_id and w.day_key = d.day_key
                                 and abs(w.bucket - b.bucket) <= 2 and w.condition = 'NORMAL' and w.weight >= 3)
               limit 500000""").fetchall()
        if thin:
            Xp = np.array([[t[3], t[4], 0, t[1] or 0, (t[1] or 0) / max(t[2] or 1, 1)] for t in thin], dtype=float)
            p = model.predict(Xp)
            with conn.cursor() as cur:
                cur.execute("delete from segment_weights where condition = 'MODEL'")
                cur.executemany("""insert into segment_weights values (%s,%s,%s,'MODEL',1.0,%s,0.0,0,0,0,now(),%s)""",
                                [(t[0], t[3], t[4], math.log(max(1.0, (t[2] or 1) * math.exp(v))), version) for t, v in zip(thin, p)])
    conn.commit()
    return f"LightGBM {version}: MAE {mae:.1f}s vs statistics {base_mae:.1f}s, deployed={deploy}"


def clean_db_url(raw: str) -> str:
    """Accepts the common ways a connection string gets pasted (quotes, psql prefix, KEY=value, jdbc:)."""
    url = raw.strip().strip('"').strip("'").strip()
    if url.startswith("psql "):
        url = url[5:].strip().strip('"').strip("'")
    if "=" in url.split("://")[0] and not url.startswith("postgres"):
        url = url.split("=", 1)[1].strip().strip('"').strip("'")
    if url.startswith("jdbc:"):
        url = url[5:]
    return url


def describe_problem(url: str) -> str:
    """Explains a bad secret without printing it."""
    if url.startswith("https://"):
        return "SUPABASE_DB_URL looks like the project URL (https://...). It must be the Session pooler connection string starting with postgresql://"
    if not url.startswith(("postgresql://", "postgres://")):
        return "SUPABASE_DB_URL must start with postgresql:// (the saved value starts with something else; it may be the password or a key on its own)."
    if "[YOUR-PASSWORD]" in url or "[YOUR_PASSWORD]" in url:
        return "SUPABASE_DB_URL still contains [YOUR-PASSWORD]: replace it with your database password."
    return ""


POOLER_REGIONS = ["ap-southeast-1", "ap-southeast-2", "ap-south-1", "ap-northeast-1", "us-east-1", "eu-central-1"]


def parse_db_url(url: str):
    """Splits postgresql://user:password@host:port/db by hand (passwords may contain characters urlsplit rejects)."""
    import re
    m = re.match(r"^(postgres(?:ql)?)://([^:@/]+)(?::(.*))?@([^@/:]+)(?::(\d+))?(/[^?]*)?(\?.*)?$", url)
    if not m:
        return None
    scheme, user, pw, host, port, path, query = m.groups()
    pw = pw or ""
    if pw.startswith("[") and pw.endswith("]"):   # "[YOUR-PASSWORD]" brackets left in place
        pw = pw[1:-1]
    return dict(scheme=scheme, user=user, password=pw, host=host, port=port or "5432", path=path or "/postgres", query=query or "")


def build_db_url(p: dict) -> str:
    from urllib.parse import quote
    return f"{p['scheme']}://{p['user']}:{quote(p['password'], safe='')}@{p['host']}:{p['port']}{p['path']}{p['query']}"


def connect(url: str) -> psycopg.Connection:
    """Connects; if the direct (IPv6-only) Supabase host is unreachable from GitHub, tries the IPv4 session pooler."""
    p = parse_db_url(url)
    if p:
        url = build_db_url(p)
    try:
        return psycopg.connect(url, autocommit=False, connect_timeout=15)
    except psycopg.OperationalError as e:
        if not p or not (p["host"].startswith("db.") and p["host"].endswith(".supabase.co")):
            raise
        ref = p["host"].split(".")[1]
        print("Direct database address is IPv6-only here; trying Supabase's session pooler instead.")
        for prefix in ("aws-0", "aws-1"):
            for region in POOLER_REGIONS:
                q = dict(p, user=f"postgres.{ref}", host=f"{prefix}-{region}.pooler.supabase.com", port="5432")
                try:
                    conn = psycopg.connect(build_db_url(q), autocommit=False, connect_timeout=8)
                    print(f"Connected through the {region} pooler. Tip: save the Session pooler string as SUPABASE_DB_URL to skip this search.")
                    return conn
                except psycopg.OperationalError as e2:
                    if "password authentication failed" in str(e2):
                        print("::error::Reached the database, but the password in SUPABASE_DB_URL was rejected.")
                        raise SystemExit(1)
                    continue
        raise e


def road_reports(conn) -> str:
    """Jam reports -> jam_hotspots (≈100 m cells, Malaysia hour, workday/weekend); speed cameras -> speed_cameras
    (merged within ~50 m); then drop live reports older than 48 hours."""
    jams = conn.execute("""
        with j as (
            update road_reports set aggregated = true where kind = 'JAM' and not aggregated
            returning lat, lon, driver_hash, created_at at time zone 'Asia/Kuala_Lumpur' as t)
        insert into jam_hotspots (cell_lat, cell_lon, day_type, hour, reports, drivers, last_seen)
        select round(lat::numeric, 3), round(lon::numeric, 3),
               case when extract(isodow from t) in (6, 7) then 'weekend' else 'workday' end, extract(hour from t)::int,
               count(*), count(distinct driver_hash), now()
        from j group by 1, 2, 3, 4
        on conflict (cell_lat, cell_lon, day_type, hour) do update
            set reports = jam_hotspots.reports + excluded.reports, drivers = jam_hotspots.drivers + excluded.drivers, last_seen = now()""").rowcount
    cams = conn.execute("""
        with c as (
            update road_reports set aggregated = true where kind = 'SPEEDCAM' and not aggregated
            returning lat, lon, heading_deg, driver_hash)
        select lat, lon, heading_deg, driver_hash from c""").fetchall()
    for lat, lon, heading, drv in cams:
        hit = conn.execute("select id from speed_cameras where abs(lat - %s) < 0.0005 and abs(lon - %s) < 0.0005 limit 1", (lat, lon)).fetchone()
        if hit:
            conn.execute("update speed_cameras set reports = reports + 1, drivers = drivers + 1, last_seen = now() where id = %s", (hit[0],))
        else:
            conn.execute("insert into speed_cameras (lat, lon, heading_deg) values (%s, %s, %s)", (lat, lon, heading))
    old = conn.execute("delete from road_reports where created_at < now() - interval '48 hours'").rowcount
    conn.commit()
    return f"road reports: {jams} jam cells updated, {len(cams)} speed camera reports filed, {old} old reports deleted"


def db_mb(conn) -> float:
    return conn.execute("select pg_database_size(current_database())").fetchone()[0] / 1e6


def save_space(conn) -> str:
    """Keeps the database inside the free 500 MB. Normal tidy-up every night; tighter steps only when it gets full."""
    size = db_mb(conn)
    tight = size > FREE_LIMIT_MB * 0.7      # 350 MB
    urgent = size > FREE_LIMIT_MB * 0.85    # 425 MB
    keep_days = 7 if tight else RETENTION_DAYS
    n = {}
    # Raw summaries: all for keep_days, then a 1-in-5 sample (none when urgent) up to SAMPLE_DAYS.
    n["raw summaries"] = conn.execute(
        """delete from segment_observations where consumed and entry_at < now() - make_interval(days => %s)
           and (%s or id %% 5 <> 0 or entry_at < now() - make_interval(days => %s))""", (keep_days, urgent, SAMPLE_DAYS)).rowcount
    # History of earlier beliefs: everything for 2 weeks, then one snapshot day a week (Sundays), 180 days max.
    n["history rows"] = conn.execute(
        """delete from segment_weights_history where snapshot_at < now() - interval '14 days'
           and (extract(isodow from snapshot_at) <> 7 or snapshot_at < now() - make_interval(days => %s))""",
        (60 if tight else 180,)).rowcount
    # Quiet roads: a slot seen on a single trip that hasn't been driven again in 60 days (30 when tight) says little.
    n["quiet-road slots"] = conn.execute(
        """delete from segment_weights where condition <> 'MODEL' and journeys <= %s and updated_at < now() - make_interval(days => %s)""",
        (2 if urgent else 1, 30 if tight else 60)).rowcount
    if tight:
        n["old crash reports"] = conn.execute("delete from crash_reports where received_at < now() - interval '60 days'").rowcount
        n["checked flyover flags"] = conn.execute("delete from structure_flags where checked_at < now() - interval '30 days'").rowcount
    conn.commit()
    after = db_mb(conn)
    note = f"Space saver: {after:.0f} MB of {FREE_LIMIT_MB} MB used; removed " + ", ".join(f"{v} {k}" for k, v in n.items())
    if urgent:
        print(f"::warning::Database is {after:.0f} MB, close to the free {FREE_LIMIT_MB} MB limit. Tight mode is on; consider Supabase Pro.")
    elif tight:
        print(f"::notice::Database is {after:.0f} MB (over 70% of the free limit): keeping fewer old rows.")
    return note


def size_report(conn) -> str:
    """Database size and the biggest tables, so the free 500 MB limit can be watched in the job log."""
    total = conn.execute("select pg_database_size(current_database())").fetchone()[0]
    rows = conn.execute("""select c.relname, pg_total_relation_size(c.oid), c.reltuples::bigint
                           from pg_class c join pg_namespace n on n.oid = c.relnamespace
                           where n.nspname = 'public' and c.relkind in ('r', 'p')
                           order by 2 desc limit 15""").fetchall()
    lines = [f"Database size: {total / 1e6:.1f} MB"]
    lines += [f"  {name}: {size / 1e6:.2f} MB, ~{max(n, 0)} rows" for name, size, n in rows]
    return "\n".join(lines)


def main() -> int:
    url = clean_db_url(os.environ.get("SUPABASE_DB_URL", ""))
    if not url:
        print("SUPABASE_DB_URL secret not set: nothing to do (shared learning is off).")
        return 0
    problem = describe_problem(url)
    if problem:
        print("::error::" + problem)
        return 1
    with connect(url) as conn:
        apply_schema(conn)
        ensure_partitions(conn)
        print(size_report(conn))
        if "--schema-only" in sys.argv:
            print("Schema applied.")
            return 0
        obs = load_batch(conn)
        print(f"{len(obs)} new observations")
        notes = []
        if obs:
            existing, drivers = load_existing(conn, sorted({o.segment_id for o in obs}))
            before_drivers = set(drivers)
            res = cs.run(obs, existing, drivers, int(time.time() * 1000))
            changed = save(conn, existing, res.stats, drivers - before_drivers, [o.id for o in obs])
            if res.abs_errors:
                errs = sorted(res.abs_errors)
                mae = sum(errs) / len(errs)
                drift = conn.execute("select avg(mae_s) from (select mae_s from prediction_evaluations order by run_at desc limit 14) t").fetchone()[0]
                conn.execute("insert into prediction_evaluations (model_version, n, mae_s, median_ae_s, mape_pct, drift_flag) values (%s,%s,%s,%s,%s,%s)",
                             (cs.MODEL_VERSION, len(errs), mae, errs[len(errs) // 2], sum(res.pct_errors) / len(res.pct_errors),
                              bool(drift and mae > drift * 1.5)))
            notes.append(f"{changed} weight rows updated")
            conn.execute("insert into model_training_history (observations_in, accepted, quarantined, segments_updated, notes) values (%s,%s,%s,%s,%s)",
                         (len(obs), res.accepted, res.quarantined, changed, "; ".join(notes)))
        conn.execute("delete from incident_reports where expires_at < now()")
        print(save_space(conn))
        conn.commit()
        print(train_lightgbm(conn))
        try:
            import structure_check
            print(structure_check.run(conn))
        except Exception as e:  # never let the map check break the nightly learning job
            print(f"structure check failed: {type(e).__name__}: {e}")
        conn.execute("delete from structure_flags where checked_at < now() - interval '180 days'")
        print(road_reports(conn))
        conn.execute("delete from crash_reports where received_at < now() - interval '365 days'")
        conn.commit()
    return 0


if __name__ == "__main__":
    sys.exit(main())
