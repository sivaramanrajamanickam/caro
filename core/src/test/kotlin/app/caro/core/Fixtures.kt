package app.caro.core

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.osrm.OsrmParser
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Builds OSRM-format JSON for synthetic test roads (clearly test-only data), so the real parser,
 * segment builder and algorithms run exactly as they do on live server responses.
 */
object Fixtures {
    val KL = LatLng(3.1390, 101.6869)

    /** Point [m] metres east and [n] metres north of [origin]. */
    fun offset(origin: LatLng, east: Double, north: Double) =
        LatLng(origin.lat + north / 110_540.0, origin.lon + east / (111_320.0 * Math.cos(Math.toRadians(origin.lat))))

    data class Step(val atVertex: Int, val type: String, val modifier: String?, val name: String, val lanes: List<Pair<List<String>, Boolean>> = emptyList(), val exit: Int? = null)

    /**
     * @param points route vertices; @param nodes OSM node id per vertex; @param speedsMps per edge;
     * @param junctions vertex indices where 3+ roads meet.
     */
    fun osrmJson(points: List<LatLng>, nodes: List<Long>, speedsMps: List<Double>, junctions: Set<Int>, steps: List<Step>, classesAt: Map<Int, List<String>> = emptyMap()): String {
        val dist = (0 until points.size - 1).map { Geo.distanceM(points[it], points[it + 1]) }
        val dur = dist.mapIndexed { i, d -> d / speedsMps[i] }
        val root = buildJsonObject {
            put("code", "Ok")
            putJsonArray("routes") {
                addJsonObject {
                    put("geometry", Geo.encodePolyline(points))
                    put("distance", dist.sum()); put("duration", dur.sum())
                    putJsonArray("legs") {
                        addJsonObject {
                            putJsonObject("annotation") {
                                put("nodes", JsonArray(nodes.map { JsonPrimitive(it) }))
                                put("distance", JsonArray(dist.map { JsonPrimitive(it) }))
                                put("duration", JsonArray(dur.map { JsonPrimitive(it) }))
                            }
                            putJsonArray("steps") {
                                steps.forEachIndexed { si, st ->
                                    val end = steps.getOrNull(si + 1)?.atVertex ?: (points.size - 1)
                                    addJsonObject {
                                        put("name", st.name)
                                        put("distance", (st.atVertex until end).sumOf { dist[it] })
                                        putJsonObject("maneuver") {
                                            put("type", st.type); st.modifier?.let { put("modifier", it) }
                                            put("location", buildJsonArray { add(points[st.atVertex].lon); add(points[st.atVertex].lat) })
                                            put("bearing_before", 0); put("bearing_after", 90)
                                            st.exit?.let { put("exit", it) }
                                        }
                                        putJsonArray("intersections") {
                                            for (v in st.atVertex..end) {
                                                if (v != st.atVertex && v !in junctions) continue
                                                addJsonObject {
                                                    put("location", buildJsonArray { add(points[v].lon); add(points[v].lat) })
                                                    put("bearings", JsonArray(List(if (v in junctions) 3 else 2) { JsonPrimitive(it * 90) }))
                                                    classesAt[v]?.let { put("classes", JsonArray(it.map { c -> JsonPrimitive(c) })) }
                                                    if (v == st.atVertex && st.lanes.isNotEmpty()) putJsonArray("lanes") {
                                                        st.lanes.forEach { (ind, ok) -> addJsonObject { put("indications", JsonArray(ind.map { JsonPrimitive(it) })); put("valid", ok) } }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return root.toString()
    }

    /**
     * A straight east-going road: [n] vertices spaced [spacingM] apart, junctions every [junctionEvery]
     * vertices, node ids starting at [firstNode].
     */
    fun straightRoute(id: String = "r", from: LatLng = KL, n: Int = 41, spacingM: Double = 50.0, junctionEvery: Int = 8,
                      speedMps: Double = 12.0, firstNode: Long = 1000, north: Double = 0.0, name: String = "Jalan Test"): CandidateRoute {
        val pts = (0 until n).map { offset(from, it * spacingM, north) }
        val nodes = (0 until n).map { firstNode + it }
        val junctions = (1 until n - 1).filter { it % junctionEvery == 0 }.toSet()
        val steps = listOf(Step(0, "depart", null, name), Step(n - 1, "arrive", null, name))
        return OsrmParser.parseRoutes(osrmJson(pts, nodes, List(n - 1) { speedMps }, junctions, steps), id).single()
    }
}
