package app.caro.core.nav

import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.model.CandidateRoute
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType
import app.caro.core.predict.CongestionLevel
import app.caro.core.score.RouteEvaluation

data class Fix(
    val timeMs: Long,
    val position: LatLng,
    val accuracyM: Double,
    val speedMps: Double?,
    val bearingDeg: Double?,
)

data class NavState(
    val snapped: LatLng,
    val bearingDeg: Double,
    val distanceAlongM: Double,
    val remainingM: Double,
    val remainingS: Double,
    val nextManeuver: Maneuver?,
    val distanceToManeuverM: Double,
    val thenManeuver: Maneuver?,
    val currentRoad: String,
    val offRoute: Boolean,
    val arrived: Boolean,
    val speedKmh: Double,
)

/**
 * Follows the driver along the active route: snaps GPS onto the route (searching forward from the
 * last position so parallel roads can't steal the match), tracks progress, and detects leaving the route.
 */
class RouteTracker(val route: CandidateRoute, private val evaluation: RouteEvaluation?) {
    private val line = route.line
    private var lastIndex = 0
    private var lastAlong = 0.0
    private var lastSpeed = 0.0
    private var lastFixMs = 0L
    private var lastGood: LatLng? = null
    private var offStreak = ArrayList<Pair<Long, Double>>()   // (time, offset) of consecutive off-route fixes
    private var confirmedOff = false
    /** Fixes ignored as physically impossible (for diagnostics / tests). */
    var rejectedFixes = 0
        private set

    /**
     * GPS safeguards, so the car never "flies" off the road:
     *  1. A fix further from the last good one than the car could possibly have moved (from its speed and the time
     *     since) or with poor accuracy is ignored. The car keeps moving along the route at its last speed instead
     *     (dead reckoning), or stays put if it was stopped.
     *  2. While stopped (traffic, lights) the position is held; GPS wander doesn't move the car.
     *  3. The car is always drawn ON the route. It only leaves the route when the driver has really left it:
     *     several consistent fixes, moving, getting further from the route, over at least ~5 seconds.
     */
    fun update(fix: Fix): NavState {
        val dt = if (lastFixMs == 0L) 1.0 else ((fix.timeMs - lastFixMs) / 1000.0).coerceIn(0.2, 30.0)
        lastFixMs = fix.timeMs
        val speedNow = fix.speedMps ?: lastSpeed
        val maxMoveM = (maxOf(lastSpeed, speedNow) + 4.0) * dt * 1.5 + minOf(fix.accuracyM, 30.0) + 10.0
        val jumpM = lastGood?.let { Geo.distanceM(it, fix.position) } ?: 0.0
        val plausible = fix.accuracyM <= 60.0 && (lastGood == null || jumpM <= maxMoveM)

        if (!plausible) {
            rejectedFixes++
            // Dead reckoning along the route at the last known speed (but never more than 150 m on guesswork).
            if (lastSpeed > 2.0 && !confirmedOff) lastAlong = minOf(line.lengthM, lastAlong + minOf(lastSpeed * dt * 0.9, 150.0))
            return state(onRoute = !confirmedOff, fix = fix, snapPoint = null, snapBearing = null)
        }
        val firstFix = lastGood == null
        lastGood = fix.position
        fix.speedMps?.let { lastSpeed = it }
        noteSpeed(fix.speedMps, fix.timeMs)
        val stopped = speedNow < 1.2

        val window = 60  // vertices ahead to search: enough for a few hundred metres on urban roads
        val snap = line.snap(fix.position, (lastIndex - 3).coerceAtLeast(0), (lastIndex + window).coerceAtMost(line.points.size - 1))
            ?: line.snap(fix.position)
            ?: return state(onRoute = true, fix = fix, snapPoint = null, snapBearing = null)
        val headingOk = fix.bearingDeg == null || speedNow < 3 || Geo.angleDiff(fix.bearingDeg, snap.bearingDeg) < 75
        val tolerance = 35.0 + fix.accuracyM.coerceAtMost(40.0)
        val near = snap.offsetM <= tolerance && headingOk

        if (near) {
            offStreak.clear(); confirmedOff = false
            // Forward only (small backward slack for GPS noise); hold still while stopped.
            val advance = snap.distanceAlongM - lastAlong
            if (firstFix || (!stopped && advance >= -25 && advance <= maxMoveM + 30)) {
                lastAlong = maxOf(lastAlong, snap.distanceAlongM); lastIndex = snap.index
            } else if (stopped && advance > fix.accuracyM + 15 && advance <= maxMoveM + 30) {
                lastAlong = snap.distanceAlongM; lastIndex = snap.index   // crept forward in a jam
            }
        } else if (!stopped) {
            offStreak += fix.timeMs to snap.offsetM
            if (offStreak.size > 8) offStreak.removeAt(0)
            val spanS = (offStreak.last().first - offStreak.first().first) / 1000.0
            val growing = offStreak.size >= 3 && offStreak.last().second >= offStreak[offStreak.size - 3].second - 5
            val clearlyAway = snap.offsetM > tolerance * 2
            confirmedOff = offStreak.size >= (if (clearlyAway) 3 else 5) && spanS >= 5.0 && growing
            // Not sure yet whether the driver left the route: draw the car where it really is (not held back at the
            // junction), so it never jumps backwards to the route and then forwards again.
            if (!confirmedOff) return state(onRoute = true, fix = fix, snapPoint = fix.position, snapBearing = fix.bearingDeg)
        }
        return state(onRoute = !confirmedOff, fix = fix, snapPoint = null, snapBearing = null)
    }

