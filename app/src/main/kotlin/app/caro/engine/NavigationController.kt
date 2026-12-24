package app.caro.engine

import android.content.Context
import app.caro.core.geo.Geo
import app.caro.core.geo.LatLng
import app.caro.core.nav.Alert
import app.caro.core.nav.AlertKind
import app.caro.core.nav.AlertPlanner
import app.caro.core.nav.Fix
import app.caro.core.nav.NavState
import app.caro.core.nav.RecheckScheduler
import app.caro.core.nav.RouteTracker
import app.caro.core.nav.StabilityPolicy
import app.caro.core.nav.SwitchSuggestion
import app.caro.core.route.CandidateGenerator
import app.caro.core.score.RankedRoute
import app.caro.core.score.RouteEvaluation
import app.caro.core.score.RouteMode
import app.caro.data.CandidateEntity
import app.caro.data.CaroDb
import app.caro.data.GpsFixEntity
import app.caro.data.JourneyEntity
import app.caro.data.SettingsRepo
import app.caro.location.TrackingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

enum class DriveMode { IDLE, NAVIGATING, RECORDING }

data class DriveUi(
    val mode: DriveMode = DriveMode.IDLE,
    val route: RouteEvaluation? = null,
    val destinationName: String? = null,
    val nav: NavState? = null,
    val lastFix: Fix? = null,
    val banner: Alert? = null,
    val suggestion: SwitchSuggestion? = null,
    val rechecking: Boolean = false,
    val lastCheckSummary: String? = null,   // "Checked 3 routes at 7:42: keeping this one"
    val reroutes: Int = 0,
    val recordedKm: Double = 0.0,
    val startedMs: Long = 0,
    val arrived: Boolean = false,
    val stopsLeft: Int = 0,
    val error: String? = null,
    /** Signposted limit where the car is (from the road network), null when unknown. */
    val speedLimitKmh: Int? = null,
    /** Toll still to pay on this route (sen), null when the route has no priced tolls. */
    val tollLeftSen: Int? = null,
    /** Driving to a stop on the way (petrol, food...): its icon, and where the trip goes after it. */
    val stopIcon: String? = null,
    val stopThen: String? = null,
    /** Next traffic light ahead on the route: (metres to it, usual wait in seconds, 0 while still learning it). */
    val lightAhead: Pair<Int, Int>? = null,
)

/** Journey mode prefix for motorcycle trips (e.g. "MOTO_FASTEST"), so they learn apart from car trips. */
const val MOTO_PREFIX = "MOTO_"

/**
 * The live drive: follows GPS, raises pre-alerts, re-checks 3+ routes at each upcoming junction,
 * recalculates immediately when the driver leaves the route, and records every fix for learning.
 */
