package app.caro.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.caro.location.EmergencyService
import app.caro.engine.DriveMode
import app.caro.CaroApp
import app.caro.core.geo.LatLng
import app.caro.core.learn.DriverCalibration
import app.caro.core.learn.JourneyOutcome
import app.caro.core.learn.OutcomeStats
import app.caro.core.nav.Fix
import app.caro.core.score.PersonalPrefs
import app.caro.core.score.RouteMode
import app.caro.core.time.WeekendRule
import app.caro.data.CaroSettings
import app.caro.data.FavoritePlace
import app.caro.data.JourneyEntity
import app.caro.data.RecentPlace
import app.caro.engine.PlanResult
import app.caro.engine.driverHash
import app.caro.location.GpsMode
import app.caro.location.LocationSource
import app.caro.net.PlaceResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate

data class Destination(val name: String, val address: String, val position: LatLng)

data class PlanUi(
    val stops: List<Destination> = emptyList(),   // in the order the user entered them
    val keepOrder: Boolean = true,
    val lastIsFinal: Boolean = true,
    val order: List<Int> = emptyList(),           // visiting order (indices into stops)
    val legs: List<PlanResult> = emptyList(),
    val legIndex: Int = 0,
    val selectedPerLeg: List<Int> = emptyList(),
    val loading: Boolean = false,
    val departureMs: Long? = null,                // null = leave now
    val error: String? = null,
) {
    val destination: Destination? get() = stops.lastOrNull()
    val multi get() = stops.size > 1
    val result: PlanResult? get() = legs.getOrNull(legIndex)
    val selected: Int get() = selectedPerLeg.getOrElse(legIndex) { 0 }
    val orderedStops: List<Destination> get() = if (order.size == stops.size) order.map { stops[it] } else stops
}

data class SearchUi(val query: String = "", val loading: Boolean = false, val results: List<PlaceResult> = emptyList(), val error: String? = null)