    // ---- time remaining: live speed for the next few minutes, the learned road times (scaled by your pace) after that ----
    private var startMs = 0L
    private var startAlong = 0.0
    private var speedEma = -1.0
    private var speedEmaMs = 0L
    private var pace = 1.0
    private var shownS = -1.0

    /** Predicted seconds from the start of the route to [along] (learned/predicted times per road segment). */
    private fun predictedTo(along: Double): Double {
        val ev = evaluation ?: return along / 11.0
        return ev.segments.sumOf { s ->
            when {
                s.segment.endDistanceM <= along -> s.prediction.meanS
                s.segment.startDistanceM >= along -> 0.0
                else -> s.prediction.meanS * (along - s.segment.startDistanceM) / s.segment.lengthM.coerceAtLeast(1.0)
            }
        }
    }

    private fun noteSpeed(speedMps: Double?, timeMs: Long) {
        val v = speedMps ?: return
        if (speedEma < 0) { speedEma = v; speedEmaMs = timeMs; return }
        val dt = ((timeMs - speedEmaMs) / 1000.0).coerceIn(0.0, 30.0); speedEmaMs = timeMs
        speedEma += (v - speedEma) * (1 - kotlin.math.exp(-dt / 20.0))   // ~20 s average: ignores a brake tap, follows a real change
    }

    /**
     * Seconds to the destination. The next stretch (what you'd cover in ~2.5 minutes at your current average speed)
     * uses that speed: if nothing changes drastically, that's where you'll be. Beyond it, the road-by-road prediction,
     * scaled by how your actual pace on this trip compares with the prediction so far. Updates every GPS fix.
     */
    private fun eta(along: Double, remainingM: Double, nowMs: Long): Double {
        if (startMs == 0L) { startMs = nowMs; startAlong = along }
        val total = predictedTo(line.lengthM)
        val predRest = (total - predictedTo(along)).coerceAtLeast(0.0)
        val elapsedS = (nowMs - startMs) / 1000.0
        val predDone = predictedTo(along) - predictedTo(startAlong)
        if (elapsedS >= 90 && along - startAlong >= 800 && predDone > 30) {
            val ratio = (elapsedS / predDone).coerceIn(0.6, 2.5)
            pace += (ratio - pace) * 0.1
        }
        val v = speedEma
        val target = if (v >= 2.5 && remainingM > 0) {
            val horizon = minOf(remainingM, maxOf(400.0, v * 150))
            val nearS = horizon / v
            val restPred = (total - predictedTo(along + horizon)).coerceAtLeast(0.0)
            nearS + restPred * pace
        } else predRest * pace   // stopped or crawling: the usual time for the rest, at your pace
        // Settle smoothly (no jumping between fixes) but follow real changes within a few seconds.
        shownS = if (shownS < 0) target else shownS + (target - shownS) * 0.35
        return shownS.coerceAtLeast(0.0)
    }

