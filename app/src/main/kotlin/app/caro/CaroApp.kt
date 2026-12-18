package app.caro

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

    /** Place search: online (Photon) + the optional offline Overture file, merged and ranked together. */
    suspend fun searchPlaces(q: String, near: app.caro.core.geo.LatLng?): List<app.caro.net.PlaceResult> = kotlinx.coroutines.coroutineScope {
        val off = async { runCatching { places.search(q, near) }.getOrDefault(emptyList()) }
        val on = async { runCatching { photon.search(q, near) } }
        val offline = off.await(); val online = on.await()
        if (online.isFailure && offline.isEmpty()) throw online.exceptionOrNull()!!
        val merged = (online.getOrDefault(emptyList()) + offline)
            .distinctBy { "${it.name.lowercase().take(30)}|${"%.3f".format(it.position.lat)}|${"%.3f".format(it.position.lon)}" }
        app.caro.core.search.MalaysianQuery.rank(q, merged, { it.name }, { it.distanceM }, { 0 }).take(15)
    }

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
    val routing = RoutingRepository(db, settings, osrm, weather, supabase, candidatesPerCheck).also { it.roadReports = roadReports }
    val learning = LearningRepository(db, settings, osrm, supabase, routing)
    val speaker by lazy { Speaker(ctx) }
    val structures = app.caro.engine.Structures(ctx, supabase)
    val navigation by lazy { NavigationController(ctx, db, settings, routing, speaker).also { it.structures = structures; it.roadReports = roadReports } }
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
