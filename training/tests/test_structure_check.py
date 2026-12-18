import structure_check as sc

LAT, LON = 3.0, 101.6


def way(i, pts, nodes, **tags):
    return {"id": i, "nodes": nodes, "geometry": [{"lat": LAT + n / 110540.0, "lon": LON + e / 111000.0} for n, e in pts], "tags": tags}


def test_junction_sharing_a_node_is_at_grade():
    a = way(1, [(-100, 0), (0, 0), (100, 0)], [1, 2, 3])
    b = way(2, [(0, -100), (0, 0), (0, 100)], [4, 2, 5])
    assert sc.classify(LAT, LON, [a, b]) == "at-grade"


def test_crossing_without_shared_node_is_grade_separated():
    a = way(1, [(-100, 0), (100, 0)], [1, 3])
    b = way(2, [(0, -100), (0, 100)], [4, 5])
    assert sc.classify(LAT, LON, [a, b]) == "crossing-without-junction"


def test_tagged_bridge_nearby():
    a = way(1, [(-100, 0), (100, 0)], [1, 3], bridge="yes", layer="1")
    assert sc.classify(LAT, LON, [a]) == "map-has-structure"