    private fun state(onRoute: Boolean, fix: Fix, snapPoint: LatLng?, snapBearing: Double?): NavState {
        val along = lastAlong
        val idx = route.maneuvers.indexOfFirst { it.distanceAlongM > along + 5 }
        val next = route.maneuvers.getOrNull(idx)
        val then = if (idx >= 0) route.maneuvers.getOrNull(idx + 1) else null
        val remainingM = (line.lengthM - along).coerceAtLeast(0.0)
        val remainingS = eta(along, remainingM, fix.timeMs)
        val road = route.segments.lastOrNull { it.startDistanceM <= along }?.roadName.orEmpty()
        val onLine = line.pointAt(along)
        val i = line.indexAt(along).coerceIn(0, maxOf(0, line.points.size - 2))
        val lineBearing = if (line.points.size >= 2) Geo.bearingDeg(line.points[i], line.points[i + 1]) else (fix.bearingDeg ?: 0.0)
        return NavState(
            snapped = if (onRoute) (snapPoint ?: onLine) else (lastGood ?: fix.position),
            bearingDeg = if (onRoute) (snapBearing ?: lineBearing) else (fix.bearingDeg ?: lineBearing),
            distanceAlongM = along, remainingM = remainingM, remainingS = remainingS,
            nextManeuver = next, distanceToManeuverM = next?.let { it.distanceAlongM - along } ?: remainingM,
            thenManeuver = then, currentRoad = road,
            offRoute = !onRoute,
            arrived = remainingM < 30 || (next?.type == ManeuverType.ARRIVE && next.distanceAlongM - along < 25),
            speedKmh = lastSpeed * 3.6,
        )
    }
}

enum class AlertKind { MANEUVER_FAR, MANEUVER_MID, MANEUVER_NOW, LANE, BEND, TRAFFIC, REROUTE, REPORT }

data class Alert(val id: String, val kind: AlertKind, val text: String, val speak: Boolean = true, val urgent: Boolean = false)

/**
 * Plans spoken + on-screen pre-alerts. Distances scale with speed so a driver at 100 km/h gets
 * the same warning time as one at 40 km/h. Each alert fires once.
 */
class AlertPlanner(private val route: CandidateRoute, private val evaluation: RouteEvaluation?) {
    private val fired = HashSet<String>()
    private val bends = BendDetector.detect(route.line, route.maneuvers)

    fun bendsAhead() = bends

    /** Live drivers' reports (accident, jam, flood, police, speed camera, hazard) near the route; refreshed every few minutes. */
    // ---- cost of missing a turn: extra distance if the driver takes the other road at an upcoming decision ----
    /** Maneuver along-distance (int) -> extra metres to the destination if it is missed. */
    val missedCostM = java.util.concurrent.ConcurrentHashMap<Int, Double>()
    private val missedChecked = HashSet<Int>()

    /** The next real decisions (turns, exits, forks) 250 m - 3 km ahead whose miss-cost isn't known yet. */
    fun missedChecksDue(alongM: Double): List<Maneuver> = route.maneuvers.filter { m ->
        m.wrongBearing != null && m.distanceAlongM - alongM in 250.0..3000.0 && m.distanceAlongM.toInt() !in missedChecked &&
            m.type !in setOf(ManeuverType.DEPART, ManeuverType.ARRIVE, ManeuverType.CONTINUE, ManeuverType.NEW_NAME, ManeuverType.NOTIFICATION)
    }.take(1).onEach { missedChecked += it.distanceAlongM.toInt() }