class NavigationController(
    private val ctx: Context,
    private val db: CaroDb,
    private val settings: SettingsRepo,
    private val routing: RoutingRepository,
    private val speaker: Speaker,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _ui = MutableStateFlow(DriveUi())
    val ui: StateFlow<DriveUi> = _ui.asStateFlow()

    private var tracker: RouteTracker? = null
    private var planner: AlertPlanner? = null
    private var scheduler: RecheckScheduler? = null
    private val stability = StabilityPolicy()
    private var journeyId: String? = null
    @Volatile private var mockFixes = 0
    private var destination: LatLng? = null
    private val buffer = ArrayList<GpsFixEntity>()
    private var recheckJob: Job? = null
    private var bannerJob: Job? = null

    /**
     * Set by the map screen: roads from the loaded map tiles inside a box (south, west, north, east),
     * with their flyover/underpass level. Used to tell the driver "stay low" or "go up the flyover".
     */
    /** Drivers' road reports (accident, jam, police...), refreshed every 3 minutes while driving. */
    @Volatile var roadReports: RoadReportsRepo? = null
    private var reportsJob: Job? = null

    /** Last good position and heading, for the report button (reports pin where you were when you tapped). */
    fun reportPosition(): Pair<LatLng, Fix?>? {
        val f = _ui.value.lastFix
        val on = _ui.value.nav?.snapped
        return (on ?: f?.position)?.let { it to f }
    }

    /** Official toll prices; set by the app container. */
    @Volatile var tollTable: (() -> app.caro.core.score.TollTable?)? = null
    @Volatile private var tollCharges: List<app.caro.core.score.TollCharge> = emptyList()

    /** Traffic-light junctions and the waits learned at them; set by the app container. */
    @Volatile var lightData: (() -> Pair<app.caro.core.nav.TrafficLights?, app.caro.core.nav.LightWaits?>)? = null
    /** Called after a drive taught new light waits, to save them. */
    @Volatile var onLightsLearned: (() -> Unit)? = null
    @Volatile private var routeLights: List<Pair<Double, Int>> = emptyList()
    private var lightWatcher: app.caro.core.nav.LightWatcher? = null
    private var watcherLights: app.caro.core.nav.TrafficLights? = null
    @Volatile private var lightsLearned = false

    /** Measures the wait at every light the car goes through (any drive, with or without a route). */
    private fun watchLights(fix: Fix) {
        val (lights, waits) = lightData?.invoke() ?: return
        if (lights == null || waits == null) return
        if (lightWatcher == null || watcherLights !== lights) {
            watcherLights = lights
            lightWatcher = app.caro.core.nav.LightWatcher(lights) { id, t, s -> waits.add(id, t, s); lightsLearned = true }
        }
        lightWatcher?.update(fix)
    }

    private fun watchReports(e: RouteEvaluation) {
        reportsJob?.cancel()
        tollCharges = emptyList()
        routeLights = emptyList()
        val g = e.route.geometry; if (g.isEmpty()) return
        val repo = roadReports
        reportsJob = scope.launch {
            // Tolls with their prices along this route: amounts in the plaza alerts and "toll left" in the trip bar.
            val st = settings.current()
            val charges = if (st.motorcycle) emptyList() else withContext(Dispatchers.Default) {
                runCatching { tollTable?.invoke()?.let { app.caro.core.score.TollPricing.charges(e.route.line, it, st.tollClass) } }.getOrNull().orEmpty()
            }
            tollCharges = charges
            planner?.tollCharges = charges
            routeLights = withContext(Dispatchers.Default) { runCatching { lightData?.invoke()?.first?.on(e.route.line) }.getOrNull().orEmpty() }
            if (repo == null) return@launch
            val tolls = runCatching { repo.tolls(g.minOf { it.lat }, g.minOf { it.lon }, g.maxOf { it.lat }, g.maxOf { it.lon }) }.getOrDefault(emptyList())
            planner?.tolls = app.caro.core.score.ReportPenalty.tollsOn(e.route.line, tolls)
            while (true) {
                val list = runCatching { repo.reports(g.minOf { it.lat }, g.minOf { it.lon }, g.maxOf { it.lat }, g.maxOf { it.lon }) }.getOrDefault(emptyList())
                planner?.reports = list
                delay(180_000)
            }
        }
    }

    /** Drivers' flyover answers (shared + your own) and the after-trip questions. */
    @Volatile var structures: Structures? = null
    /** Suspected (unmapped) structures on the current route: along-distance -> spot, guess, road. */
    private val guesses = java.util.concurrent.ConcurrentHashMap<Double, Triple<app.caro.core.nav.Spot, app.caro.core.nav.LevelHint, String>>()

    @Volatile var levelProbe: ((Double, Double, Double, Double) -> List<app.caro.core.nav.RoadPiece>)? = null
    private var lastPos: LatLng? = null

    data class Leg(val chosen: RankedRoute, val all: List<RankedRoute>, val destination: LatLng, val name: String, val rainNote: String? = null,
                   val icon: String? = null)

    private val pendingLegs = ArrayDeque<Leg>()
    private var currentMode: RouteMode = RouteMode.FASTEST
    private var currentWeather: String? = null

    /** Called with each route that becomes active (for the silent offline map copy). */
    @Volatile var onRouteActive: ((RouteEvaluation) -> Unit)? = null
    /** Server request succeeded / failed (for the online dot: a weak signal that fails counts as offline). */
    @Volatile var onServerResult: ((Boolean) -> Unit)? = null

    /**
     * Adds a stop on the way while driving: route from here to the stop now, then from the stop on to where you
     * were going (and any later stops stay as they were). Returns an error message, or null when done.
     */
    suspend fun insertStop(stop: LatLng, name: String, icon: String? = null): String? {
        val fix = _ui.value.lastFix ?: return "Waiting for GPS"
        val dest = destination ?: return "Not navigating"
        val destName = _ui.value.destinationName ?: "your destination"
        val s = settings.current()
        val hash = driverHash(settings.ensureDriverId())
        return try {
            val toStop = routing.plan(fix.position, stop, System.currentTimeMillis(), s.mode, s.prefs, hash, s.calibration.ratio, 3,
                startBearing = fix.bearingDeg?.takeIf { (fix.speedMps ?: 0.0) > 3.0 })
            val a = toStop.ranked.firstOrNull() ?: return "No route to that stop"
            val onward = routing.plan(stop, dest, a.evaluation.etaMs + 5 * 60_000L, s.mode, s.prefs, hash, s.calibration.ratio, 3)
            val b = onward.ranked.firstOrNull() ?: return "No route from that stop"
            onServerResult?.invoke(true)
            pendingLegs.addFirst(Leg(b, onward.ranked, dest, destName))
            closeJourney()
            beginLeg(Leg(a, toStop.ranked, stop, name, icon = icon ?: "📍"), first = false, added = true)
            null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) {
            if (e is java.io.IOException) onServerResult?.invoke(false)
            "Couldn't add the stop (${if (e is java.io.IOException) "no internet" else e.javaClass.simpleName})"
        }
    }

    /** Starts guidance for one or more legs (multi-stop trips run leg by leg). */
    fun startNavigation(legs: List<Leg>, mode: RouteMode, weather: String?) {
        if (legs.isEmpty()) return
        CrashLog.note("start navigation: ${legs.size} leg(s)")
        pendingLegs.clear(); pendingLegs.addAll(legs.drop(1))
        currentMode = mode; currentWeather = weather
        beginLeg(legs.first(), first = true)
        TrackingService.start(ctx, recordOnly = false)
    }

    /** Drops the stop the car is heading to and goes straight on to the next one (or the destination). */
    suspend fun skipStop(): String? {
        val next = pendingLegs.firstOrNull() ?: return "No stop to skip"
        val fix = _ui.value.lastFix ?: return "Waiting for GPS"
        val s = settings.current()
        return try {
            val res = routing.plan(fix.position, next.destination, System.currentTimeMillis(), s.mode, s.prefs, driverHash(settings.ensureDriverId()),
                s.calibration.ratio, 3, startBearing = fix.bearingDeg?.takeIf { (fix.speedMps ?: 0.0) > 3.0 })
            val best = res.ranked.firstOrNull() ?: return "No route from here"
            pendingLegs.removeFirstOrNull()
            closeJourney()
            beginLeg(Leg(best, res.ranked, next.destination, next.name, icon = next.icon), first = false)
            null
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: Exception) { "Couldn't skip the stop (${if (e is java.io.IOException) "no internet" else e.javaClass.simpleName})" }
    }

    private fun beginLeg(leg: Leg, first: Boolean, added: Boolean = false) {
        val id = UUID.randomUUID().toString()
        journeyId = id; destination = leg.destination
        val e = leg.chosen.evaluation
        activate(e)
        scope.launch(Dispatchers.IO) {
            // Rider trips are marked so they learn apart from car trips (and aren't shared into car traffic).
            val prefix = if (settings.current().motorcycle) MOTO_PREFIX else ""
            db.journeys().upsert(JourneyEntity(id, System.currentTimeMillis(), null, e.route.geometry.first().lat, e.route.geometry.first().lon,
                leg.destination.lat, leg.destination.lon, leg.name, prefix + currentMode.name, e.route.id, e.predictedS, e.p10S, e.p90S,
                app.caro.core.geo.Geo.encodePolyline(e.route.geometry), weather = currentWeather))
            db.journeys().insertCandidates(leg.all.map { r ->
                CandidateEntity(id, r.evaluation.route.id, r.evaluation.route.source, r.rank, r.evaluation.predictedS, r.evaluation.p10S, r.evaluation.p90S,
                    r.evaluation.route.distanceM, r.efficiencyScore, r.evaluation.confidence, r.evaluation.route.segments.joinToString(",") { it.id }, r === leg.chosen)
            })
        }
        val prev = _ui.value
        _ui.value = DriveUi(DriveMode.NAVIGATING, e, leg.name, startedMs = if (first) System.currentTimeMillis() else prev.startedMs,
            recordedKm = if (first) 0.0 else prev.recordedKm, stopsLeft = pendingLegs.size,
            stopIcon = if (pendingLegs.isNotEmpty()) (leg.icon ?: "📍") else null, stopThen = pendingLegs.lastOrNull()?.name)
        val via = e.route.mainRoads(1).firstOrNull()?.let { "Via $it. " } ?: ""
        val mins = "About ${(e.predictedS / 60).toInt().coerceAtLeast(1)} minutes."
        speak(Alert("start$id", AlertKind.MANEUVER_FAR, when {
            added -> "Going to ${leg.name} first. $mins Then on to ${pendingLegs.lastOrNull()?.name ?: "your destination"}."
            first -> "Starting route. $via$mins"
            else -> "Next stop: ${leg.name}. $via$mins"
        } + (leg.rainNote?.let { " $it. Ride carefully." } ?: "")))
    }

    /** Closes the current leg's journey record (for learning) without stopping GPS. */
    private fun closeJourney() {
        val id = journeyId ?: return
        flush()
        val reroutes = _ui.value.reroutes
        // A fake-location (mock) drive is kept in the list but never learned from or shared.
        val mock = mockFixes >= 3
        mockFixes = 0
        journeyId = null
        if (lightsLearned) { lightsLearned = false; runCatching { onLightsLearned?.invoke() } }
        scope.launch(Dispatchers.IO) {
            delay(300)
            db.journeys().get(id)?.let {
                db.journeys().upsert(it.copy(endedMs = System.currentTimeMillis(), reroutes = reroutes,
                    status = if (mock) "PROCESSED" else "ENDED", note = if (mock) "Fake-location test drive: not learned" else it.note))
            }
            LearnWorker.enqueue(ctx)
        }
    }

    /** Record-only: CARO just learns while the driver uses any other navigation app (e.g. Waze). */
    fun startRecording(origin: LatLng?, weather: String?) {
        val id = UUID.randomUUID().toString()
        journeyId = id; destination = null; tracker = null; planner = null; scheduler = null
        scope.launch(Dispatchers.IO) {
            val prefix = if (settings.current().motorcycle) MOTO_PREFIX else ""
            db.journeys().upsert(JourneyEntity(id, System.currentTimeMillis(), null, origin?.lat ?: 0.0, origin?.lon ?: 0.0,
                null, null, null, prefix + "RECORD_ONLY", null, null, null, null, null, weather = weather))
        }
        _ui.value = DriveUi(DriveMode.RECORDING, startedMs = System.currentTimeMillis())
        TrackingService.start(ctx, recordOnly = true)
    }

    private val lowRam: Boolean = run {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        am.isLowRamDevice || mi.totalMem < 4L * 1024 * 1024 * 1024
    }

    private val barometer by lazy { app.caro.location.Barometer(ctx) }
    private var heights: app.caro.core.nav.HeightProfile? = null
    private val wrongLevelSaid = HashSet<Int>()

    /**
     * Real 3D from the phone: height along the route (barometer, or GPS height when there is none).
     *  - After passing a guessed flyover, a clear climb (or dip) is recorded automatically in the shared database
     *    (barometer 0.8 vote, GPS 0.3), so the database grows without anyone answering questions.
     *  - Where CARO said "stay low" but the barometer shows the car climbing, the driver went up the flyover by
     *    mistake: re-route at once instead of waiting until the roads are far apart.
     */
    private fun trackHeight(fix: Fix, state: app.caro.core.nav.NavState) {
        val h = heights ?: return
        if (state.offRoute) return
        val alt = barometer.heightM() ?: if (!h.fromBarometer) fix.altitudeM else null
        alt?.let { h.add(state.distanceAlongM, it) }
        val p = planner ?: return
        for ((at, call) in p.firmLevelCalls()) {
            val since = state.distanceAlongM - at
            if (since !in 60.0..320.0 || at in wrongLevelSaid) continue
            if ((call.hint == app.caro.core.nav.LevelHint.STAY_LOW) && h.climbedAfter(at.toDouble())) {
                wrongLevelSaid += at
                CrashLog.note("barometer: climbing after stay-low call at $at")
                speak(Alert("wronglvl$at", AlertKind.REROUTE, "Looks like you went up the flyover. Finding the way from here."))
                recheck(fix, forced = true)
            }
        }
        for (at in guesses.keys.filter { state.distanceAlongM > it + 500 }) {
            val (spot, _, road) = guesses[at] ?: continue
            val level = h.levelAfter(at) ?: continue          // flat or unsure: leave it to the after-trip question
            if (level == 0) continue
            guesses.remove(at)
            val source = if (h.fromBarometer) "barometer" else "gps-height"
            CrashLog.note("height check at $at: level $level ($source)")
            scope.launch(Dispatchers.IO) {
                val s = settings.current()
                if (s.shareAnonymous && s.consentGiven) runCatching { structures?.measured(driverHash(settings.ensureDriverId()), spot, level, road.ifBlank { null }, source) }
            }
        }
    }

    private fun activate(e: RouteEvaluation) {
        CrashLog.note("route active: ${(e.route.distanceM / 1000).toInt()} km, ${e.route.maneuvers.size} turns, ${e.route.splits.size} splits")
        tracker = RouteTracker(e.route, e); planner = AlertPlanner(e.route, e); scheduler = RecheckScheduler(e.route)
        guesses.clear(); wrongLevelSaid.clear()
        runCatching { onRouteActive?.invoke(e) }
        runCatching { barometer.start() }
        heights = app.caro.core.nav.HeightProfile(runCatching { barometer.available }.getOrDefault(false))
        watchReports(e)
        structures?.let { st ->
            val g = e.route.geometry
            if (g.isNotEmpty()) scope.launch(Dispatchers.IO) { st.refresh(g.minOf { it.lat } - 0.01, g.minOf { it.lon } - 0.01, g.maxOf { it.lat } + 0.01, g.maxOf { it.lon } + 0.01) }
        }
    }

    fun onFix(fix: Fix) {
        // A bad fix or a bug in one update must never end the drive.
        try { handleFix(fix) } catch (e: Throwable) {
            CrashLog.caught("onFix", e)
            if (e is OutOfMemoryError) System.gc()
            _ui.update { it.copy(lastCheckSummary = "Skipped a GPS update (${e.javaClass.simpleName})") }
        }
    }

    /** Look ahead in the map tiles at the next junctions/splits for flyovers and underpasses (cheap: a few per route). */
    private var missedJob: kotlinx.coroutines.Job? = null

    /** For the next decision 250 m - 3 km ahead: how far would the wrong road take us? One request at a time. */
    private fun checkMissedTurns(alongM: Double) {
        val p = planner ?: return; val dest = destination ?: return
        if (missedJob?.isActive == true) return
        val m = p.missedChecksDue(alongM).firstOrNull() ?: return
        missedJob = scope.launch(Dispatchers.IO) {
            val d = routing.distanceFrom(p.wrongStart(m), m.wrongBearing?.toDouble(), dest) ?: return@launch
            p.setMissedCost(m, d)
            CrashLog.note("missed-turn cost at +${(m.distanceAlongM - alongM).toInt()} m: ${(p.missedCostM[m.distanceAlongM.toInt()] ?: 0.0).toInt()} m")
        }
    }

    private var levelJob: kotlinx.coroutines.Job? = null

    /**
     * Flyover checks for the junctions ahead. Reading the map tiles has to happen on the main thread, but the
     * shape/probability work runs in the background, one at a time, so it can never freeze the map or the car.
     */
    private fun probeLevels(alongM: Double, nowMs: Long) {
        val p = planner ?: return
        if (levelJob?.isActive == true) return
        val probe = levelProbe
        val records = structures?.records().orEmpty()
        val due = p.levelChecksDue(alongM, nowMs).take(1)
        if (due.isEmpty()) return
        val work = due.map { at ->
            val box = p.levelArea(at)
            at to (if (probe == null) emptyList() else runCatching { probe(box.south, box.west, box.north, box.east) }.getOrDefault(emptyList()))
        }
        levelJob = scope.launch(Dispatchers.Default) { for ((at, pieces) in work) {
            val call = runCatching { p.checkLevel(at, pieces, nowMs, records) }.getOrNull()
            if (call?.source == app.caro.core.nav.LevelSource.GUESS) {
                val spot = p.spotAt(at); val road = _ui.value.nav?.currentRoad.orEmpty()
                guesses[at] = Triple(spot, call.hint, road)
                CrashLog.note("flyover guess ${call.hint} at +${(at - alongM).toInt()} m")
                // Every guess goes to the shared database so the nightly map check can confirm or clear it for everyone.
                scope.launch(Dispatchers.IO) {
                    val s = settings.current()
                    if (s.shareAnonymous && s.consentGiven) runCatching { structures?.reportFlag(driverHash(settings.ensureDriverId()), spot, call.hint.name, road.ifBlank { null }) }
                }
            }
        } }
    }

    /** Once the car is well past a guessed flyover and still on the route, queue the optional after-trip question. */
    private fun queueQuestions(state: app.caro.core.nav.NavState) {
        val st = structures ?: return
        if (guesses.isEmpty() || state.offRoute) return
        // Ask only after the height check had its chance (500 m on): a measured climb needs no question.
        val passed = guesses.keys.filter { state.distanceAlongM > it + 650 }
        if (passed.isEmpty()) return
        scope.launch {
            if (!settings.current().askStructures) return@launch
            passed.forEach { at -> guesses.remove(at)?.let { (spot, hint, road) -> st.ask(spot, hint, road.ifBlank { state.currentRoad }) } }
        }
    }

    @Volatile private var limits: Pair<List<app.caro.core.geo.LatLng>, app.caro.core.route.SpeedLimitProfile>? = null
    private var speedingSinceMs = 0L
    private var warnedLimit = 0
    private var warnedAlongM = -1e9

    /** Speed limits for a route (worked out once its road network is on the phone). Ignored if that route is no longer active. */
    fun setSpeedLimits(route: List<app.caro.core.geo.LatLng>, profile: app.caro.core.route.SpeedLimitProfile) {
        scope.launch { limits = route to profile }
    }

    private fun speedLimitAt(state: app.caro.core.nav.NavState, fix: Fix): Int? {
        val (geo, prof) = limits ?: return null
        if (geo !== tracker?.route?.geometry) return null
        val limit = prof.at(state.distanceAlongM) ?: return null
        // Over the limit by 10+ km/h for 5 s: one spoken reminder per new limit (or every 2 km while still over).
        val kmh = (fix.speedMps ?: 0.0) * 3.6
        if (kmh > limit + 10) {
            if (speedingSinceMs == 0L) speedingSinceMs = fix.timeMs
            if (fix.timeMs - speedingSinceMs > 5_000 && (limit != warnedLimit || state.distanceAlongM - warnedAlongM > 2_000)) {
                warnedLimit = limit; warnedAlongM = state.distanceAlongM
                speak(Alert("limit${fix.timeMs}", AlertKind.TRAFFIC, "Speed limit $limit."))
            }
        } else speedingSinceMs = 0L
        return limit
    }

    private fun handleFix(fix: Fix) {
        val id = journeyId ?: return
        if (fix.mock) mockFixes++
        runCatching { watchLights(fix) }.onFailure { CrashLog.caught("lights", it) }
        buffer += GpsFixEntity(journeyId = id, timeMs = fix.timeMs, lat = fix.position.lat, lon = fix.position.lon,
            accuracyM = fix.accuracyM.toFloat(), speedMps = fix.speedMps?.toFloat(), bearingDeg = fix.bearingDeg?.toFloat())
        if (buffer.size >= 15) flush()
        val km = lastPos?.let { Geo.distanceM(it, fix.position) / 1000 } ?: 0.0
        if (fix.accuracyM < 40) lastPos = fix.position

        val t = tracker
        if (t == null) {
            // Recording only: still don't let an impossible GPS jump move the car on screen.
            val prev = _ui.value.lastFix
            val dt = prev?.let { ((fix.timeMs - it.timeMs) / 1000.0).coerceIn(0.2, 30.0) } ?: 1.0
            val ok = prev == null || (fix.timeMs - prev.timeMs > 4_000 && fix.accuracyM <= 100) || (fix.accuracyM <= 60 && Geo.distanceM(prev.position, fix.position) <=
                (maxOf(prev.speedMps ?: 0.0, fix.speedMps ?: 0.0) + 4.0) * dt * 1.5 + minOf(fix.accuracyM, 30.0) + 10.0)
            if (ok) _ui.update { it.copy(lastFix = fix, recordedKm = it.recordedKm + km) }
            return
        }
        val state = t.update(fix)
        val limit = runCatching { speedLimitAt(state, fix) }.getOrNull()
        val charges = tollCharges
        val tollLeft = if (charges.isEmpty()) null else charges.filter { it.alongM > state.distanceAlongM - 30 }.sumOf { it.sen }
        val light = runCatching {
            val (lights, waits) = lightData?.invoke() ?: (null to null)
            if (lights == null || waits == null || routeLights.isEmpty()) null
            else routeLights.firstOrNull { it.first > state.distanceAlongM + 5 }?.takeIf { it.first - state.distanceAlongM <= 300 }?.let { (at, i) ->
                (at - state.distanceAlongM).toInt() to (waits.expected(lights.id(i), fix.timeMs)?.toInt() ?: 0)
            }
        }.getOrNull()
        _ui.update { it.copy(nav = state, lastFix = fix, recordedKm = it.recordedKm + km, speedLimitKmh = limit, tollLeftSen = tollLeft, lightAhead = light) }

        runCatching { probeLevels(state.distanceAlongM, fix.timeMs) }
        runCatching { checkMissedTurns(state.distanceAlongM) }
        runCatching { trackHeight(fix, state) }
        runCatching { queueQuestions(state) }
        scope.launch {
            val s = settings.current()
            planner?.alerts(state)?.filter {
                when (it.kind) { AlertKind.BEND -> s.alertBends; AlertKind.TRAFFIC -> s.alertTraffic; AlertKind.LANE -> s.alertLanes; else -> true }
            }?.forEach { a -> speak(a, s.voice) }
        }
        if (state.arrived) {
            val next = pendingLegs.removeFirstOrNull()
            if (next != null) {
                speak(Alert("stop${fix.timeMs}", AlertKind.MANEUVER_NOW, "You have reached ${_ui.value.destinationName ?: "your stop"}."), true)
                closeJourney(); tracker = null
                scope.launch { delay(3000); beginLeg(next, first = false) }
            } else {
                speak(Alert("arrived", AlertKind.MANEUVER_NOW, "You have arrived."), true); _ui.update { it.copy(arrived = true) }
                tracker = null
                scope.launch { delay(4000); finish() }
            }
            return
        }
        if (state.offRoute) recheck(fix, forced = true)
        else if (scheduler?.shouldCheck(fix.timeMs, state) == true) recheck(fix, forced = false)
    }

    /**
     * Re-plans from the driver's current position with 3+ candidates (as many as the phone allows).
     * Off route: switch straight to the best. On route: suggest only if it clearly beats the current
     * route (hysteresis in StabilityPolicy).
     */
    private fun recheck(fix: Fix, forced: Boolean) {
        val dest = destination ?: return
        if (recheckJob?.isActive == true) return
        _ui.update { it.copy(rechecking = true) }
        CrashLog.note(if (forced) "off route: re-routing" else "periodic route check")
        if (forced) speak(Alert("reroute${fix.timeMs / 10000}", AlertKind.REROUTE, "Off route. Finding the best way from here."))
        recheckJob = scope.launch {
            try {
                val s = settings.current()
                // While driving, keep the check light (the 3D map is already using memory): 3 candidates on low-RAM phones.
                val wanted = if (lowRam) 3 else routing.candidatesPerCheck
                val plan = routing.plan(fix.position, dest, System.currentTimeMillis(), s.mode, s.prefs, driverHash(settings.ensureDriverId()), s.calibration.ratio, wanted,
                    startBearing = fix.bearingDeg?.takeIf { (fix.speedMps ?: 0.0) > 3.0 })
                if (!plan.offline) onServerResult?.invoke(true)
                val best = plan.ranked.firstOrNull() ?: return@launch
                val how = if (plan.offline) " (offline, on the phone)" else ""
                val now = java.time.LocalTime.now().withNano(0).withSecond(0)
                CrashLog.note("route check got ${plan.ranked.size} candidates")
                if (forced) {
                    activate(best.evaluation)
                    _ui.update { it.copy(route = best.evaluation, reroutes = it.reroutes + 1, suggestion = null,
                        lastCheckSummary = "Re-routed at $now: compared ${plan.ranked.size} routes$how") }
                    speak(Alert("rerouted${fix.timeMs}", AlertKind.REROUTE, "New route${best.evaluation.route.mainRoads(1).firstOrNull()?.let { " via $it" } ?: ""}. " +
                        "${(best.evaluation.predictedS / 60).toInt().coerceAtLeast(1)} minutes to go."))
                } else {
                    val current = _ui.value.nav?.remainingS ?: return@launch
                    val currentRoute = tracker?.route ?: return@launch
                    // Ignore candidates that are basically the route we're already on.
                    val alt = plan.ranked.firstOrNull { CandidateGenerator.overlap(it.evaluation.route, currentRoute) < 0.85 }
                    val div = alt?.let { scheduler?.divergenceAhead(it.evaluation.route, 0.0) }
                    val curSd = _ui.value.route?.let { r -> app.caro.core.score.Odds.sdOf(r.p10S, r.p90S) * (current / maxOf(1.0, r.predictedS)).coerceIn(0.0, 1.0) }
                    val sug = alt?.let { stability.consider(System.currentTimeMillis(), current, it.evaluation, div, curSd) }
                    _ui.update { it.copy(suggestion = sug ?: it.suggestion,
                        lastCheckSummary = "Checked ${plan.ranked.size} routes at $now$how: " + if (sug != null) "a faster one is available" else "current route is still best") }
                    if (sug != null) speak(Alert("sug${fix.timeMs}", AlertKind.REROUTE, "Faster route found. ${sug.reason}."))
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Throwable) {
                // Never let a failed re-check end the drive (no signal, server down, low memory): keep guiding on the current route.
                CrashLog.caught("recheck", e)
                if (e is OutOfMemoryError) System.gc()
                val offline = e is java.io.IOException
                if (offline) onServerResult?.invoke(false)
                _ui.update { it.copy(lastCheckSummary = if (offline) "No internet and no saved road network here: keep following the map" else "Route check failed (${e.javaClass.simpleName}); keeping current route") }
            } finally {
                _ui.update { it.copy(rechecking = false) }
            }
        }
    }

    fun acceptSuggestion() {
        val sug = _ui.value.suggestion ?: return
        stability.accepted(System.currentTimeMillis())
        activate(sug.alternative)
        _ui.update { it.copy(route = sug.alternative, suggestion = null, reroutes = it.reroutes + 1) }
        speak(Alert("acc${System.currentTimeMillis()}", AlertKind.REROUTE, "Switched to the faster route."))
    }

    fun declineSuggestion() {
        stability.declined(System.currentTimeMillis())
        _ui.update { it.copy(suggestion = null) }
    }

    private fun speak(a: Alert, voice: Boolean = true) {
        if (voice && a.speak) speaker.say(a.text, a.urgent)
        _ui.update { it.copy(banner = a) }
        bannerJob?.cancel()
        bannerJob = scope.launch { delay(if (a.urgent) 7000 else 5000); _ui.update { u -> if (u.banner?.id == a.id) u.copy(banner = null) else u } }
    }

    private fun flush() {
        if (buffer.isEmpty()) return
        val batch = ArrayList(buffer); buffer.clear()
        scope.launch(Dispatchers.IO) { db.journeys().insertFixes(batch) }
    }

    fun stopFromNotification() { finish() }

    fun finish() {
        CrashLog.note("drive finished")
        reportsJob?.cancel(); reportsJob = null
        closeJourney()
        pendingLegs.clear()
        tracker = null; planner = null; scheduler = null; destination = null; lastPos = null; heights = null
        runCatching { barometer.stop() }
        speaker.stop()
        TrackingService.stop(ctx)
        _ui.value = DriveUi()
    }
}
