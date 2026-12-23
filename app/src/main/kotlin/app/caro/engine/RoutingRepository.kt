package app.caro.engine

import app.caro.core.geo.LatLng
import app.caro.core.learn.Cell
import app.caro.core.learn.ShortcutDetector
import app.caro.core.learn.WeatherSample
import app.caro.core.model.CandidateRoute
import app.caro.core.predict.BucketStat
import app.caro.core.predict.Condition
import app.caro.core.predict.LiveState
import app.caro.core.predict.SegmentHistory
import app.caro.core.predict.SegmentPredictor
import app.caro.core.route.CandidateGenerator
import app.caro.core.route.CandidateRequest
import app.caro.core.score.PersonalPrefs
import app.caro.core.score.RankedRoute
import app.caro.core.score.RouteEvaluator
import app.caro.core.score.RouteMode
import app.caro.core.score.RouteRanker
import app.caro.core.score.ScoreWeights
import app.caro.core.time.HolidayCalendar
import app.caro.core.time.TimeContext
import app.caro.data.CaroDb
import app.caro.data.SegmentMetaEntity
import app.caro.data.SegmentStatEntity
import app.caro.data.SettingsRepo
import app.caro.net.OsrmClient
import app.caro.net.SupabaseClient
import app.caro.net.WeatherClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class PlanResult(
    val ranked: List<RankedRoute>,
    val weather: WeatherSample?,
    val requests: Int,
    val rejected: Map<String, Int>,
    val liveSegments: Int,
    val sharedSegments: Int,
    val computedMs: Long,
    /** Found on the phone (no internet): no live traffic, roads from the downloaded strip only. */
    val offline: Boolean = false,
    /** Motorcycle mode only: where rain is falling along the best route, e.g. "Rain near your destination". */
    val rainNote: String? = null,
    /** Motorcycle mode only: the phone couldn't find a motorcycle route, so these are car routes. */
    val carRoutes: Boolean = false,
)

fun SegmentStatEntity.toBucket() = BucketStat(segmentId, dayKey, bucket, runCatching { Condition.valueOf(condition) }.getOrDefault(Condition.NORMAL),
    weight, meanLog, m2Log, journeys, drivers, outliers, updatedMs)

fun BucketStat.toEntity(origin: String) = SegmentStatEntity(segmentId, dayKey, bucket, condition.name, origin, weight, meanLog, m2Log, journeys, drivers, outliers, updatedMs)