    /** A point 50 m down the wrong road at [m], to route from (with its bearing). */
    fun wrongStart(m: Maneuver): LatLng {
        val b = Math.toRadians((m.wrongBearing ?: m.bearingAfter).toDouble())
        val d = 50.0
        return LatLng(m.location.lat + kotlin.math.cos(b) * d / 111_320.0,
            m.location.lon + kotlin.math.sin(b) * d / (111_320.0 * kotlin.math.cos(Math.toRadians(m.location.lat))))
    }

    /** Records the cost once the wrong-branch route is known ([wrongDistanceM] from [wrongStart] to the destination). */
    fun setMissedCost(m: Maneuver, wrongDistanceM: Double) {
        val right = route.line.lengthM - m.distanceAlongM
        missedCostM[m.distanceAlongM.toInt()] = (wrongDistanceM + 50.0 - right).coerceAtLeast(0.0)
    }

    @Volatile var reports: List<app.caro.core.score.RoadReport> = emptyList()
    /** Toll plazas on the route (distance along, plaza); set once when the route starts. */
    @Volatile var tolls: List<Pair<Double, app.caro.core.score.TollPlaza>> = emptyList()

    // ---- flyover / underpass hints (filled in from drivers' answers and the map tiles as the car approaches) ----
    private val levelHints = java.util.concurrent.ConcurrentHashMap<Int, LevelCall>()
    private val levelTried = HashMap<Int, Long>()
    private val decisionPoints: List<Double> = (route.maneuvers.filter { it.type != ManeuverType.DEPART && it.type != ManeuverType.ARRIVE }
        .map { it.distanceAlongM } + route.splits.map { it.distanceAlongM }).distinctBy { it.toInt() / 25 }.sorted()

    fun levelHintAt(alongM: Double): LevelHint? = levelHints[alongM.toInt()]?.hint
    fun levelCallAt(alongM: Double): LevelCall? = levelHints[alongM.toInt()]
    fun spotAt(alongM: Double): Spot = RoadLevels.spot(route.line, alongM)

    /** Junctions/splits 150 m–1.2 km ahead whose flyover question isn't answered yet (retry every 5 s while map tiles load). */
    fun levelChecksDue(alongM: Double, nowMs: Long): List<Double> = decisionPoints.filter { d ->
        val k = d.toInt()
        d - alongM in 150.0..1200.0 && levelHints[k] == null && (levelTried[k]?.let { it >= 0 && nowMs - it > 5000 } ?: true)
    }

    /** The map area to look at for one junction: the route from just before it to 900 m after (to see a flyover end), plus 80 m. */
    fun levelArea(atM: Double): app.caro.core.geo.Box {
        val pts = generateSequence(atM - 60) { it + 30 }.takeWhile { it <= atM + 900 }.map { route.line.pointAt(it) }.toList()
        val pad = 80 / 111_320.0
        return app.caro.core.geo.Box(pts.minOf { it.lat } - pad, pts.minOf { it.lon } - pad, pts.maxOf { it.lat } + pad, pts.maxOf { it.lon } + pad)
    }

