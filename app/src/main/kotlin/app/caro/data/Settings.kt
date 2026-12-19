package app.caro.data

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import app.caro.BuildConfig
import app.caro.core.learn.DriverCalibration
import app.caro.core.score.PersonalPrefs
import app.caro.core.score.RouteMode
import app.caro.core.time.WeekendRule
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.util.UUID

private val Context.store by preferencesDataStore("caro_settings")

data class ServerConfig(
    val osrmUrl: String,
    val photonUrl: String,
    val weatherUrl: String,
    val tileStyleUrl: String,
    val supabaseUrl: String,
    val supabaseKey: String,
) {
    val syncConfigured get() = supabaseUrl.isNotBlank() && supabaseKey.isNotBlank()

    companion object {
        const val DEFAULT_OSRM = "https://router.project-osrm.org"
        /** Second free public OSRM (FOSSGIS / OpenStreetMap Germany), used only as a backup. */
        const val BACKUP_OSRM = "https://routing.openstreetmap.de/routed-car"
        const val DEFAULT_PHOTON = "https://photon.komoot.io"
        const val DEFAULT_WEATHER = "https://api.open-meteo.com"
        const val DEFAULT_TILES = "https://tiles.openfreemap.org/styles/liberty"
    }
}

data class CaroSettings(
    val consentGiven: Boolean,
    val shareAnonymous: Boolean,
    val driverId: String,
    val calibration: DriverCalibration,
    val weekend: WeekendRule,
    val holidays: Set<LocalDate>,
    val mode: RouteMode,
    val prefs: PersonalPrefs,
    val voice: Boolean,
    val alertBends: Boolean,
    val alertTraffic: Boolean,
    val alertLanes: Boolean,
    val server: ServerConfig,
    val theme: String = "auto",   // auto | day | night
    val sos: SosSettings = SosSettings(),
    val driving: app.caro.core.learn.DrivingProfile = app.caro.core.learn.DrivingProfile(),
    val whatIfEnabled: Boolean = true,      // show the "what if I average X km/h" tool
    val whatIfKmh: Int = 40,
    val orientation: String = "auto",       // auto | portrait | landscape
    val pipAuto: Boolean = true,
    val syncStatus: String = "",
    val carShape: String = "SEDAN",         // map icon: DOT, SEDAN, HATCH, SUV, MPV, PICKUP
    val carColour: Int = 0xFFF4F5F7.toInt(),            // last upload of road summaries, shown under the sharing toggle
    val askStructures: Boolean = true,      // optional: after a trip, ask about suspected flyovers the map doesn't show            // shrink to picture-in-picture when leaving the app while navigating
    /** Toll vehicle class: 1 car, 2 van/2-axle lorry, 3 lorry 3+ axles, 4 taxi, 5 bus. */
    val tollClass: Int = 1,
    /** CAR or MOTORCYCLE: which roads may be used, map icon, toll prices, rider alerts, and which learning the trip feeds. */
    val vehicle: String = "CAR",
    val placesEnabled: Boolean = false,     // offline Overture place search (optional download)
    val placesWifiOnly: Boolean = true,
    val placesMonths: Int = 1,              // update every N months, 0 = never
) {
    val motorcycle: Boolean get() = vehicle == "MOTORCYCLE"
    val routeVehicle: app.caro.core.route.Vehicle get() = if (motorcycle) app.caro.core.route.Vehicle.MOTORCYCLE else app.caro.core.route.Vehicle.CAR
}

class SettingsRepo(private val ctx: Context) {
    private object K {
        val consent = booleanPreferencesKey("consent")
        val share = booleanPreferencesKey("share_anonymous")
        val driver = stringPreferencesKey("driver_id")
        val calLog = doublePreferencesKey("cal_log")
        val accel = doublePreferencesKey("drv_accel")
        val brake = doublePreferencesKey("drv_brake")
        val drvTrips = intPreferencesKey("drv_trips")
        val calN = intPreferencesKey("cal_n")
        val calOn = booleanPreferencesKey("cal_on")
        val weekend = stringPreferencesKey("weekend")
        val theme = stringPreferencesKey("theme")
        val sosTgToken = stringPreferencesKey("sos_tg_token")
        val sosTgChat = stringPreferencesKey("sos_tg_chat")
        val sosWa = stringPreferencesKey("sos_wa")
        val sosMinutes = intPreferencesKey("sos_minutes")
        val sosEvery = intPreferencesKey("sos_every_s")
        val sosText = stringPreferencesKey("sos_text")
        val whatIfOn = booleanPreferencesKey("whatif_on")
        val placesOn = booleanPreferencesKey("places_on")
        val orientation = stringPreferencesKey("orientation")
        val pipAuto = booleanPreferencesKey("pip_auto")
        val askStructures = booleanPreferencesKey("ask_structures")
        val tollClass = intPreferencesKey("toll_class")
        val vehicle = stringPreferencesKey("vehicle")
        val syncStatus = stringPreferencesKey("sync_status")
        val carShape = stringPreferencesKey("car_shape")
        val carColour = intPreferencesKey("car_colour")
        val placesWifi = booleanPreferencesKey("places_wifi")
        val placesMonths = intPreferencesKey("places_months")
        val whatIfKmh = intPreferencesKey("whatif_kmh")
        val holidays = stringPreferencesKey("holidays")
        val mode = stringPreferencesKey("mode")
        val avoidTolls = booleanPreferencesKey("avoid_tolls")
        val avoidMotorways = booleanPreferencesKey("avoid_motorways")
        val reliability = doublePreferencesKey("reliability")
        val fewerTurns = booleanPreferencesKey("fewer_turns")
        val avoidMinor = booleanPreferencesKey("avoid_minor")
        val voice = booleanPreferencesKey("voice")
        val bends = booleanPreferencesKey("alert_bends")
        val traffic = booleanPreferencesKey("alert_traffic")
        val lanes = booleanPreferencesKey("alert_lanes")
        val osrm = stringPreferencesKey("osrm_url")
        val photon = stringPreferencesKey("photon_url")
        val weather = stringPreferencesKey("weather_url")
        val tiles = stringPreferencesKey("tiles_url")
        val sbUrl = stringPreferencesKey("supabase_url")
        val sbKey = stringPreferencesKey("supabase_key")
    }

