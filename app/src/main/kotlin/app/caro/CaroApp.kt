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

    val totalRamMb: Long
    val candidatesPerCheck: Int
    init {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        totalRamMb = mi.totalMem / (1024 * 1024)
        candidatesPerCheck = DeviceTier.candidatesFor(totalRamMb, am.isLowRamDevice)
        scope.launch { settings.flow.collect { server = it.server } }
    }

    val routing = RoutingRepository(db, settings, osrm, weather, supabase, candidatesPerCheck)
    val learning = LearningRepository(db, settings, osrm, supabase, routing)
    val speaker by lazy { Speaker(ctx) }
    val navigation by lazy { NavigationController(ctx, db, settings, routing, speaker) }
}

class CaroApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        MapLibre.getInstance(this)
        container = AppContainer(this)
        app.caro.engine.LearnWorker.enqueue(this)   // pick up any trip left unprocessed
    }
}