    /** Drivers' answers win; then the map's bridge/tunnel tags; then a guess from road shapes. */
    fun checkLevel(atM: Double, pieces: List<RoadPiece>, nowMs: Long, records: List<StructureRecord> = emptyList()): LevelCall? {
        val k = atM.toInt()
        val (known, none) = RoadLevels.fromRecords(spotAt(atM), records)
        if (none) { levelTried[k] = -1; return null }
        if (known != null) { levelTried[k] = -1; return LevelCall(known, LevelSource.CONFIRMED).also { levelHints[k] = it } }
        if (pieces.isEmpty()) { levelTried[k] = nowMs; return null }   // tiles not loaded yet
        levelTried[k] = -1
        RoadLevels.decide(route.line, atM, pieces)?.let { return LevelCall(it, LevelSource.MAP).also { c -> levelHints[k] = c } }
        if (RoadLevels.onlyRoadStructures(pieces).any { it.level != 0 }) return null   // the map does tag structures here, just not a split one
        return RoadLevels.infer(route.line, atM, pieces, route.junctionDistancesM)?.let { LevelCall(it, LevelSource.GUESS).also { c -> levelHints[k] = c } }
    }

    /** Multi-lane road at this point? (fast road class; lane advice matters most there) */
    private fun wideAt(alongM: Double): Boolean {
        val seg = route.segments.lastOrNull { it.startDistanceM <= alongM - 1 } ?: route.segments.firstOrNull() ?: return false
        return "motorway" in seg.classes || seg.baseSpeedKmh >= 50 || seg.endLanes >= 2
    }