    val flow: Flow<CaroSettings> = ctx.store.data.map(::read)

    suspend fun current(): CaroSettings = flow.first()

    private fun read(p: Preferences) = CaroSettings(
        consentGiven = p[K.consent] ?: false,
        shareAnonymous = p[K.share] ?: true,
        driverId = p[K.driver] ?: "",
        calibration = DriverCalibration(p[K.calLog] ?: 0.0, p[K.calN] ?: 0, p[K.calOn] ?: true),
        weekend = runCatching { WeekendRule.valueOf(p[K.weekend] ?: "") }.getOrDefault(WeekendRule.SAT_SUN),
        holidays = (p[K.holidays] ?: "").split(',').mapNotNull { runCatching { LocalDate.parse(it.trim()) }.getOrNull() }.toSet(),
        mode = runCatching { RouteMode.valueOf(p[K.mode] ?: "") }.getOrDefault(RouteMode.FASTEST),
        prefs = PersonalPrefs(p[K.avoidTolls] ?: false, p[K.avoidMotorways] ?: false, p[K.reliability] ?: 0.5, p[K.fewerTurns] ?: false, p[K.avoidMinor] ?: false),
        voice = p[K.voice] ?: true,
        theme = p[K.theme] ?: "auto",
        sos = SosSettings(p[K.sosTgToken].orEmpty(), p[K.sosTgChat].orEmpty(), p[K.sosWa].orEmpty(), p[K.sosMinutes] ?: 10, p[K.sosEvery] ?: 60,
            p[K.sosText] ?: SosSettings.DEFAULT_TEXT),
        whatIfEnabled = p[K.whatIfOn] ?: true,
        whatIfKmh = p[K.whatIfKmh] ?: 40,
        placesEnabled = p[K.placesOn] ?: false,
        orientation = p[K.orientation] ?: "auto",
        pipAuto = p[K.pipAuto] ?: true,
        askStructures = p[K.askStructures] ?: true,
        tollClass = p[K.tollClass] ?: 1,
        vehicle = p[K.vehicle] ?: "CAR",
        syncStatus = p[K.syncStatus] ?: "",
        carShape = p[K.carShape] ?: "SEDAN",
        carColour = p[K.carColour] ?: 0xFFF4F5F7.toInt(),
        placesWifiOnly = p[K.placesWifi] ?: true,
        placesMonths = p[K.placesMonths] ?: 1,
        driving = app.caro.core.learn.DrivingProfile(p[K.accel] ?: 1.4, p[K.brake] ?: 1.8, p[K.drvTrips] ?: 0),
        alertBends = p[K.bends] ?: true,
        alertTraffic = p[K.traffic] ?: true,
        alertLanes = p[K.lanes] ?: true,
        server = ServerConfig(
            osrmUrl = p[K.osrm]?.takeIf { it.isNotBlank() } ?: ServerConfig.DEFAULT_OSRM,
            photonUrl = p[K.photon]?.takeIf { it.isNotBlank() } ?: ServerConfig.DEFAULT_PHOTON,
            weatherUrl = p[K.weather]?.takeIf { it.isNotBlank() } ?: ServerConfig.DEFAULT_WEATHER,
            tileStyleUrl = p[K.tiles]?.takeIf { it.isNotBlank() } ?: ServerConfig.DEFAULT_TILES,
            // Built from GitHub secrets; a value typed in Settings overrides it.
            supabaseUrl = p[K.sbUrl]?.takeIf { it.isNotBlank() } ?: BuildConfig.SUPABASE_URL,
            supabaseKey = p[K.sbKey]?.takeIf { it.isNotBlank() } ?: BuildConfig.SUPABASE_ANON_KEY,
        ),
    )

