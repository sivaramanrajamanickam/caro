package app.caro.core.model

import app.caro.core.geo.LatLng
import app.caro.core.geo.MeasuredLine

/** OSRM maneuver types, kept close to the source so instructions stay faithful to map data. */
enum class ManeuverType {
    DEPART, ARRIVE, TURN, CONTINUE, NEW_NAME, MERGE, ON_RAMP, OFF_RAMP, FORK, END_OF_ROAD,
    ROUNDABOUT, ROTARY, ROUNDABOUT_TURN, EXIT_ROUNDABOUT, EXIT_ROTARY, NOTIFICATION, USE_LANE, OTHER;

    companion object {
        fun parse(s: String?): ManeuverType = when (s) {
            "depart" -> DEPART; "arrive" -> ARRIVE; "turn" -> TURN; "continue" -> CONTINUE
            "new name" -> NEW_NAME; "merge" -> MERGE; "on ramp" -> ON_RAMP; "off ramp" -> OFF_RAMP
            "fork" -> FORK; "end of road" -> END_OF_ROAD; "roundabout" -> ROUNDABOUT; "rotary" -> ROTARY
            "roundabout turn" -> ROUNDABOUT_TURN; "exit roundabout" -> EXIT_ROUNDABOUT
            "exit rotary" -> EXIT_ROTARY; "notification" -> NOTIFICATION; "use lane" -> USE_LANE
            else -> OTHER
        }
    }
}

/** One lane at an intersection, as tagged in OpenStreetMap (turn:lanes). Lane 0 is the leftmost. */
/** [preferred]: the lane CARO advises (a valid lane that also suits the turn after this one). */
data class Lane(val indications: List<String>, val valid: Boolean, val preferred: Boolean = false)

data class Maneuver(
    val type: ManeuverType,
    val modifier: String?,          // "left", "slight right", "uturn", ...
    val location: LatLng,
    val bearingBefore: Int,
    val bearingAfter: Int,
    val exit: Int?,
    val roadName: String,
    val roadRef: String?,
    val destinations: String?,
    val distanceAlongM: Double,     // from the route start
    val lanes: List<Lane>,          // empty when the map has no lane data here
    /** Bearing of the other road a driver is most likely to take by mistake here (closest to ours), if any. */
    val wrongBearing: Int? = null,
)

/**
 * A directional road segment between two physical junctions (or a 1 km cut on long roads).
 * The id is built from the OSM node ids at both ends, so the same stretch of road gets the
 * same id in every route that uses it, and the reverse direction gets a different id.
 */
data class RoadSegment(
    val id: String,
    val fromNode: Long,
    val toNode: Long,
    val startIndex: Int,            // geometry vertex index in the route
    val endIndex: Int,
    val startDistanceM: Double,
    val lengthM: Double,
    val baseDurationS: Double,      // routing-profile estimate (cold-start prior)
    val roadName: String,
    val classes: Set<String>,       // motorway, toll, tunnel, ferry, restricted
    val complete: Boolean,          // starts and ends at a real junction (eligible for learning)
    val headingChangeDeg: Double,   // total absolute heading change along the segment
    val endArms: Int = 0,           // roads meeting at the end junction (0 = not a junction)
    val endTurnDeg: Double = 0.0,   // turn made there: + right (across traffic in Malaysia), - left
    val endLanes: Int = 0,          // lanes on the approach, when the map has them (bigger = bigger junction)
) {
    val endDistanceM get() = startDistanceM + lengthM
    val baseSpeedKmh get() = if (baseDurationS > 0) lengthM / baseDurationS * 3.6 else 0.0
}

data class CandidateRoute(
    val id: String,
    val source: String,             // "osrm-main", "osrm-alt", "osrm-via"
    val geometry: List<LatLng>,
    val nodes: List<Long>,
    val distanceM: Double,
    val baseDurationS: Double,
    val segments: List<RoadSegment>,
    val maneuvers: List<Maneuver>,
    /** Distances along the route of every physical junction (3+ ways meet). */
    val junctionDistancesM: List<Double>,
    /** Places where the road splits into near-parallel branches without a turn instruction (flyover / underpass / slip road). */
    val splits: List<RoadSplit> = emptyList(),
) {
    val line: MeasuredLine by lazy { MeasuredLine(geometry) }

    /** Directional node pairs, used to measure overlap between candidates. */
    val edgeKeys: Set<Long> by lazy {
        val s = HashSet<Long>(nodes.size)
        for (i in 1 until nodes.size) if (nodes[i] != nodes[i - 1]) s += nodes[i - 1] * 31 + nodes[i]
        s
    }

    fun mainRoads(max: Int = 2): List<String> = segments
        .filter { it.roadName.isNotBlank() }
        .groupBy { it.roadName }
        .mapValues { (_, v) -> v.sumOf { it.lengthM } }
        .entries.sortedByDescending { it.value }.take(max).map { it.key }
}


/**
 * The road divides into branches heading almost the same way (typically a flyover vs. the road below it,
 * or a slip road). [keepSide] is the side the driver must keep to stay on the route ("left"/"right").
 */
data class RoadSplit(val distanceAlongM: Double, val keepSide: String, val angleDeg: Double, val location: app.caro.core.geo.LatLng)