    fun alerts(state: NavState): List<Alert> {
        val out = ArrayList<Alert>()
        val v = (state.speedKmh / 3.6).coerceAtLeast(8.0)   // m/s, floor for slow city driving
        val m = state.nextManeuver
        if (m != null && m.type != ManeuverType.DEPART) {
            val d = state.distanceToManeuverM
            val far = maxOf(600.0, v * 35); val mid = maxOf(200.0, v * 14); val now = maxOf(40.0, v * 4.5)
            val key = "${m.distanceAlongM.toInt()}"
            val text = Instructions.text(m)
            when {
                d <= now -> fire(out, "now$key", AlertKind.MANEUVER_NOW, if (m.type == ManeuverType.ARRIVE) text else "$text now", urgent = true)
                d <= mid -> {
                    fire(out, "mid$key", AlertKind.MANEUVER_MID, "In ${Instructions.distance(d)}, ${text.replaceFirstChar { it.lowercase() }}")
                    Instructions.laneAdvice(m.lanes)?.let { fire(out, "lane$key", AlertKind.LANE, "$it to ${text.replaceFirstChar { c -> c.lowercase() }}", urgent = true) }
                }
                d <= far && d > mid * 1.5 && m.type != ManeuverType.ARRIVE ->
                    fire(out, "far$key", AlertKind.MANEUVER_FAR, "In ${Instructions.distance(d)}, ${text.replaceFirstChar { it.lowercase() }}")
            }
            // Critical decisions: missing this one costs a long detour, so say so early (and how much).
            missedCostM[m.distanceAlongM.toInt()]?.takeIf { it >= 2000 }?.let { cost ->
                val warnAt = if (cost >= 5000) maxOf(1200.0, v * 55) else maxOf(700.0, v * 35)
                val km = if (cost >= 10_000) "${(cost / 1000).toInt()} km" else "%.1f km".format(java.util.Locale.US, cost / 1000)
                if (d in (mid * 1.2)..warnAt) fire(out, "miss$key", AlertKind.LANE,
                    "Important: ${text.replaceFirstChar { it.lowercase() }} in ${Instructions.distance(d)}. Missing it adds about $km.", urgent = cost >= 5000)
            }
            // Lane changes need more time on fast roads: warn early as well.
            if (d in mid..far) Instructions.laneAdvice(m.lanes)?.let { fire(out, "lanefar$key", AlertKind.LANE, "Lane change ahead: ${it.replaceFirstChar { c -> c.lowercase() }}") }
            // No lane data in the map: on wide roads, still tell the driver which side to be on, early enough
            // (about 300 m, more at speed) and again by ~100 m, before the turn, ramp, fork or flyover split.
            if (m.lanes.isEmpty() && wideAt(m.distanceAlongM)) Instructions.sideFor(m)?.let { side ->
                val prepare = maxOf(300.0, v * 20); val last = maxOf(100.0, v * 7)
                if (d in (prepare * 0.6)..prepare) fire(out, "lprep$key", AlertKind.LANE, "Move to the $side lane now: ${text.replaceFirstChar { it.lowercase() }} in ${Instructions.distance(d)}")
                else if (d in (last * 0.5)..last && "lprep$key" !in fired) fire(out, "llast$key", AlertKind.LANE, "Keep $side: ${text.replaceFirstChar { it.lowercase() }}", urgent = true)
            }
        }
        // Road splits with no turn instruction (flyover vs. road below, slip roads): say which side to keep.
        for (sp in route.splits) {
            val d = sp.distanceAlongM - state.distanceAlongM
            if (d < 0 || !wideAt(sp.distanceAlongM)) continue
            val prepare = maxOf(300.0, v * 18); val last = maxOf(100.0, v * 6)
            val key = "${sp.distanceAlongM.toInt()}"
            if (levelHints[sp.distanceAlongM.toInt()] != null) continue   // the flyover hint below says it better
            if (d in (prepare * 0.6)..prepare) fire(out, "split$key", AlertKind.LANE, "Road splits ahead (flyover or slip road): keep ${sp.keepSide} to stay on route")
            else if (d in (last * 0.4)..last) fire(out, "splitnow$key", AlertKind.LANE, "Keep ${sp.keepSide}", urgent = true)
        }
        // Flyover / underpass: say plainly whether to go up, stay low, or take the underpass.
        for ((k, call) in levelHints) {
            // Shape guesses are never announced while driving (too many wrong ones). They are only checked later
            // against the full map's road connections; drivers' answers and the map's own bridge tags are announced.
            if (call.source == LevelSource.GUESS) continue
            val h = call.hint
            val d = k - state.distanceAlongM
            if (d < 0) continue
            val prepare = maxOf(350.0, v * 20); val last = maxOf(120.0, v * 7)
            val split = route.splits.firstOrNull { it.distanceAlongM.toInt() == k }
            val what = (if (call.source == LevelSource.GUESS) "Probably a " else "") +
                (if (h == LevelHint.UP || h == LevelHint.STAY_LOW) "flyover" else "underpass").let { if (call.source == LevelSource.GUESS) it else it.replaceFirstChar { c -> c.uppercase() } }
            val side = split?.let { " Keep ${it.keepSide}." } ?: ""
            if (d in last..prepare) fire(out, "lvl$k", AlertKind.LANE, "$what ahead in ${Instructions.distance(d)}: ${h.phrase}.$side")
            else if (d in (last * 0.4)..last) fire(out, "lvlnow$k", AlertKind.LANE, h.short + (split?.let { ", keep ${it.keepSide}" } ?: ""), urgent = true)
        }
        // Drivers' reports ahead on the route: announced once, early enough to act on.
        for ((d, r) in app.caro.core.score.ReportPenalty.ahead(route.line, state.distanceAlongM, reports, maxOf(900.0, v * 45))) {
            val key = "rep${r.kind}${(r.position.lat * 2000).toInt()}${(r.position.lon * 2000).toInt()}"
            val warnAt = if (r.kind == app.caro.core.score.ReportKind.SPEEDCAM || r.kind == app.caro.core.score.ReportKind.POLICE) maxOf(400.0, v * 22) else maxOf(900.0, v * 45)
            if (d > warnAt || d < 60) continue
            val age = if (r.kind == app.caro.core.score.ReportKind.SPEEDCAM) "" else ", reported ${app.caro.core.score.ReportPenalty.ago(r.ageMin)}"
            fire(out, key, AlertKind.REPORT, "${r.kind.spoken} ahead in ${Instructions.distance(d)}$age")
        }
        // Toll plazas: a heads-up to get the card ready.
        for ((at, t) in tolls) {
            val d = at - state.distanceAlongM
            if (d < 100 || d > maxOf(1000.0, v * 50)) continue
            fire(out, "toll${at.toInt()}", AlertKind.REPORT, "Toll plaza ahead in ${Instructions.distance(d)}" + (t.name.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""))
        }
        // Sharp bends that are not junction turns.
        for (b in bends) {
            val d = b.distanceAlongM - state.distanceAlongM
            if (d < 0 || d > maxOf(250.0, v * 10)) continue
            val tooFast = state.speedKmh > b.advisoryKmh + 10
            fire(out, "bend${b.distanceAlongM.toInt()}", AlertKind.BEND,
                if (tooFast) "Sharp ${b.direction} bend ahead, slow down to about ${(b.advisoryKmh / 5).toInt() * 5} km/h" else "Sharp ${b.direction} bend ahead",
                urgent = tooFast)
        }
        // Slow traffic ahead: predicted or live congestion on segments in the next ~2.5 km.
        evaluation?.segments?.firstOrNull { s ->
            val d = s.segment.startDistanceM - state.distanceAlongM
            d in 150.0..2500.0 && s.prediction.congestion.ordinal in CongestionLevel.HEAVY.ordinal..CongestionLevel.SEVERE.ordinal
        }?.let { s ->
            val d = s.segment.startDistanceM - state.distanceAlongM
            val what = if (s.prediction.congestionIsLive) "Slow traffic reported" else "Usually slow traffic"
            fire(out, "traffic${s.segment.id}", AlertKind.TRAFFIC, "$what in ${Instructions.distance(d)}${s.segment.roadName.takeIf { it.isNotBlank() }?.let { " on $it" } ?: ""}, be ready to slow down")
        }
        return out
    }

