package app.caro.core.osrm

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.model.Lane
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType
import app.caro.core.model.RoadSegment
import app.caro.core.model.RoadSplit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlin.math.abs

class OsrmException(message: String) : Exception(message)

/** URLs for an OSRM-compatible server (public demo server or a self-hosted one). */
class OsrmUrls(private val baseUrl: String, private val profile: String = "driving") {
    private fun coords(points: List<LatLng>) = points.joinToString(";") { "%.6f,%.6f".format(java.util.Locale.US, it.lon, it.lat) }

    /** [startBearing]: the way the car is heading, so a route from a moving car starts on its own road and direction. */
    fun route(points: List<LatLng>, alternatives: Int, exclude: Set<String> = emptySet(), startBearing: Double? = null): String = buildString {
        append(baseUrl.trimEnd('/')).append("/route/v1/").append(profile).append('/').append(coords(points))
        append("?overview=full&geometries=polyline6&steps=true&annotations=nodes,distance,duration")
        if (alternatives > 0 && points.size == 2) append("&alternatives=").append(alternatives)
        if (points.size > 2) append("&continue_straight=true")
        if (exclude.isNotEmpty()) append("&exclude=").append(exclude.sorted().joinToString(","))
        if (startBearing != null) {
            append("&bearings=").append(((startBearing % 360 + 360) % 360).toInt()).append(",60").append(";".repeat(points.size - 1))
            append("&radiuses=40").append(";".repeat(points.size - 1))
        }
    }

    /** Travel-time matrix between all points (for ordering multi-stop trips). */
    fun table(points: List<LatLng>): String =
        baseUrl.trimEnd('/') + "/table/v1/" + profile + "/" + coords(points) + "?annotations=duration"

    /** Map matching for recorded trips; timestamps in seconds. */
    fun match(points: List<LatLng>, timestampsS: List<Long>, radiiM: List<Int>): String = buildString {
        append(baseUrl.trimEnd('/')).append("/match/v1/").append(profile).append('/').append(coords(points))
        append("?overview=full&geometries=polyline6&steps=true&annotations=nodes,distance,duration&tidy=true&gaps=split")
        append("&timestamps=").append(timestampsS.joinToString(";"))
        append("&radiuses=").append(radiiM.joinToString(";"))
    }
}

object OsrmParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Long roads are cut at the first node after this distance so learning stays local. */
    const val MAX_SEGMENT_M = 1000.0

    fun parseRoutes(body: String, source: String): List<CandidateRoute> {
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.content
        if (code != "Ok") throw OsrmException(root["message"]?.jsonPrimitive?.content ?: "Routing failed ($code)")
        val routes = root["routes"]?.jsonArray ?: return emptyList()
        return routes.mapIndexedNotNull { i, r -> parseRoute(r.jsonObject, if (i == 0) source else "$source-alt", "$source-$i") }
    }

    /** Parses a /table response into a square matrix of seconds (unreachable = +infinity). */
    fun parseTable(body: String): Array<DoubleArray> {
        val root = json.parseToJsonElement(body).jsonObject
        if (root["code"]?.jsonPrimitive?.content != "Ok") throw OsrmException(root["message"]?.jsonPrimitive?.content ?: "Table failed")
        return root["durations"]!!.jsonArray.map { row ->
            row.jsonArray.map { it.jsonPrimitive.doubleOrNull ?: Double.POSITIVE_INFINITY }.toDoubleArray()
        }.toTypedArray()
    }

    /** /match returns "matchings"; each one is parsed like a route. */
    fun parseMatchings(body: String): List<CandidateRoute> {
        val root = json.parseToJsonElement(body).jsonObject
        val code = root["code"]?.jsonPrimitive?.content
        if (code != "Ok") throw OsrmException(root["message"]?.jsonPrimitive?.content ?: "Matching failed ($code)")
        return root["matchings"]?.jsonArray?.mapIndexedNotNull { i, m -> parseRoute(m.jsonObject, "osrm-match", "match-$i") } ?: emptyList()
    }

    private fun JsonObject.d(key: String) = this[key]?.jsonPrimitive?.doubleOrNull
    private fun JsonObject.s(key: String) = this[key]?.jsonPrimitive?.content
    private fun JsonArray.toLatLng() = LatLng(this[1].jsonPrimitive.doubleOrNull ?: 0.0, this[0].jsonPrimitive.doubleOrNull ?: 0.0)

    private class Intersection(val location: LatLng, val branches: Int, val classes: Set<String>, val lanes: List<Lane>)

    fun parseRoute(r: JsonObject, source: String, id: String): CandidateRoute? {
        val geometry = r.s("geometry")?.let { Geo.decodePolyline(it, 6) } ?: return null
        if (geometry.size < 2) return null
        val legs = r["legs"]?.jsonArray ?: return null

        // Concatenate per-leg annotations; consecutive legs share their joining coordinate.
        val nodes = ArrayList<Long>(); val dist = ArrayList<Double>(); val dur = ArrayList<Double>()
        val maneuvers = ArrayList<Maneuver>(); val intersections = ArrayList<Intersection>()
        val splitPoints = ArrayList<Triple<LatLng, String, Double>>()
        val stepNames = ArrayList<Pair<LatLng, String>>()
        var along = 0.0
        legs.forEachIndexed { li, legEl ->
            val leg = legEl.jsonObject
            val ann = leg["annotation"]?.jsonObject
            val ln = ann?.get("nodes")?.jsonArray?.map { it.jsonPrimitive.longOrNull ?: 0L } ?: emptyList()
            val ld = ann?.get("distance")?.jsonArray?.map { it.jsonPrimitive.doubleOrNull ?: 0.0 } ?: emptyList()
            val lt = ann?.get("duration")?.jsonArray?.map { it.jsonPrimitive.doubleOrNull ?: 0.0 } ?: emptyList()
            if (li > 0 && nodes.isNotEmpty() && ln.isNotEmpty() && ln.first() == nodes.last()) nodes.addAll(ln.drop(1)) else nodes.addAll(ln)
            dist.addAll(ld); dur.addAll(lt)
            leg["steps"]?.jsonArray?.forEach { stEl ->
                val st = stEl.jsonObject
                val m = st["maneuver"]?.jsonObject ?: return@forEach
                val type = ManeuverType.parse(m.s("type"))
                val name = st.s("name").orEmpty()
                val ints = st["intersections"]?.jsonArray ?: JsonArray(emptyList())
                val firstLanes = ints.firstOrNull()?.jsonObject?.let { lanesOf(it) } ?: emptyList()
                val loc = m["location"]?.jsonArray?.toLatLng() ?: return@forEach
                // Skip intermediate "arrive/depart" pairs at via points: they are not real maneuvers.
                val isViaJoin = (type == ManeuverType.ARRIVE && li < legs.size - 1) || (type == ManeuverType.DEPART && li > 0)
                if (!isViaJoin) maneuvers += Maneuver(
                    type = type, modifier = m.s("modifier"), location = loc,
                    bearingBefore = m["bearing_before"]?.jsonPrimitive?.intOrNull ?: 0,
                    bearingAfter = m["bearing_after"]?.jsonPrimitive?.intOrNull ?: 0,
                    exit = m["exit"]?.jsonPrimitive?.intOrNull, roadName = name, roadRef = st.s("ref"),
                    destinations = st.s("destinations"), distanceAlongM = along, lanes = firstLanes,
                    wrongBearing = ints.firstOrNull()?.jsonObject?.let { io ->
                        val bs = io["bearings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
                        val out = io["out"]?.jsonPrimitive?.intOrNull; val inn = io["in"]?.jsonPrimitive?.intOrNull
                        val entry = io["entry"]?.jsonArray?.map { it.jsonPrimitive.content == "true" } ?: emptyList()
                        if (out == null || out !in bs.indices) null
                        else bs.indices.filter { it != out && it != inn && entry.getOrElse(it) { false } }
                            .minByOrNull { Geo.angleDiff(bs[out].toDouble(), bs[it].toDouble()) }?.let { bs[it] }
                    },
                )
                stepNames += loc to name
                ints.forEachIndexed { k, iEl ->
                    val io = iEl.jsonObject
                    val iloc = io["location"]?.jsonArray?.toLatLng() ?: return@forEachIndexed
                    val classes = io["classes"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() ?: emptySet()
                    val bearings = io["bearings"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
                    intersections += Intersection(iloc, bearings.size, classes, lanesOf(io))
                    // Silent split: another enterable branch within 35 degrees of the way we go, at a point with no instruction.
                    if (k > 0 || type == ManeuverType.CONTINUE || type == ManeuverType.NEW_NAME) {
                        val out = io["out"]?.jsonPrimitive?.intOrNull; val inn = io["in"]?.jsonPrimitive?.intOrNull
                        val entry = io["entry"]?.jsonArray?.map { it.jsonPrimitive.content == "true" } ?: emptyList()
                        if (out != null && out in bearings.indices) {
                            val ob = bearings[out].toDouble()
                            val other = bearings.indices.filter { it != out && it != inn && entry.getOrElse(it) { false } }
                                .map { Geo.turnDeg(ob, bearings[it].toDouble()) }.filter { kotlin.math.abs(it) <= 35.0 }
                                .minByOrNull { kotlin.math.abs(it) }
                            if (other != null) splitPoints += Triple(iloc, if (other < 0) "right" else "left", kotlin.math.abs(other))
                        }
                    }
                }
                along += st.d("distance") ?: 0.0
            }
        }
        // Fall back gracefully when annotations are missing (e.g. a server without node output).
        val n = geometry.size
        if (nodes.size != n) {
            nodes.clear(); for (i in 0 until n) nodes += -(i + 1).toLong()
        }
        val edgeDist = DoubleArray(n - 1) { i -> dist.getOrNull(i) ?: Geo.distanceM(geometry[i], geometry[i + 1]) }
        val edgeDur = DoubleArray(n - 1) { i -> dur.getOrNull(i) ?: (edgeDist[i] / 11.0) }

        // Map junctions and maneuvers onto geometry vertices (walking forward, so loops can't confuse it).
        val cum = DoubleArray(n).also { c -> for (i in 1 until n) c[i] = c[i - 1] + edgeDist[i - 1] }
        val junctionIdx = sortedSetOf<Int>()
        val classAt = HashMap<Int, Set<String>>()
        val armsAt = HashMap<Int, Int>(); val lanesAt = HashMap<Int, Int>()
        var cursor = 0
        for (it in intersections) {
            val idx = nearestVertex(geometry, it.location, cursor) ?: continue
            cursor = idx
            if (it.branches >= 3) { junctionIdx += idx; armsAt[idx] = it.branches; if (it.lanes.isNotEmpty()) lanesAt[idx] = it.lanes.size }
            if (it.classes.isNotEmpty()) classAt[idx] = it.classes
        }
        val names = ArrayList<Pair<Int, String>>()
        cursor = 0
        for ((loc, nm) in stepNames) {
            val idx = nearestVertex(geometry, loc, cursor) ?: continue
            cursor = idx; names += idx to nm
        }
        // Real distances for maneuvers (OSRM step distances can drift slightly from annotation sums).
        cursor = 0
        val fixedManeuvers = maneuvers.map { m ->
            val idx = nearestVertex(geometry, m.location, cursor)
            if (idx != null) { cursor = idx; m.copy(distanceAlongM = cum[idx]) } else m
        }

        // Cut into segments: at physical junctions, and every MAX_SEGMENT_M on long roads.
        val segments = ArrayList<RoadSegment>()
        var start = 0
        var currentClasses: Set<String> = classAt[0] ?: emptySet()
        fun nameAt(idx: Int): String = names.lastOrNull { it.first <= idx }?.second.orEmpty()
        for (i in 1 until n) {
            val isJunction = i in junctionIdx
            val tooLong = cum[i] - cum[start] >= MAX_SEGMENT_M
            if (isJunction || tooLong || i == n - 1) {
                val len = cum[i] - cum[start]
                if (len > 0.5) {
                    var t = 0.0; var heading = 0.0
                    for (k in start until i) t += edgeDur[k]
                    for (k in start + 1 until i) heading += abs(Geo.turnDeg(Geo.bearingDeg(geometry[k - 1], geometry[k]), Geo.bearingDeg(geometry[k], geometry[k + 1])))
                    // A segment is "complete" (learnable) only if the trip passed through both of its ends:
                    // the first segment starts wherever the trip began, the last ends at the destination.
                    val startsAtCut = start > 0
                    val endsAtJunction = i in junctionIdx || (tooLong && i != n - 1)
                    val classes = (start until i).mapNotNull { classAt[it] }.flatten().toSet().ifEmpty { currentClasses }
                    currentClasses = classes
                    segments += RoadSegment(
                        id = "${nodes[start]}-${nodes[i]}", fromNode = nodes[start], toNode = nodes[i],
                        startIndex = start, endIndex = i, startDistanceM = cum[start], lengthM = len, baseDurationS = t,
                        roadName = nameAt(start), classes = classes,
                        complete = startsAtCut && endsAtJunction && nodes[start] > 0 && nodes[i] > 0,
                        headingChangeDeg = heading,
                        endArms = armsAt[i] ?: 0,
                        endTurnDeg = if (i in 1 until n - 1) Geo.turnDeg(Geo.bearingDeg(geometry[i - 1], geometry[i]), Geo.bearingDeg(geometry[i], geometry[i + 1])) else 0.0,
                        endLanes = lanesAt[i] ?: 0,
                    )
                }
                start = i
            }
        }
        // The first segment starts mid-road (wherever the trip began), so it is never "complete".
        val totalDist = r.d("distance") ?: cum.last()
        val totalDur = r.d("duration") ?: edgeDur.sum()
        return CandidateRoute(
            id = id, source = source, geometry = geometry, nodes = nodes.toList(),
            distanceM = totalDist, baseDurationS = totalDur, segments = segments, maneuvers = fixedManeuvers,
            junctionDistancesM = junctionIdx.map { cum[it] },
            splits = run {
                var cur = 0
                splitPoints.mapNotNull { (loc, keep, ang) ->
                    val idx = nearestVertex(geometry, loc, cur) ?: return@mapNotNull null
                    cur = idx
                    // A turn instruction right there already tells the driver what to do.
                    if (fixedManeuvers.any { abs(it.distanceAlongM - cum[idx]) < 60 && it.type != ManeuverType.CONTINUE && it.type != ManeuverType.NEW_NAME }) null
                    else RoadSplit(cum[idx], keep, ang, loc)
                }
            },
        )
    }

    private fun lanesOf(io: JsonObject): List<Lane> = io["lanes"]?.jsonArray?.map { l ->
        val lo = l.jsonObject
        Lane(lo["indications"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList(), lo["valid"]?.jsonPrimitive?.booleanOrNull ?: false)
    } ?: emptyList()

    private fun nearestVertex(g: List<LatLng>, p: LatLng, from: Int): Int? {
        var best = -1; var bestD = Double.MAX_VALUE
        for (i in from until g.size) {
            val d = Geo.distanceM(g[i], p)
            if (d < bestD) { bestD = d; best = i }
            if (d < 0.5) break
        }
        return if (best >= 0 && bestD < 15.0) best else null
    }
}
