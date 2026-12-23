package app.caro

import kotlinx.coroutines.flow.first
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import app.caro.core.route.DeviceTier
import app.caro.data.CaroDb
import app.caro.data.ServerConfig
import app.caro.data.SettingsRepo
import app.caro.engine.LearningRepository
import app.caro.engine.NavigationController
import app.caro.engine.RoutingRepository
import app.caro.engine.Speaker
import app.caro.net.OsrmClient
import app.caro.net.PhotonClient
import app.caro.net.SupabaseClient
import app.caro.net.WeatherClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import org.maplibre.android.MapLibre

/** Manual dependency container (kept simple and light for low-RAM phones). */
class AppContainer(ctx: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val db = CaroDb.open(ctx)
    val settings = SettingsRepo(ctx)

    @Volatile var server = ServerConfig(ServerConfig.DEFAULT_OSRM, ServerConfig.DEFAULT_PHOTON, ServerConfig.DEFAULT_WEATHER,
        ServerConfig.DEFAULT_TILES, BuildConfig.SUPABASE_URL, BuildConfig.SUPABASE_ANON_KEY)

    val osrm = OsrmClient { server }
    val photon = PhotonClient { server }
    val weather = WeatherClient { server }
    val supabase = SupabaseClient { server }
    val places = app.caro.engine.OfflinePlaces(ctx)
    val offlineMaps = app.caro.engine.OfflineMaps(ctx)
    val network = app.caro.engine.NetworkMonitor(ctx)
    val trips = app.caro.engine.TripPlans(ctx)

    val nominatim = app.caro.net.NominatimClient()

    /**
     * Place search: your saved and recent places (work offline), Photon online, and the optional offline Overture
     * file, merged and ranked together. With [deep], Nominatim is asked too (better at full addresses; used only
     * after typing pauses because its fair-use rule forbids search-as-you-type).
     */
    suspend fun searchPlaces(q: String, near: app.caro.core.geo.LatLng?, deep: Boolean = false): List<app.caro.net.PlaceResult> = kotlinx.coroutines.coroutineScope {
        val mq = app.caro.core.search.MalaysianQuery
        val mine = async { runCatching {
            val favs = db.places().favorites().first().map { app.caro.net.PlaceResult(it.label, it.address, app.caro.core.geo.LatLng(it.lat, it.lon), "saved",
                near?.let { n -> app.caro.core.geo.Geo.distanceM(n, app.caro.core.geo.LatLng(it.lat, it.lon)) }) }
            val recents = db.places().recents().first().map { app.caro.net.PlaceResult(it.name, it.address, app.caro.core.geo.LatLng(it.lat, it.lon), "recent",
                near?.let { n -> app.caro.core.geo.Geo.distanceM(n, app.caro.core.geo.LatLng(it.lat, it.lon)) }) }
            (favs + recents).filter { mq.nameMatch(q, it.name + " " + it.address) >= 0.75 }
        }.getOrDefault(emptyList()) }
        val off = async { runCatching { places.search(q, near) }.getOrDefault(emptyList()) }
        val on = async { runCatching { photon.search(q, near) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
        val nom = async { if (deep) runCatching { nominatim.search(q, near) }.getOrDefault(emptyList()) else emptyList() }
        val local = mine.await(); val offline = off.await(); val online = on.await(); val second = nom.await()
        if (online.isFailure && offline.isEmpty() && local.isEmpty() && second.isEmpty()) throw online.exceptionOrNull()!!
        val merged = (local + online.getOrDefault(emptyList()) + second + offline)
            .distinctBy { "${it.name.lowercase().take(30)}|${"%.3f".format(it.position.lat)}|${"%.3f".format(it.position.lon)}" }
        mq.rank(q, merged, { it.name }, { it.distanceM }, { if (it.kind == "saved" || it.kind == "recent") 0 else 2 }, { it.address }).take(15)
    }

    /** True when the best result clearly matches what was typed (then Nominatim isn't needed). */
    fun goodEnough(q: String, results: List<app.caro.net.PlaceResult>): Boolean =
        results.take(3).any { app.caro.core.search.MalaysianQuery.nameMatch(q.replace(Regex("\\b\\d{5}\\b"), " "), it.name + " " + it.address) >= 0.85 }

    val totalRamMb: Long
    val candidatesPerCheck: Int
    init {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        totalRamMb = mi.totalMem / (1024 * 1024)
        candidatesPerCheck = DeviceTier.candidatesFor(totalRamMb, am.isLowRamDevice)
        scope.launch { settings.flow.collect { server = it.server } }
    }

    val roadReports = app.caro.engine.RoadReportsRepo(supabase)
    val offlineRouting = app.caro.engine.OfflineRouting(ctx)
    val pois = app.caro.engine.PoiStore(ctx)
    val routing = RoutingRepository(db, settings, osrm, weather, supabase, candidatesPerCheck).also {
        it.roadReports = roadReports
        it.offlineRouter = { offlineRouting.router() }
        // Toll prices not loaded yet (first start, or the file was still downloading): fetch them for the next plan.
        it.tollTable = { pois.tolls ?: null.also { scope.launch { runCatching { pois.refresh(network.online.value) } } } }
        it.lightData = { pois.lights to pois.lightWaits }
        it.isOnline = { network.online.value }
        // Motorcycle routing on the phone: road network around the server's car route (or the straight line when
        // there's no server), which covers the rider's own lanes and short cuts nearby.
        it.prepareCorridor = { pts ->
            val online = network.online.value
            val line = if (!online) pts else runCatching { osrm.route(pts, 0, emptySet(), null).firstOrNull()?.geometry }.getOrNull() ?: pts
            runCatching { offlineRouting.prepare(line, online) }.onFailure { app.caro.engine.CrashLog.caught("motorcycle network", it) }
        }
    }

    /** Road network around a route for re-routing without internet (downloads when online, else loads what's saved). */
    fun prepareOfflineRouting(route: List<app.caro.core.geo.LatLng>, onReady: ((app.caro.core.route.RoadGraph) -> Unit)? = null) {
        val online = network.online.value
        scope.launch {
            // Offline with a strip already loaded: keep it (nothing new can come), just use it.
            if (online || offlineRouting.router() == null)
                runCatching { offlineRouting.prepare(route, online) }.onFailure { app.caro.engine.CrashLog.caught("offline routing", it) }
            offlineRouting.graph()?.let { g -> onReady?.invoke(g) }
        }
    }

    init {
        // Signal back (and app start): finish any route map or road network download that was cut off.
        scope.launch {
            network.online.collect { on ->
                runCatching { pois.refresh(on) }
                if (!on) return@collect
                runCatching { offlineMaps.resume() }
                offlineRouting.lastRoute.takeIf { it.size >= 2 }?.let { prepareOfflineRouting(it) }
            }
        }
    }
    val learning = LearningRepository(db, settings, osrm, supabase, routing)
    val speaker by lazy { Speaker(ctx) }
    val structures = app.caro.engine.Structures(ctx, supabase)
    val navigation: NavigationController by lazy { NavigationController(ctx, db, settings, routing, speaker).also {
        it.structures = structures; it.roadReports = roadReports
        it.tollTable = { pois.tolls }
        it.lightData = { pois.lights to pois.lightWaits }
        it.onLightsLearned = { scope.launch(kotlinx.coroutines.Dispatchers.IO) { pois.saveLightWaits() } }
        // Every route that becomes active (start, re-route) gets a silent offline copy of the map around it.
        it.onRouteActive = { e ->
            if (network.online.value) offlineMaps.auto(e.route.geometry, server.tileStyleUrl)
            // Its road network also gives the speed limits along it.
            prepareOfflineRouting(e.route.geometry) { g ->
                runCatching { app.caro.core.route.SpeedLimitProfile.along(e.route.geometry, g) }.getOrNull()
                    ?.let { p -> navigation.setSpeedLimits(e.route.geometry, p) }
            }
        }
        it.onServerResult = network::reportRequest
    } }
}

class CaroApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        app.caro.engine.CrashLog.install(this)
        MapLibre.getInstance(this)
        container = AppContainer(this)
        app.caro.engine.LearnWorker.enqueue(this)   // pick up any trip left unprocessed
        app.caro.engine.CrashLog.stateProvider = {
            val d = container.navigation.ui.value
            "mode=${d.mode} route=${d.route?.route?.let { r -> "${(r.distanceM / 1000).toInt()}km/${r.geometry.size}pts/${r.maneuvers.size}turns/${r.splits.size}splits" } ?: "-"} " +
                "offRoute=${d.nav?.offRoute} rechecking=${d.rechecking} stopsLeft=${d.stopsLeft} pip=${app.caro.MainActivity.inPip.value} " +
                "offlineMap=${container.offlineMaps.state.value::class.simpleName} ram=${container.totalRamMb}MB candidates=${container.candidatesPerCheck}"
        }
        container.scope.launch {
            // A crash report that couldn't be sent last time (no signal): try again.
            app.caro.engine.CrashLog.takeUnsent(this@CaroApp)?.let { r -> if (container.supabase.configured)
                runCatching { container.supabase.reportCrash(r) }.onFailure { app.caro.engine.CrashLog.keepForRetry(this@CaroApp, r) } }
            val st = container.settings.current()
            if (st.placesEnabled && !container.places.status.value.installed) app.caro.engine.PlacesWorker.schedule(this@CaroApp, st.placesWifiOnly, st.placesMonths)
        }
    }
}