    private fun fire(out: MutableList<Alert>, id: String, kind: AlertKind, text: String, urgent: Boolean = false) {
        if (fired.add(id)) out += Alert(id, kind, text, speak = true, urgent = urgent)
    }
}

data class SwitchSuggestion(val alternative: RouteEvaluation, val savingS: Double, val reason: String)

/**
 * Route stability (hysteresis): a new route is only suggested when it saves enough time, the
 * saving holds over consecutive checks, and the driver can still physically take it.
 */
class StabilityPolicy(
    val minSavingS: Double = 120.0,
    val minSavingFraction: Double = 0.08,
    val confirmationsNeeded: Int = 2,
    val cooldownMs: Long = 90_000,
) {
    private var pendingId: String? = null
    private var confirmations = 0
    private var lastSwitchMs = Long.MIN_VALUE / 2

    /** Also needs the switch to be really better at least [minChance] of the time (not just on average). */
    var minChance: Double = 0.7

    fun consider(nowMs: Long, currentRemainingS: Double, best: RouteEvaluation?, divergenceAheadM: Double?, currentSdS: Double? = null): SwitchSuggestion? {
        if (best == null || nowMs - lastSwitchMs < cooldownMs) return null
        val saving = currentRemainingS - best.predictedS
        val needed = maxOf(minSavingS, currentRemainingS * minSavingFraction)
        // A switch the driver has no time to act on is worse than none.
        if (saving < needed || (divergenceAheadM != null && divergenceAheadM < 150)) { pendingId = null; confirmations = 0; return null }
        val chance = if (currentSdS != null) app.caro.core.score.Odds.chanceFaster(best.predictedS, app.caro.core.score.Odds.sdOf(best.p10S, best.p90S), currentRemainingS, currentSdS) else null
        if (chance != null && chance < minChance) { pendingId = null; confirmations = 0; return null }
        val id = best.route.edgeKeys.hashCode().toString()
        if (id == pendingId) confirmations++ else { pendingId = id; confirmations = 1 }
        if (confirmations < confirmationsNeeded) return null
        lastSwitchMs = nowMs; pendingId = null; confirmations = 0   // one suggestion, then a quiet period
        val road = best.route.mainRoads(1).firstOrNull()
        val why = buildString {
            append("Saves about ${(saving / 60).toInt().coerceAtLeast(1)} min")
            if (road != null) append(" via $road")
            if (chance != null) append(", faster about ${app.caro.core.score.Odds.inTen(chance)} times in 10")
            val slow = best.segments.firstOrNull()?.prediction
            if (slow != null && best.confidence < 0.3) append(" (estimate, little data on this road)")
        }
        return SwitchSuggestion(best, saving, why)
    }

    fun accepted(nowMs: Long) { lastSwitchMs = nowMs; pendingId = null; confirmations = 0 }
    fun declined(nowMs: Long) { lastSwitchMs = nowMs; pendingId = null; confirmations = 0 }
}

