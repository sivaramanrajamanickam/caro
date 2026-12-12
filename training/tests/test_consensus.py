import math
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import consensus as cs  # noqa: E402

NOW = 1_800_000_000_000


def obs(i, driver, t, s=50.0, seg="1-2", plaus="CONSISTENT", base=40.0, q=0.9):
    return cs.Obs(i, driver, f"j{i}", seg, NOW + t * 60_000, 1, 28, "NORMAL", s, base, q, plaus)


def test_welford_matches_plain_mean():
    st = cs.Stat("a", 1, 1, "NORMAL")
    for x in [40, 50, 60]:
        st = st.add(x, 1.0, NOW, False)
    assert abs(st.mean_log - sum(math.log(x) for x in [40, 50, 60]) / 3) < 1e-9
    assert st.journeys == 3


def test_same_driver_is_not_independent():
    o = [obs(1, "me", 0), obs(2, "me", 5), obs(3, "me", 10)]
    ratios = {x.id: 1.0 for x in o}
    c = cs.corroborate(o[0], 1.0, o, ratios)
    assert c.independent_drivers == 0 and not c.corroborated
    o.append(obs(4, "you", 3))
    ratios[4] = 1.0
    assert cs.corroborate(o[0], 1.0, o, ratios).independent_drivers == 1


def test_consensus_builds_and_quarantines_extreme_single_report():
    batch = [obs(i, f"d{i % 5}", i, s=50.0 + (i % 3)) for i in range(30)]
    res = cs.run(batch, {}, set(), NOW)
    st = res.stats[("1-2", 1, 28, "NORMAL")]
    assert 49 < st.mean_s < 52
    assert st.drivers == 5
    # A single 20x slower report from one driver goes to EXCEPTIONAL and does not move NORMAL.
    res2 = cs.run([obs(99, "odd", 40, s=1000.0)], res.stats, set(), NOW + 3_600_000)
    assert ("1-2", 1, 28, "EXCEPTIONAL") in res2.stats
    assert res2.stats[("1-2", 1, 28, "NORMAL")] == st
    assert res2.quarantined == 1


def test_corroborated_congestion_is_accepted():
    base = cs.run([obs(i, f"d{i % 5}", i) for i in range(30)], {}, set(), NOW).stats
    jam = [obs(100 + i, f"x{i}", 200 + i, s=300.0) for i in range(4)]
    res = cs.run(jam, base, set(), NOW + 86_400_000)
    assert res.quarantined == 0
    assert res.stats[("1-2", 1, 28, "NORMAL")].mean_s > 60


def test_repeat_trips_by_one_driver_get_diminishing_weight():
    res = cs.run([obs(i, "me", i) for i in range(4)], {}, set(), NOW)
    st = res.stats[("1-2", 1, 28, "NORMAL")]
    assert st.weight < 4 * 0.9
    assert st.drivers == 1


def test_db_url_cleanup():
    import nightly
    u = "postgresql://postgres.abc:pw@aws-0-ap-southeast-1.pooler.supabase.com:5432/postgres"
    assert nightly.clean_db_url(f'"{u}"') == u
    assert nightly.clean_db_url(f"psql {u}") == u
    assert nightly.clean_db_url(f"DATABASE_URL={u}") == u
    assert nightly.describe_problem("https://abc.supabase.co").startswith("SUPABASE_DB_URL looks like")
    assert "YOUR-PASSWORD" in nightly.describe_problem("postgresql://x:[YOUR-PASSWORD]@h/db")
    assert nightly.describe_problem(u) == ""


def test_db_url_parsing_handles_brackets_and_symbols():
    import nightly
    p = nightly.parse_db_url("postgresql://postgres:[p@ss:w/rd]@db.abc.supabase.co:5432/postgres")
    assert p is None or p["host"] == "db.abc.supabase.co"
    p = nightly.parse_db_url("postgresql://postgres:[secret]@db.abc.supabase.co:5432/postgres")
    assert p["password"] == "secret" and p["host"] == "db.abc.supabase.co"
    assert nightly.build_db_url(dict(p, password="a/b@c")) == "postgresql://postgres:a%2Fb%40c@db.abc.supabase.co:5432/postgres"