enum class Screen { HOME, SEARCH, HISTORY, SETTINGS }

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val c = (app as CaroApp).container
    val settings: StateFlow<CaroSettings?> = c.settings.flow.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val favorites = c.db.places().favorites().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val recents = c.db.places().recents().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val journeys = c.db.journeys().recent().stateIn(viewModelScope, SharingStarted.Lazily, emptyList())
    val learnedSegments = c.db.learning().learnedSegments().stateIn(viewModelScope, SharingStarted.Lazily, 0)
    val drive = c.navigation.ui

    private val _screen = MutableStateFlow(Screen.HOME); val screen = _screen.asStateFlow()
    private val _plan = MutableStateFlow(PlanUi()); val plan = _plan.asStateFlow()
    private val _search = MutableStateFlow(SearchUi()); val search = _search.asStateFlow()
    private val _location = MutableStateFlow<Fix?>(null); val location = _location.asStateFlow()
    private val _toast = MutableStateFlow<String?>(null); val toast = _toast.asStateFlow()
    private val _outcomes = MutableStateFlow<OutcomeStats.Summary?>(null); val outcomes = _outcomes.asStateFlow()

    private val browsing = LocationSource(app)
    /** True while the search screen is adding an extra stop rather than replacing the destination. */
    var addingStop = false
    private var searchJob: Job? = null

    fun go(s: Screen) { _screen.value = s; if (s == Screen.HISTORY) refreshOutcomes() }
    fun toast(msg: String?) { _toast.value = msg }

    // ---------- location while browsing the map (low power) ----------

    fun startBrowsingLocation() {
        browsing.lastKnown { if (_location.value == null) _location.value = it }
        browsing.start(GpsMode.BROWSING) { _location.value = it }
    }
    fun stopBrowsingLocation() = browsing.stop()

    // ---------- search ----------

    fun query(q: String) {
        _search.update { it.copy(query = q, error = null) }
        searchJob?.cancel()
        if (q.trim().length < 2) { _search.update { it.copy(results = emptyList(), loading = false) }; return }
        searchJob = viewModelScope.launch {
            delay(350)   // debounce while typing
            _search.update { it.copy(loading = true) }
            val near = _location.value?.position
            var result = try { Result.success(c.searchPlaces(q.trim(), near)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }   // the user typed more: not an error
                catch (e: Exception) { Result.failure(e) }
            if (result.isFailure) {   // one quiet retry: the free server sometimes drops a request
                delay(1200)
                result = try { Result.success(c.searchPlaces(q.trim(), near)) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            }
            result.onSuccess { r -> _search.update { it.copy(results = r, loading = false, error = null) } }
                .onFailure { e -> _search.update { it.copy(loading = false, error = searchError(e)) } }
            // Weak answers (e.g. a full address)? Once typing has paused, ask OpenStreetMap's address search too.
            val first = result.getOrNull().orEmpty()
            if (!c.goodEnough(q.trim(), first)) {
                delay(700)
                _search.update { it.copy(loading = true) }
                try {
                    val deep = c.searchPlaces(q.trim(), near, deep = true)
                    _search.update { it.copy(results = deep, loading = false, error = null) }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e
                } catch (e: Exception) { _search.update { it.copy(loading = false) } }
            }
        }
    }

    fun clearSearch() { _search.value = SearchUi() }

    /** Plain words: offline vs. a busy server are different problems. */
    private fun searchError(e: Throwable): String {
        val cm = getApplication<android.app.Application>().getSystemService(android.net.ConnectivityManager::class.java)
        val online = runCatching { cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true }.getOrDefault(true)
        return when {
            !online -> "No internet connection. Saved and recent places still work."
            e is java.net.SocketTimeoutException -> "The search server is slow right now. Try again in a moment."
            e is app.caro.net.HttpException && e.code == 429 -> "The free search server is busy. Try again in a few seconds."
            else -> "Search server didn't answer (${e.javaClass.simpleName}). Try again."
        }
    }

    fun choose(d: Destination) {
        viewModelScope.launch { c.db.places().addRecent(RecentPlace(name = d.name, address = d.address, lat = d.position.lat, lon = d.position.lon, usedMs = System.currentTimeMillis())) }
        _screen.value = Screen.HOME
        if (addingStopDriving) {
            addingStopDriving = false
            _toast.value = "Adding ${d.name}…"
            viewModelScope.launch { _toast.value = c.navigation.insertStop(d.position, d.name) ?: "Stop added: ${d.name}. Then on to your destination." }
            return
        }
        _plan.value = if (addingStop && _plan.value.stops.isNotEmpty()) _plan.value.copy(stops = _plan.value.stops + d, legs = emptyList(), legIndex = 0)
        else PlanUi(stops = listOf(d))
        addingStop = false
        replan()
    }

    fun chooseOnMap(p: LatLng) {
        viewModelScope.launch {
            val name = c.photon.reverse(p)
            choose(Destination(name?.name ?: "Dropped pin", name?.address ?: "%.5f, %.5f".format(p.lat, p.lon), p))
        }
    }

    /** A place shared into CARO (Google Maps / Waze / browser link, geo: link, coordinates or an address). */
    fun handleShared(text: String) {
        if (text.isBlank()) return
        viewModelScope.launch {
            val parsed = app.caro.core.search.SharedLocation.parse(text)
            var pos = parsed.position
            var name = parsed.name
            if (pos == null && parsed.shortLink != null) {
                // maps.app.goo.gl/... -> google.com/maps/place/<name>/@lat,lon...!3d<lat>!4d<lon>
                val chain = app.caro.net.Http.redirectChain(parsed.shortLink!!)
                pos = chain.firstNotNullOfOrNull { app.caro.core.search.SharedLocation.coordinates(it) }
                if (name == null) name = chain.firstNotNullOfOrNull { app.caro.core.search.SharedLocation.nameFromUrl(it) }
                if (pos == null && name == null && chain.isEmpty()) { _toast.value = "Couldn't open that link (no internet?)"; return@launch }
            }
            val p = parsed.copy(name = name)
            val at = pos
            if (at != null) {
                val near = if (p.name == null) runCatching { c.photon.reverse(at) }.getOrNull() else null
                choose(Destination(p.name ?: near?.name ?: "Shared place", p.address ?: near?.address ?: "%.5f, %.5f".format(at.lat, at.lon), at))
                return@launch
            }
            // No coordinates (Google "share place" links only carry a private place ID): find it by name,
            // inside the area the shared address points to (postcode / town), else nearest to you.
            val me = _location.value?.position
            val area = p.address?.let { addr ->
                val parts = addr.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                val postcodeTown = parts.firstOrNull { Regex("\\b\\d{5}\\b").containsMatchIn(it) }
                listOfNotNull(postcodeTown, parts.takeLast(2).joinToString(", "), addr).distinct().firstNotNullOfOrNull { q ->
                    runCatching { c.searchPlaces(q, me).firstOrNull()?.position }.getOrNull()
                }
            }
            val bias = area ?: me
            val q = p.name ?: p.address ?: text.take(120)
            val found = runCatching { c.searchPlaces(q, bias) }.getOrNull().orEmpty()
            val hit = found.minByOrNull { r ->
                val km = bias?.let { app.caro.core.geo.Geo.distanceM(it, r.position) / 1000 } ?: 0.0
                (1 - app.caro.core.search.MalaysianQuery.nameMatch(q, r.name)) * 50 + km
            }?.takeIf { r -> area == null || app.caro.core.geo.Geo.distanceM(area, r.position) < 40_000 }
                ?: found.firstOrNull()?.takeIf { area == null }
            if (hit != null) choose(Destination(p.name ?: hit.name, p.address ?: hit.address, hit.position))
            else {
                // Let the user pick from the closest matches instead of guessing.
                _toast.value = "Couldn't pin that place exactly. Pick the right one from the list."
                go(Screen.SEARCH); query(p.name ?: q)
            }
        }
    }

    fun clearPlan() {
        _plan.value = PlanUi()
        if (drive.value.mode == DriveMode.IDLE) viewModelScope.launch { runCatching { c.offlineMaps.cleanUpAfterTrip() } }
    }

    // ---------- routes ----------

    fun setMode(m: RouteMode) { viewModelScope.launch { c.settings.setMode(m); replan(m) } }
    fun setPrefs(p: PersonalPrefs) { viewModelScope.launch { c.settings.setPrefs(p); replan() } }
    fun setDeparture(ms: Long?) { _plan.update { it.copy(departureMs = ms) }; replan() }
    fun select(i: Int) { _plan.update { p -> p.copy(selectedPerLeg = List(p.legs.size) { k -> if (k == p.legIndex) i else p.selectedPerLeg.getOrElse(k) { 0 } }) }; autoOfflineMap() }

    fun roadNetworkMb(): Double = c.offlineRouting.sizeBytes() / 1_048_576.0
    fun clearRoadNetwork() = c.offlineRouting.clear()

    /** Silent offline copy of the chosen route's map (nothing on screen; used by itself when the signal drops). */
    private fun autoOfflineMap() {
        val geo = planGeometry(); if (geo.size < 2) return
        c.prepareOfflineRouting(geo)
        if (c.network.online.value) c.offlineMaps.auto(geo, c.server.tileStyleUrl)
    }

    // ---------- add a stop while driving ----------
    private var addingStopDriving = false
    fun addStopWhileDriving() { addingStopDriving = true; addingStop = false; _screen.value = Screen.SEARCH }

    // ---------- trip planner: save a trip, start it later ----------
    val trips = c.trips.all
    fun saveTrip(name: String, leaveAtMs: Long?) {
        val p = _plan.value; if (p.stops.isEmpty()) return
        val here = _location.value?.position
        c.trips.put(app.caro.engine.TripPlan(System.currentTimeMillis(), name.ifBlank { p.destination?.name ?: "Trip" },
            p.stops.map { app.caro.engine.TripStop(it.name, it.address, it.position.lat, it.position.lon) }, p.keepOrder, p.lastIsFinal,
            leaveAtMs, here?.lat, here?.lon))
        _toast.value = if (leaveAtMs != null) "Trip saved. CARO will remind you 15 minutes before it's time to leave." else "Trip saved. Open it from My trips."
    }
    fun openTrip(id: Long) {
        val t = c.trips.get(id) ?: return
        _screen.value = Screen.HOME
        _plan.value = PlanUi(stops = t.stops.map { Destination(it.name, it.address, LatLng(it.lat, it.lon)) }, keepOrder = t.keepOrder, lastIsFinal = t.lastIsFinal,
            departureMs = t.leaveAtMs?.takeIf { it > System.currentTimeMillis() + 10 * 60_000L })
        replan()
    }
    fun deleteTrip(id: Long) = c.trips.delete(id)
    fun selectLeg(i: Int) { _plan.update { it.copy(legIndex = i) } }
    fun addStop() { addingStop = true; _screen.value = Screen.SEARCH }
    fun removeStop(i: Int) { _plan.update { it.copy(stops = it.stops.filterIndexed { k, _ -> k != i }, legs = emptyList(), legIndex = 0) }; if (_plan.value.stops.isEmpty()) clearPlan() else replan() }
    fun moveStop(i: Int, delta: Int) {
        _plan.update { p -> val l = p.stops.toMutableList(); val j = (i + delta).coerceIn(0, l.lastIndex); val x = l.removeAt(i); l.add(j, x); p.copy(stops = l, legs = emptyList()) }
        replan()
    }
    fun setKeepOrder(v: Boolean) { _plan.update { it.copy(keepOrder = v) }; replan() }
    fun setLastIsFinal(v: Boolean) { _plan.update { it.copy(lastIsFinal = v) }; replan() }

    fun replan(modeOverride: RouteMode? = null) {
        if (_plan.value.stops.isEmpty()) return
        val origin = _location.value?.position
        if (origin == null) { _plan.update { it.copy(error = "Waiting for your GPS position…") }; viewModelScope.launch { delay(2500); if (_location.value != null) replan(modeOverride) }; return }
        _plan.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val s = c.settings.current()
            val p = _plan.value
            runCatching {
                c.routing.planTrip(origin, p.stops.map { it.position }, p.keepOrder, p.lastIsFinal, p.departureMs ?: System.currentTimeMillis(),
                    modeOverride ?: s.mode, s.prefs, if (s.shareAnonymous) driverHash(c.settings.ensureDriverId()) else null, s.calibration.ratio)
            }.onSuccess { (order, legs) -> _plan.update { it.copy(loading = false, order = order, legs = legs, legIndex = 0, selectedPerLeg = List(legs.size) { 0 },
                error = if (legs.isEmpty() || legs.any { l -> l.ranked.isEmpty() }) "No route found for every stop" else null) }; autoOfflineMap() }
                .onFailure { e -> _plan.update { it.copy(loading = false, error = "Couldn't get routes: ${e.message?.take(60)}") } }
        }
    }

    fun startNavigation() {
        val p = _plan.value
        if (p.legs.isEmpty()) return
        val stops = p.orderedStops
        val legs = p.legs.mapIndexedNotNull { k, leg ->
            val chosen = leg.ranked.getOrNull(p.selectedPerLeg.getOrElse(k) { 0 }) ?: return@mapIndexedNotNull null
            val d = stops.getOrNull(k) ?: return@mapIndexedNotNull null
            app.caro.engine.NavigationController.Leg(chosen, leg.ranked, d.position, d.name, leg.rainNote)
        }
        viewModelScope.launch {
            val s = c.settings.current()
            stopBrowsingLocation()
            c.navigation.startNavigation(legs, s.mode, p.legs.first().weather?.condition?.name)
            _plan.value = PlanUi()
        }
    }

    fun startRecording() {
        viewModelScope.launch {
            stopBrowsingLocation()
            val wx = _location.value?.position?.let { c.weather.current(it) }
            c.navigation.startRecording(_location.value?.position, wx?.condition?.name)
            _toast.value = "Recording. Use Waze or any app to navigate; CARO learns in the background."
        }
    }

    // ---------- offline maps (route + 5 km around it) ----------

    val offlineMap = c.offlineMaps.state
    private val _savedMaps = MutableStateFlow<List<app.caro.engine.SavedMap>>(emptyList()); val savedMaps = _savedMaps.asStateFlow()

    /** Every chosen leg of the current plan, joined. */
    private fun planGeometry(p: PlanUi = _plan.value): List<LatLng> = p.legs.flatMapIndexed { k, leg ->
        leg.ranked.getOrNull(p.selectedPerLeg.getOrElse(k) { 0 })?.evaluation?.route?.geometry.orEmpty()
    }
    fun offlineEstimateMb(): Double = runCatching { c.offlineMaps.estimateMb(planGeometry()) }.getOrDefault(0.0)
    fun downloadOfflineMap(keep: Boolean) {
        val geo = planGeometry(); if (geo.isEmpty()) return
        val name = _plan.value.destination?.name?.ifBlank { null } ?: "Trip"
        c.offlineMaps.download(geo, "To $name", c.server.tileStyleUrl, keep)
    }
    fun cancelOfflineMap() = c.offlineMaps.cancel()
    fun refreshSavedMaps() = viewModelScope.launch { _savedMaps.value = runCatching { c.offlineMaps.list() }.getOrDefault(emptyList()) }
    fun deleteSavedMap(id: Long) = viewModelScope.launch { c.offlineMaps.delete(id); _savedMaps.value = c.offlineMaps.list() }
    fun keepSavedMap(id: Long, keep: Boolean) = viewModelScope.launch { c.offlineMaps.setKeep(id, keep); _savedMaps.value = c.offlineMaps.list() }

    init {
        // When a trip ends (by the End button or on arrival), delete offline maps the user didn't keep.
        viewModelScope.launch {
            var was = drive.value.mode
            drive.collect { d ->
                if (was != DriveMode.IDLE && d.mode == DriveMode.IDLE) {
                    runCatching { c.offlineMaps.cleanUpAfterTrip() }   // the trip's silent offline copy is removed quietly
                }
                was = d.mode
            }
        }
    }

    // ---------- optional after-trip flyover questions ----------

    val structureQuestions = c.structures.questions
    fun answerStructure(q: app.caro.engine.StructureQuestion, level: Int?) = viewModelScope.launch {
        val r = c.structures.answer(q, level) ?: return@launch
        val s = c.settings.current()
        if (s.shareAnonymous && s.consentGiven && c.supabase.configured)
            runCatching { c.supabase.reportStructure(driverHash(c.settings.ensureDriverId()), r, q.roadName.ifBlank { null }) }
        _toast.value = "Thanks, CARO will use this for everyone"
    }
    fun skipStructureQuestions() = c.structures.skipAll()
    fun setTollClass(v: Int) = viewModelScope.launch { c.settings.setTollClass(v) }
    fun setVehicle(v: String) = viewModelScope.launch { c.settings.setVehicle(v) }
    fun setAskStructures(v: Boolean) = viewModelScope.launch { c.settings.setAskStructures(v); if (!v) c.structures.skipAll() }

    /** Sends last time's crash report to the shared database (kept for retry if offline). */
    fun sendCrashReport(r: app.caro.engine.CrashReport) = viewModelScope.launch {
        if (!c.supabase.configured) return@launch
        val ok = runCatching { c.supabase.reportCrash(r) }.isSuccess
        if (!ok) app.caro.engine.CrashLog.keepForRetry(getApplication(), r)
    }

    // ---------- road reports (two taps: Report, then what) ----------

    val liveReports = c.roadReports.live
    /** Where the first tap happened; null = panel closed. */
    private val _reportAt = MutableStateFlow<Pair<LatLng, Double?>?>(null); val reportAt = _reportAt.asStateFlow()

    // ---------- Nearby: petrol, food, coffee, marts, mosques, R&R ----------
    data class NearbyUi(val category: app.caro.core.places.PoiCategory? = null, val hits: List<app.caro.core.places.PoiHit> = emptyList(),
                        val loading: Boolean = false, val onRoute: Boolean = false)
    private val _nearby = MutableStateFlow<NearbyUi?>(null); val nearby = _nearby.asStateFlow()
    val pois = c.pois.all

    fun openNearby() {
        _nearby.value = NearbyUi(onRoute = drive.value.mode == DriveMode.NAVIGATING && drive.value.route != null)
        if (pois.value.isEmpty()) viewModelScope.launch { c.pois.refresh(c.network.online.value) }
    }
    fun closeNearby() { _nearby.value = null }
    fun nearbyBack() { _nearby.update { it?.copy(category = null, hits = emptyList()) } }
    fun pickNearbyCategory(cat: app.caro.core.places.PoiCategory) {
        _nearby.update { it?.copy(category = cat, loading = true, hits = emptyList()) }
        viewModelScope.launch {
            val d = drive.value
            val route = d.route?.route
            val along = d.nav?.distanceAlongM
            val here = (d.lastFix ?: _location.value)?.position
            val all = pois.value
            val (hits, onRoute) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val ahead = if (d.mode == DriveMode.NAVIGATING && route != null && along != null)
                    app.caro.core.places.Pois.ahead(route.line, along, all, cat) else emptyList()
                if (ahead.isNotEmpty()) ahead to true
                else (here?.let { app.caro.core.places.Pois.near(it, all, cat) } ?: emptyList()) to false
            }
            _nearby.update { if (it?.category == cat) it.copy(hits = hits, loading = false, onRoute = onRoute) else it }
        }
    }
    fun skipStop() { viewModelScope.launch { c.navigation.skipStop()?.let { _toast.value = it } } }

    fun pickNearby(h: app.caro.core.places.PoiHit) {
        _nearby.value = null
        val name = (PoiLook.brandName(h.poi.brand) ?: h.poi.brandName.ifBlank { null })?.let { b -> if (h.poi.name.isBlank() || h.poi.name == b) b else h.poi.name } ?: h.poi.name.ifBlank { h.poi.category.label }
        if (drive.value.mode == DriveMode.NAVIGATING) {
            _toast.value = "Adding $name…"
            val icon = when (h.poi.category) {
                app.caro.core.places.PoiCategory.FUEL -> "⛽"; app.caro.core.places.PoiCategory.EV -> "🔌"; app.caro.core.places.PoiCategory.FOOD -> "🍔"
                app.caro.core.places.PoiCategory.COFFEE -> "☕"; app.caro.core.places.PoiCategory.MART -> "🛒"; app.caro.core.places.PoiCategory.MOSQUE -> "🕌"
                app.caro.core.places.PoiCategory.REST -> "🅿"
            }
            viewModelScope.launch { _toast.value = c.navigation.insertStop(h.poi.position, name, icon) ?: "Stop added: $name. Then on to your destination." }
        } else choose(Destination(name, h.poi.category.label, h.poi.position))
    }
    fun nearbyOther() { _nearby.value = null; if (drive.value.mode == DriveMode.NAVIGATING) addStopWhileDriving() else go(Screen.SEARCH) }
    fun beginReport() {
        val nav = c.navigation.reportPosition()
        val at = nav?.first ?: _location.value?.position
        if (at == null) { _toast.value = "Waiting for GPS, try again in a moment"; return }
        _reportAt.value = at to (nav?.second?.bearingDeg ?: _location.value?.bearingDeg)
        app.caro.engine.CrashLog.note("report started")
    }
    fun cancelReport() { _reportAt.value = null }
    fun sendReport(kind: app.caro.core.score.ReportKind) {
        val (at, heading) = _reportAt.value ?: return
        _reportAt.value = null
        val speed = (c.navigation.ui.value.lastFix ?: _location.value)?.speedMps?.let { it * 3.6 }
        viewModelScope.launch {
            val ok = c.roadReports.send(driverHash(c.settings.ensureDriverId()), kind, at, heading, speed)
            _toast.value = if (ok) "${kind.label} reported. Thanks, other drivers will see it." else "${kind.label} saved on your map (couldn't send: no signal or not set up)"
            app.caro.engine.CrashLog.note("report sent ${kind.name} ok=$ok")
        }
    }
    /** Reports near you on the map while not driving (refreshed when the map opens and every 3 minutes). */
    fun refreshNearbyReports() = viewModelScope.launch {
        val p = _location.value?.position ?: return@launch
        runCatching { c.roadReports.reports(p.lat - 0.15, p.lon - 0.15, p.lat + 0.15, p.lon + 0.15) }
    }

    // ---------- emergency button ----------

    /** Seconds left before an emergency share goes out (null = no countdown). */
    private val _sosCountdown = MutableStateFlow<Int?>(null); val sosCountdown = _sosCountdown.asStateFlow()
    val sosActive = EmergencyService.active
    val sosStatus = EmergencyService.status
    private var sosJob: kotlinx.coroutines.Job? = null

    /** Press SOS: 5-second countdown (tap Cancel if it was a mistake), then share. */
    fun pressSos() {
        if (sosJob?.isActive == true || sosActive.value) return
        sosJob = viewModelScope.launch {
            val sos = c.settings.current().sos
            if (!sos.anyReady) { _toast.value = "Set up the emergency contact first: Settings > Emergency button"; go(Screen.SETTINGS); return@launch }
            for (i in 5 downTo 1) { _sosCountdown.value = i; kotlinx.coroutines.delay(1000) }
            _sosCountdown.value = null
            sosNow()
        }
    }
    fun cancelSos() { sosJob?.cancel(); _sosCountdown.value = null }
    private suspend fun sosNow() {
        val ctx = getApplication<Application>()
        val sos = c.settings.current().sos
        app.caro.location.EmergencyService.start(ctx)
        val fix = c.navigation.ui.value.lastFix ?: _location.value
        // WhatsApp must be opened from the screen (it never lets an app send by itself): message ready, you tap Send.
        if (sos.whatsappReady && fix != null) app.caro.location.EmergencyService.openWhatsApp(ctx, fix, sos)
        _toast.value = if (sos.telegramReady) "Emergency location sent to Telegram; live updates for ${sos.minutes} min" else "WhatsApp opened with your location: tap Send"
    }
    fun stopSos() = app.caro.location.EmergencyService.stop(getApplication())

    fun setSos(v: app.caro.data.SosSettings) = viewModelScope.launch { c.settings.setSos(v) }
    /** After you message your bot (or add it to a group), finds the chat to send to. */
    fun findTelegramChats(token: String, onFound: (List<Pair<String, String>>) -> Unit) = viewModelScope.launch {
        runCatching { app.caro.net.Telegram(token.trim()).findChats() }
            .onSuccess { if (it.isEmpty()) _toast.value = "No chats yet: open your bot in Telegram, press Start or send it any message, then try again" else onFound(it) }
            .onFailure { _toast.value = "Telegram: ${it.message?.take(80)} (check the bot token)" }
    }
    fun testTelegram(s: app.caro.data.SosSettings) = viewModelScope.launch {
        runCatching { app.caro.net.Telegram(s.telegramToken).sendText(s.telegramChatId, "CARO test: emergency messages will arrive here.") }
            .onSuccess { _toast.value = "Test message sent to Telegram" }.onFailure { _toast.value = "Telegram: ${it.message?.take(80)}" }
    }

    fun endDrive() { c.navigation.finish(); startBrowsingLocation(); _toast.value = "Trip saved. CARO will learn from it shortly." }

    // ---------- favourites ----------

    fun saveFavorite(f: FavoritePlace) = viewModelScope.launch { c.db.places().upsertFavorite(f) }
    fun deleteFavorite(id: Long) = viewModelScope.launch { c.db.places().deleteFavorite(id) }

    // ---------- history ----------

    fun refreshOutcomes() = viewModelScope.launch {
        _outcomes.value = OutcomeStats.summarise(c.db.journeys().outcomes().map { JourneyOutcome(it.predictedS!!, it.actualS!!, it.p10S ?: 0.0, it.p90S ?: Double.MAX_VALUE) })
    }

    fun forgetTrip(id: String) = viewModelScope.launch {
        _toast.value = runCatching { c.learning.forget(id) }.getOrElse { "Couldn't remove the trip: ${it.message?.take(60)}" }
        refreshOutcomes()
    }

    fun processNow() = viewModelScope.launch {
        runCatching { c.learning.processPending(); c.learning.sync() }
            .onSuccess { _toast.value = "Learning is up to date" }.onFailure { _toast.value = "Will retry when online: ${it.message?.take(50)}" }
        refreshOutcomes()
    }

    // ---------- settings ----------

    fun setConsent(v: Boolean) = viewModelScope.launch { c.settings.setConsent(v); c.settings.ensureDriverId() }
    fun setShare(v: Boolean) = viewModelScope.launch { c.settings.setShare(v) }
    fun setVoice(v: Boolean) = viewModelScope.launch { c.settings.setVoice(v) }
    fun setDisplay(orientation: String, pipAuto: Boolean) = viewModelScope.launch { c.settings.setDisplay(orientation, pipAuto) }
    val placesStatus get() = c.places.status
    fun setPlaces(on: Boolean, wifiOnly: Boolean, months: Int) = viewModelScope.launch {
        c.settings.setPlaces(on, wifiOnly, months)
        val ctx = getApplication<android.app.Application>()
        if (on) app.caro.engine.PlacesWorker.schedule(ctx, wifiOnly, months)
        else { app.caro.engine.PlacesWorker.cancel(ctx); c.places.delete() }
    }
    fun updatePlacesNow() = viewModelScope.launch { c.places.update(force = false) }
    fun setWhatIf(on: Boolean, kmh: Int) = viewModelScope.launch { c.settings.setWhatIf(on, kmh) }
    fun setTheme(v: String) = viewModelScope.launch { c.settings.setTheme(v) }
    fun setCar(shape: String, colour: Int) = viewModelScope.launch { c.settings.setCar(shape, colour) }
    fun setAlerts(b: Boolean, t: Boolean, l: Boolean) = viewModelScope.launch { c.settings.setAlerts(b, t, l) }
    fun setWeekend(w: WeekendRule) = viewModelScope.launch { c.settings.setWeekend(w) }
    fun addHoliday(d: LocalDate) = viewModelScope.launch { c.settings.setHolidays(c.settings.current().holidays + d) }
    fun removeHoliday(d: LocalDate) = viewModelScope.launch { c.settings.setHolidays(c.settings.current().holidays - d) }
    fun setCalibrationEnabled(on: Boolean) = viewModelScope.launch { c.settings.setCalibration(c.settings.current().calibration.copy(enabled = on)) }
    fun resetCalibration() = viewModelScope.launch { c.settings.setCalibration(DriverCalibration()); _toast.value = "Driving-style calibration reset" }
    fun saveServer(osrm: String, photon: String, weather: String, tiles: String, sbUrl: String, sbKey: String) =
        viewModelScope.launch { c.settings.setServer(osrm, photon, weather, tiles, sbUrl, sbKey); _toast.value = "Server settings saved" }

    fun deleteAllData() = viewModelScope.launch {
        c.db.journeys().deleteAllFixes(); c.db.journeys().deleteAllCandidates(); c.db.journeys().deleteAllJourneys()
        c.db.learning().deleteTraversals(); c.db.learning().deleteLocalStats(); c.db.learning().deleteShortcuts()
        c.db.places().clearRecents()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { c.pois.forgetLightWaits() }
        c.settings.setCalibration(DriverCalibration()); c.settings.resetDriverId()
        _toast.value = "All trips, GPS history and learned data deleted on this phone. Your ID was reset."
    }

    /** Spreadsheet export of segment intelligence (CSV opens in Excel / Google Sheets). */
    fun exportCsv() = viewModelScope.launch {
        val metas = c.db.learning().allMeta().associateBy { it.segmentId }
        val stats = c.db.learning().allStats()
        val trav = stats.map { it.segmentId }.distinct().chunked(500).flatMap { c.db.learning().recentOn(it, 0) }.groupBy { it.segmentId }
        val sb = StringBuilder("segment_id,road_name,length_m,day,slot_start,condition,source,expected_s,spread_log,weight,trips,drivers,outliers,road_type_s,last_observed_s,last_plausibility,last_independent_drivers,updated\n")
        val days = listOf("", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun", "Holiday")
        for (s in stats.sortedWith(compareBy({ it.segmentId }, { it.dayKey }, { it.bucket }))) {
            val m = metas[s.segmentId]; val last = trav[s.segmentId]?.maxByOrNull { it.entryMs }
            val slot = "%02d:%02d".format(s.bucket / 4, (s.bucket % 4) * 15)
            val spread = if (s.weight > 1) Math.sqrt(s.m2Log / s.weight) else Double.NaN
            sb.append(listOf(s.segmentId, "\"${m?.roadName.orEmpty().replace("\"", "'")}\"", "%.0f".format(m?.lengthM ?: 0.0), days[s.dayKey], slot, s.condition, s.origin,
                "%.1f".format(Math.exp(s.meanLog)), "%.3f".format(spread), "%.2f".format(s.weight), s.journeys, s.drivers, s.outliers,
                "%.1f".format(m?.baseS ?: 0.0), last?.let { "%.1f".format(it.observedS) } ?: "", last?.plausibility ?: "", last?.independentDrivers ?: "",
                java.time.Instant.ofEpochMilli(s.updatedMs)).joinToString(",")).append('\n')
        }
        val dir = File(getApplication<Application>().cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "caro-segments-${LocalDate.now()}.csv").apply { writeText(sb.toString()) }
        val uri = FileProvider.getUriForFile(getApplication(), "${getApplication<Application>().packageName}.files", f)
        val send = Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        getApplication<Application>().startActivity(Intent.createChooser(send, "Export segment data").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override fun onCleared() { browsing.stop() }
}