class RoutingRepository(
    private val db: CaroDb,
    private val settings: SettingsRepo,
    private val osrm: OsrmClient,
    private val weather: WeatherClient,
    private val supabase: SupabaseClient,
    val candidatesPerCheck: Int,
) {
    /** Drivers' road reports; set by the app container. */
    @Volatile var roadReports: RoadReportsRepo? = null

    private val sharedFetchedAt = HashMap<String, Long>()

    /** Official toll prices; set by the app container. */
    @Volatile var tollTable: (() -> app.caro.core.score.TollTable?)? = null
    /** Traffic lights and the waits learned at them (phone only). */
    @Volatile var lightData: (() -> Pair<app.caro.core.nav.TrafficLights?, app.caro.core.nav.LightWaits?>)? = null

    /** On-phone router for when the server can't be reached; set by the app container. */
    @Volatile var offlineRouter: (() -> app.caro.core.route.OfflineRouter?)? = null
    /** Whether the phone looks online (validated network, servers answering). */
    @Volatile var isOnline: () -> Boolean = { true }
    @Volatile private var lastServerTryMs = 0L
    @Volatile private var usedOffline = false
    @Volatile private var usedCarFallback = false
    /** Downloads and loads the road network around a trip between these points; set by the app container. */
    @Volatile var prepareCorridor: (suspend (List<LatLng>) -> Unit)? = null

    /**
     * Motorcycle routes are found on the phone (the public route server only knows cars), over the road network
     * downloaded around the trip. When that can't give a route, the server's car route is used instead.
     */
    private suspend fun fetchMotorcycle(points: List<LatLng>, alternatives: Int, exclude: Set<String>, bearing: Double?): List<CandidateRoute> {
        suspend fun onPhone(): List<CandidateRoute> {
            val local = offlineRouter?.invoke() ?: return emptyList()
            return withContext(Dispatchers.Default) {
                runCatching { local.route(points, alternatives, exclude, bearing, app.caro.core.route.Vehicle.MOTORCYCLE) }.getOrDefault(emptyList())
            }
        }
        var r = onPhone()
        if (r.isEmpty()) { runCatching { prepareCorridor?.invoke(points) }; r = onPhone() }
        if (r.isNotEmpty()) { if (!isOnline()) usedOffline = true; return r }
        usedCarFallback = true
        return osrm.route(points, alternatives, exclude, bearing)
    }

    /**
     * Routes from the server, or from the phone when there is no internet. While offline it still tries the server
     * once a minute, so a returning signal is noticed even if the phone thought it was offline.
     */
    private suspend fun fetchRoutes(points: List<LatLng>, alternatives: Int, exclude: Set<String>, bearing: Double?,
                                    vehicle: app.caro.core.route.Vehicle = app.caro.core.route.Vehicle.CAR): List<CandidateRoute> {
        if (vehicle == app.caro.core.route.Vehicle.MOTORCYCLE) return fetchMotorcycle(points, alternatives, exclude, bearing)
        val local = offlineRouter?.invoke()
        val now = System.currentTimeMillis()
        suspend fun onPhone(cause: Exception?): List<CandidateRoute> {
            val r = withContext(Dispatchers.Default) { local!!.route(points, alternatives, exclude, bearing) }
            if (r.isEmpty() && cause != null) throw cause
            if (r.isNotEmpty()) usedOffline = true
            return r
        }
        if (local != null && !isOnline() && now - lastServerTryMs < 60_000) return onPhone(null)
        lastServerTryMs = now
        return try {
            osrm.route(points, alternatives, exclude, bearing)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e
        } catch (e: app.caro.core.osrm.OsrmException) { throw e      // the server answered: no such route
        } catch (e: Exception) {
            if (e is app.caro.net.HttpException && e.code == 400) throw e   // a real "no route" answer
            if (local == null) throw e
            app.caro.engine.CrashLog.note("server unreachable (${e.javaClass.simpleName}): routing on the phone")
            onPhone(e)
        }
    }

    suspend fun timeContext(): TimeContext {
        val s = settings.current()
        return TimeContext(weekend = s.weekend, holidays = HolidayCalendar(s.holidays))
    }

    /** Local + shared statistics and live state for these segments, in one batch. */
    suspend fun knowledge(ids: Collection<String>, driverHash: String?, online: Boolean = true, motorcycle: Boolean = false): Pair<Map<String, Pair<SegmentHistory?, LiveState?>>, Pair<Int, Int>> = withContext(Dispatchers.IO) {
        val list = ids.toList()
        // Refresh shared consensus at most every 6 hours per segment (cheap, cached in Room).
        if (online && supabase.configured && settings.current().shareAnonymous) {
            val now = System.currentTimeMillis()
            val stale = list.filter { now - (sharedFetchedAt[it] ?: 0L) > 6 * 3_600_000L }
            if (stale.isNotEmpty()) runCatching { withTimeoutOrNull(5_000) { supabase.weights(stale) } }.getOrNull()?.let { rows ->
                db.learning().upsertStats(rows); stale.forEach { sharedFetchedAt[it] = now }
            }
        }
        // Riders' own learned times ("moto") and drivers' ("local") are kept apart: bikes filter through jams.
        val skip = if (motorcycle) "local" else "moto"
        val stats = list.chunked(500).flatMap { db.learning().stats(it) }.filter { it.origin != skip }.groupBy { it.segmentId }
        val live: Map<String, LiveState> = if (online && supabase.configured && driverHash != null)
            runCatching { withTimeoutOrNull(4_000) { supabase.live(list, driverHash) } }.getOrNull().orEmpty() else emptyMap()
        val shared = stats.values.count { rows -> rows.any { it.origin == "shared" } }
        list.associateWith { id -> (stats[id]?.let { SegmentHistory(id, it.map { r -> r.toBucket() }) }) to live[id] } to (live.size to shared)
    }

    /** Driving distance from [from] (heading [bearing]) to [to], or null. Used for the cost of missing a turn. */
    suspend fun distanceFrom(from: LatLng, bearing: Double?, to: LatLng): Double? =
        runCatching { fetchRoutes(listOf(from, to), 0, emptySet(), bearing, settings.current().routeVehicle).minOfOrNull { it.distanceM } }.getOrNull()

    suspend fun plan(
        origin: LatLng,
        destination: LatLng,
        departureMs: Long,
        mode: RouteMode,
        prefs: PersonalPrefs,
        driverHash: String?,
        paceRatio: Double,
        wanted: Int = candidatesPerCheck,
        startBearing: Double? = null,
    ): PlanResult {
        val t0 = System.currentTimeMillis()
        val exclude = buildSet { if (prefs.avoidTolls && mode == RouteMode.PERSONAL) add("toll"); if (prefs.avoidMotorways && mode == RouteMode.PERSONAL) add("motorway") }
        val shortcuts = ShortcutDetector.matching(db.learning().shortcuts().map { s ->
            app.caro.core.learn.Shortcut(Cell(s.originX, s.originY), Cell(s.destX, s.destY),
                s.vias.split(';').mapNotNull { p -> p.split(',').takeIf { it.size == 2 }?.let { LatLng(it[0].toDouble(), it[1].toDouble()) } },
                s.actualS, s.plannedS, s.trips, s.lastUsedMs)
        }, origin, destination).map { it.vias }
        usedOffline = false; usedCarFallback = false
        val vehicle = settings.current().routeVehicle
        val moto = vehicle == app.caro.core.route.Vehicle.MOTORCYCLE
        if (moto) {
            // Make sure the road network around this trip is on the phone (quick when it already is).
            val local = offlineRouter?.invoke()
            if (local == null || !local.covers(origin) || !local.covers(destination)) runCatching { prepareCorridor?.invoke(listOf(origin, destination)) }
        }
        val gen = CandidateGenerator({ pts, alts, ex -> fetchRoutes(pts, alts, ex, startBearing, vehicle) })
        val res = gen.generate(CandidateRequest(origin, destination, wanted, exclude, shortcuts = shortcuts, tollFreeOption = !moto,
            timeBudgetMs = if (isOnline()) 9_000 else 4_000))
        val offline = usedOffline
        val wx = if (offline) null else weather.current(origin)
        val time = timeContext()
        val predictor = SegmentPredictor(time, driving = settings.current().driving)
        val ids = res.routes.flatMap { r -> r.segments.map { it.id } }.toSet()
        val (know, counts) = knowledge(ids, driverHash, online = !offline, motorcycle = moto)
        rememberSegments(res.routes)
        // Drivers' reports (accidents, jams, floods...) and usual jam spots along all candidates: extra minutes where they are.
        val all = res.routes.flatMap { it.geometry }
        val tolls = if (all.isEmpty() || roadReports == null || offline) emptyList() else runCatching {
            roadReports!!.tolls(all.minOf { it.lat }, all.minOf { it.lon }, all.maxOf { it.lat }, all.maxOf { it.lon }) }.getOrDefault(emptyList())
        val (live, spots) = if (all.isEmpty() || roadReports == null || offline) emptyList<app.caro.core.score.RoadReport>() to emptyList() else {
            val s = all.minOf { it.lat }; val w = all.minOf { it.lon }; val n = all.maxOf { it.lat }; val e = all.maxOf { it.lon }
            runCatching { roadReports!!.reports(s, w, n, e) }.getOrDefault(emptyList()) to
                (if (departureMs - System.currentTimeMillis() < 30 * 60_000L) runCatching { roadReports!!.hotspots(s, w, n, e) }.getOrDefault(emptyList()) else emptyList())
        }
        val priceTable = tollTable?.invoke()
        val (lightsMap, lightWaits) = runCatching { lightData?.invoke() }.getOrNull() ?: (null to null)
        val tollClass = settings.current().tollClass
        val ranked = withContext(Dispatchers.Default) {
            val ev = RouteEvaluator(predictor)
            val w = ScoreWeights.of(mode, prefs)
            RouteRanker.rank(res.routes.map {
                app.caro.core.score.ReportPenalty.apply(ev.evaluate(it, departureMs, System.currentTimeMillis(), wx?.condition ?: Condition.NORMAL, know, w, paceRatio), live, spots)
                    .let { e -> runCatching { app.caro.core.nav.LightPenalty.apply(e, lightsMap, lightWaits, departureMs) }.getOrDefault(e) }
                    .let { e -> if (tolls.isEmpty()) e else e.copy(tollPlazas = app.caro.core.score.ReportPenalty.tollsOn(e.route.line, tolls).size) }
                    .let { e ->
                        when {
                            // Motorcycles ride toll-free on Malaysian highways and both Penang bridges (since 2019).
                            moto -> if (e.tollPlazas > 0 || e.route.segments.any { "toll" in it.classes }) e.copy(toll = app.caro.core.score.TollPrice(0, e.tollPlazas, emptyList(), free = true)) else e
                            else -> priceTable?.let { t -> e.copy(toll = runCatching { app.caro.core.score.TollPricing.price(e.route.line, t, tollClass) }.getOrNull()) } ?: e
                        }
                    }
            }, mode)
        }
        val rain = if (moto && !offline) runCatching { rainAlong(ranked.firstOrNull()?.evaluation?.route, wx) }.getOrNull() else null
        return PlanResult(ranked, wx, res.requests, res.rejected, counts.first, counts.second, System.currentTimeMillis() - t0, offline,
            rainNote = rain, carRoutes = moto && usedCarFallback)
    }

    /** For riders: is it raining now along the route (start, middle, end)? A short note to show and say, or null. */
    private suspend fun rainAlong(route: CandidateRoute?, atStart: WeatherSample?): String? {
        route ?: return null
        val line = route.line
        val total = line.lengthM
        val mid = if (total > 15_000) weather.current(line.pointAt(total / 2)) else null
        val end = if (total > 5_000) weather.current(line.pointAt(total)) else null
        fun wet(w: WeatherSample?) = w != null && w.precipitationMm >= 0.5
        val heavy = listOfNotNull(atStart, mid, end).any { it.precipitationMm >= 7.5 }
        val where = when {
            wet(atStart) && wet(end) -> "along the way"
            wet(atStart) -> "where you start"
            wet(mid) && wet(end) -> "on the second half"
            wet(mid) -> "around the middle of the trip"
            wet(end) -> "near your destination"
            else -> return null
        }
        return (if (heavy) "Heavy rain " else "Rain ") + where
    }

    /** Orders stops (unless the driver fixed the order), then plans each leg at its own departure time. */
    suspend fun planTrip(
        origin: LatLng,
        stops: List<LatLng>,
        keepOrder: Boolean,
        lastIsFinal: Boolean,
        departureMs: Long,
        mode: RouteMode,
        prefs: PersonalPrefs,
        driverHash: String?,
        paceRatio: Double,
        dwellS: Double = 300.0,
    ): Pair<List<Int>, List<PlanResult>> {
        val order = if (keepOrder || stops.size < 2) stops.indices.toList() else {
            val m = runCatching { osrm.table(listOf(origin) + stops) }.getOrElse { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                // No internet: straight-line distances are good enough to order the stops.
                val pts = listOf(origin) + stops
                Array(pts.size) { i -> DoubleArray(pts.size) { j -> app.caro.core.geo.Geo.distanceM(pts[i], pts[j]) / 12.0 } }
            }
            app.caro.core.route.StopOrder.optimise(m, lastIsFinal).map { it - 1 }
        }
        val legs = ArrayList<PlanResult>()
        var from = origin; var t = departureMs
        for (i in order) {
            // Fewer candidates per leg on long trips keeps total requests (and phone load) bounded.
            val wanted = if (order.size > 3) 3 else candidatesPerCheck
            val leg = plan(from, stops[i], t, mode, prefs, driverHash, paceRatio, wanted)
            legs += leg
            val best = leg.ranked.firstOrNull() ?: break
            t = best.evaluation.etaMs + (dwellS * 1000).toLong()
            from = stops[i]
        }
        return order to legs
    }

    private suspend fun rememberSegments(routes: List<CandidateRoute>) {
        val metas = routes.flatMap { r ->
            r.segments.map { s ->
                val mid = r.line.pointAt(s.startDistanceM + s.lengthM / 2)
                SegmentMetaEntity(s.id, s.roadName, s.lengthM, s.baseDurationS, s.classes.joinToString("|"), mid.lat, mid.lon)
            }
        }.distinctBy { it.segmentId }
        runCatching { db.learning().upsertMeta(metas) }
    }
}