/**
 * Decides when to re-check routes while driving: as the driver approaches each junction where the
 * route could fork (so a better option can still be taken), plus a periodic check on long roads,
 * and immediately when the driver leaves the route.
 */
class RecheckScheduler(private val route: CandidateRoute, val minIntervalMs: Long = 45_000, val periodicMs: Long = 180_000) {
    private var lastMs = 0L
    private val checkedJunctions = HashSet<Int>()

    fun shouldCheck(nowMs: Long, state: NavState): Boolean {
        if (state.offRoute) return (nowMs - lastMs > 8_000).also { if (it) lastMs = nowMs }
        if (nowMs - lastMs < minIntervalMs) return false
        val v = (state.speedKmh / 3.6).coerceAtLeast(8.0)
        val lookAhead = (v * 60).coerceIn(400.0, 2000.0)
        val upcoming = route.junctionDistancesM.firstOrNull { it - state.distanceAlongM in 200.0..lookAhead && it.toInt() !in checkedJunctions }
        val due = upcoming != null || nowMs - lastMs > periodicMs
        if (due) { lastMs = nowMs; upcoming?.let { checkedJunctions += it.toInt() } }
        return due
    }

    /** Distance ahead where [alt] leaves the current route (both start from the driver's position). */
    fun divergenceAhead(alt: CandidateRoute, alongM: Double): Double? {
        val keys = route.edgeKeys
        for (i in 1 until alt.nodes.size) {
            val k = alt.nodes[i - 1] * 31 + alt.nodes[i]
            if (alt.nodes[i - 1] != alt.nodes[i] && k !in keys) return alt.line.cumulative.getOrElse(i - 1) { 0.0 }
        }
        return null
    }
}


/**
 * Last guard before the car is drawn: the car never slides backwards while driving. When a new position is a
 * little behind the one on screen (a fresh route starting from where the car was when it was asked for, a late GPS
 * fix, a snap to the other carriageway), the car waits there until the real position passes it. A big jump
 * (over 150 m, e.g. GPS recovered after a tunnel) is accepted at once.
 */
class PuckSmoother {
    private var shown: LatLng? = null
    private var heading: Double? = null
    private var held = 0

    fun next(target: LatLng, bearing: Double?, speedMps: Double?): LatLng {
        val prev = shown
        if (bearing != null && (speedMps ?: 0.0) > 2.0) heading = bearing   // the way the car is going now (handles U-turns)
        val moving = (speedMps ?: 0.0) > 2.0
        if (prev == null || heading == null || !moving) return accept(target, bearing)
        val d = Geo.distanceM(prev, target)
        if (d > 150 || d < 0.5) return accept(target, bearing)
        // Component of the move along the car's heading: negative = backwards.
        val forward = d * kotlin.math.cos(Math.toRadians(Geo.angleDiff(heading!!, Geo.bearingDeg(prev, target))))
        // Never hold for more than ~5 updates: if the car really is there, show it.
        if (forward < -3.0 && held < 5) { held++; return prev }
        return accept(target, bearing)
    }

    private fun accept(p: LatLng, bearing: Double?): LatLng {
        shown = p; held = 0; if (bearing != null && heading == null) heading = bearing
        return p
    }

    fun reset() { shown = null; heading = null; held = 0 }
}