    /** Pseudonymous install id: random, not linked to phone number, account or device id. */
    suspend fun ensureDriverId(): String {
        current().driverId.takeIf { it.isNotBlank() }?.let { return it }
        val id = UUID.randomUUID().toString()
        ctx.store.edit { it[K.driver] = id }
        return id
    }

    suspend fun resetDriverId() = ctx.store.edit { it[K.driver] = UUID.randomUUID().toString() }
    suspend fun setConsent(v: Boolean) = ctx.store.edit { it[K.consent] = v }
    suspend fun setShare(v: Boolean) = ctx.store.edit { it[K.share] = v }
    suspend fun setCalibration(c: DriverCalibration) = ctx.store.edit { it[K.calLog] = c.logRatio; it[K.calN] = c.samples; it[K.calOn] = c.enabled }
    suspend fun setWeekend(w: WeekendRule) = ctx.store.edit { it[K.weekend] = w.name }
    suspend fun setHolidays(d: Set<LocalDate>) = ctx.store.edit { it[K.holidays] = d.sorted().joinToString(",") }
    suspend fun setMode(m: RouteMode) = ctx.store.edit { it[K.mode] = m.name }
    suspend fun setPrefs(p: PersonalPrefs) = ctx.store.edit {
        it[K.avoidTolls] = p.avoidTolls; it[K.avoidMotorways] = p.avoidMotorways; it[K.reliability] = p.reliabilityWeight
        it[K.fewerTurns] = p.fewerTurns; it[K.avoidMinor] = p.avoidMinorRoads
    }
    suspend fun setVoice(v: Boolean) = ctx.store.edit { it[K.voice] = v }
    suspend fun setDriving(d: app.caro.core.learn.DrivingProfile) = ctx.store.edit { it[K.accel] = d.accelMps2; it[K.brake] = d.brakeMps2; it[K.drvTrips] = d.trips }
    suspend fun setAskStructures(v: Boolean) = ctx.store.edit { it[K.askStructures] = v }
    suspend fun setVehicle(v: String) = ctx.store.edit { it[K.vehicle] = if (v == "MOTORCYCLE") v else "CAR" }
    suspend fun setTollClass(v: Int) = ctx.store.edit { it[K.tollClass] = v.coerceIn(1, 5) }
    suspend fun setSyncStatus(v: String) = ctx.store.edit { it[K.syncStatus] = v }
    suspend fun setCar(shape: String, colour: Int) = ctx.store.edit { it[K.carShape] = shape; it[K.carColour] = colour }
    suspend fun setDisplay(orientation: String, pipAuto: Boolean) = ctx.store.edit { it[K.orientation] = orientation; it[K.pipAuto] = pipAuto }
    suspend fun setPlaces(on: Boolean, wifiOnly: Boolean, months: Int) = ctx.store.edit { it[K.placesOn] = on; it[K.placesWifi] = wifiOnly; it[K.placesMonths] = months }
    suspend fun setWhatIf(on: Boolean, kmh: Int) = ctx.store.edit { it[K.whatIfOn] = on; it[K.whatIfKmh] = kmh }
    suspend fun setSos(v: SosSettings) = ctx.store.edit {
        it[K.sosTgToken] = v.telegramToken.trim(); it[K.sosTgChat] = v.telegramChatId.trim(); it[K.sosWa] = v.whatsapp.trim()
        it[K.sosMinutes] = v.minutes; it[K.sosEvery] = v.everySeconds; it[K.sosText] = v.message
    }
    suspend fun setTheme(v: String) = ctx.store.edit { it[K.theme] = v }
    suspend fun setAlerts(bends: Boolean, traffic: Boolean, lanes: Boolean) = ctx.store.edit { it[K.bends] = bends; it[K.traffic] = traffic; it[K.lanes] = lanes }
    suspend fun setServer(osrm: String, photon: String, weather: String, tiles: String, sbUrl: String, sbKey: String) = ctx.store.edit {
        it[K.osrm] = osrm.trim(); it[K.photon] = photon.trim(); it[K.weather] = weather.trim(); it[K.tiles] = tiles.trim()
        it[K.sbUrl] = sbUrl.trim(); it[K.sbKey] = sbKey.trim()
    }
}

/**
 * Emergency button settings. Kept only on this phone (never uploaded).
 * Telegram: a bot you create with @BotFather (token) + your chat or group id -> fully automatic live location.
 * WhatsApp: a number in international form (60123456789) -> opens the chat with the message ready; you tap Send.
 */
data class SosSettings(
    val telegramToken: String = "",
    val telegramChatId: String = "",
    val whatsapp: String = "",
    val minutes: Int = 10,
    val everySeconds: Int = 60,
    val message: String = DEFAULT_TEXT,
) {
    val telegramReady get() = telegramToken.isNotBlank() && telegramChatId.isNotBlank()
    val whatsappReady get() = whatsapp.filter { it.isDigit() }.length >= 9
    val anyReady get() = telegramReady || whatsappReady
    companion object { const val DEFAULT_TEXT = "EMERGENCY: I need help. My location (from CARO):" }
}
