package app.caro.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PointF
import android.location.Location
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import app.caro.core.geo.LatLng
import app.caro.core.nav.Fix
import app.caro.core.predict.CongestionLevel
import app.caro.core.score.RankedRoute
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLngBounds
import org.maplibre.android.location.LocationComponentActivationOptions
import org.maplibre.android.location.LocationComponentOptions
import org.maplibre.android.location.OnCameraTrackingChangedListener
import org.maplibre.android.location.modes.CameraMode
import org.maplibre.android.location.modes.RenderMode
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import org.maplibre.android.geometry.LatLng as MLatLng

fun reportColorHex(k: app.caro.core.score.ReportKind): String = when (k) {
    app.caro.core.score.ReportKind.JAM -> "#F28705"
    app.caro.core.score.ReportKind.ACCIDENT -> "#E5462E"
    app.caro.core.score.ReportKind.FLOOD -> "#1E88E5"
    app.caro.core.score.ReportKind.POLICE -> "#283593"
    app.caro.core.score.ReportKind.SPEEDCAM -> "#8E24AA"
    app.caro.core.score.ReportKind.HAZARD -> "#F9A825"
}

fun congestionColor(c: CongestionLevel): String = when (c) {
    CongestionLevel.FREE -> "#1E7BFF"
    CongestionLevel.SLIGHT -> "#F2B705"
    CongestionLevel.MODERATE -> "#F28705"
    CongestionLevel.HEAVY -> "#E5462E"
    CongestionLevel.SEVERE -> "#9C1C1C"
    CongestionLevel.UNKNOWN -> "#1E7BFF"
}

/** How the camera follows the car. */
enum class ViewMode(val label: String) {
    DRIVE_3D("3D"),        // tilted, facing the direction of travel, car low on screen: the "driving" view
    HEADING_UP("2D"),      // flat, map turns with you
    NORTH_UP("N");         // flat, north always up
    fun next() = entries[(ordinal + 1) % entries.size]
}

/** Thin wrapper over MapLibre: route lines coloured by predicted traffic, a car puck, a destination pin. */
class CaroMapController(private val map: MapLibreMap, private val style: Style, private val view: MapView) {
    var onTrackingDismissed: () -> Unit = {}
    private var following = false
    private var viewMode = ViewMode.NORTH_UP
    private var lastBearing = 0.0

    init {
        style.addSource(GeoJsonSource(SRC_ALT))
        style.addSource(GeoJsonSource(SRC_SEL))
        style.addSource(GeoJsonSource(SRC_DEST))
        style.addSource(GeoJsonSource(SRC_TRAIL))
        style.addSource(GeoJsonSource(SRC_REPORTS))
        style.addSource(GeoJsonSource(SRC_POIS))
        style.addSource(GeoJsonSource(SRC_POI_HITS))
        val density = view.resources.displayMetrics.density
        app.caro.core.places.PoiCategory.entries.forEach { c -> runCatching { style.addImage("poi-${c.code}", PoiLook.bitmap(c, density)) } }
        // Places (petrol, food, mosques...): a brand-coloured dot with an icon, once zoomed in to street level.
        style.addLayer(CircleLayer("pois-bg", SRC_POIS).withProperties(PropertyFactory.circleRadius(11f), PropertyFactory.circleColor(Expression.get("c")),
            PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(1.5f)).apply { minZoom = 14f })
        style.addLayer(org.maplibre.android.style.layers.SymbolLayer("pois-icon", SRC_POIS).withProperties(
            PropertyFactory.iconImage(Expression.get("i")), PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true)).apply { minZoom = 14f })
        style.addLayer(LineLayer("alt-casing", SRC_ALT).withProperties(
            PropertyFactory.lineColor("#7A8AA6"), PropertyFactory.lineWidth(9f), PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
        style.addLayer(LineLayer(LAYER_ALT, SRC_ALT).withProperties(
            PropertyFactory.lineColor("#B7C6E3"), PropertyFactory.lineWidth(6f), PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
        style.addLayer(LineLayer("trail", SRC_TRAIL).withProperties(
            PropertyFactory.lineColor("#8E44AD"), PropertyFactory.lineWidth(4f), PropertyFactory.lineDasharray(arrayOf(1.5f, 1.2f))))
        style.addLayer(LineLayer("sel-casing", SRC_SEL).withProperties(
            PropertyFactory.lineColor("#0B3FA8"), PropertyFactory.lineWidth(11f), PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
        style.addLayer(LineLayer("sel-line", SRC_SEL).withProperties(
            PropertyFactory.lineColor(Expression.get("c")), PropertyFactory.lineWidth(7f), PropertyFactory.lineCap(Property.LINE_CAP_ROUND), PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND)))
        style.addLayer(CircleLayer("dest-halo", SRC_DEST).withProperties(PropertyFactory.circleRadius(14f), PropertyFactory.circleColor("#33E5462E")))
        style.addLayer(CircleLayer("dest", SRC_DEST).withProperties(PropertyFactory.circleRadius(8f), PropertyFactory.circleColor("#E5462E"),
            PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f)))
        // Drivers' reports: a coloured dot per report (colour = kind, bigger when more drivers reported it).
        style.addLayer(CircleLayer("reports-halo", SRC_REPORTS).withProperties(PropertyFactory.circleRadius(Expression.get("r")),
            PropertyFactory.circleColor(Expression.get("c")), PropertyFactory.circleOpacity(0.25f)))
        style.addLayer(CircleLayer("reports", SRC_REPORTS).withProperties(PropertyFactory.circleRadius(7f), PropertyFactory.circleColor(Expression.get("c")),
            PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(2.5f)))
        // The places listed by the Nearby button: bigger, at every zoom, the first one with a halo.
        style.addLayer(CircleLayer("poi-hits-halo", SRC_POI_HITS).withProperties(PropertyFactory.circleRadius(Expression.get("r")),
            PropertyFactory.circleColor(Expression.get("c")), PropertyFactory.circleOpacity(0.25f)))
        style.addLayer(CircleLayer("poi-hits", SRC_POI_HITS).withProperties(PropertyFactory.circleRadius(13f), PropertyFactory.circleColor(Expression.get("c")),
            PropertyFactory.circleStrokeColor("#FFFFFF"), PropertyFactory.circleStrokeWidth(3f)))
        style.addLayer(org.maplibre.android.style.layers.SymbolLayer("poi-hits-icon", SRC_POI_HITS).withProperties(
            PropertyFactory.iconImage(Expression.get("i")), PropertyFactory.iconAllowOverlap(true), PropertyFactory.iconIgnorePlacement(true)))
        map.uiSettings.isCompassEnabled = true
        map.uiSettings.setCompassMargins(0, 380, 24, 0)
        map.uiSettings.isAttributionEnabled = true
        map.uiSettings.isLogoEnabled = false
        // A finger drag on the map stops following (a "re-centre" button brings it back).
        map.addOnMoveListener(object : MapLibreMap.OnMoveListener {
            override fun onMoveBegin(detector: org.maplibre.android.gestures.MoveGestureDetector) {
                if (following) { following = false; onTrackingDismissed() }
            }
            override fun onMove(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
            override fun onMoveEnd(detector: org.maplibre.android.gestures.MoveGestureDetector) {}
        })
    }

    @SuppressLint("MissingPermission")
    fun enableCar() {
        runCatching {
            val lc = map.locationComponent
            if (!lc.isLocationComponentActivated) {
                lc.activateLocationComponent(LocationComponentActivationOptions.builder(view.context, style)
                    .useDefaultLocationEngine(false)
                    .locationComponentOptions(carOptions())
                    .build())
                lc.addOnCameraTrackingChangedListener(object : OnCameraTrackingChangedListener {
                    override fun onCameraTrackingDismissed() { following = false; onTrackingDismissed() }
                    override fun onCameraTrackingChanged(currentMode: Int) {}
                })
            }
            lc.isLocationComponentEnabled = true
            if (carShape != CarShape.DOT) lc.renderMode = RenderMode.GPS
        }
    }

    private var carShape = CarShape.SEDAN
    private var carColour = 0xFFF4F5F7.toInt()

    /** The car drawn on the map: a top-down car in the driver's choice of shape and colour, or the classic blue dot. */
    fun setCar(shape: CarShape, colour: Int) {
        if (shape == carShape && colour == carColour) return
        carShape = shape; carColour = colour
        runCatching {
            val lc = map.locationComponent
            if (lc.isLocationComponentActivated) {
                lc.applyStyle(carOptions())
                lc.renderMode = if (shape == CarShape.DOT) RenderMode.NORMAL else RenderMode.GPS
            }
        }
    }

    private fun carOptions(): LocationComponentOptions {
        val b = LocationComponentOptions.builder(view.context).accuracyAlpha(0.15f)
        if (carShape == CarShape.DOT) {
            return b.foregroundTintColor(Color.parseColor("#1565F0")).bearingTintColor(Color.parseColor("#1565F0")).build()
        }
        val name = "caro-car-${carShape.name}-${carColour}"
        if (style.getImage(name) == null) style.addImage(name, CarIcon.bitmap(carShape, carColour, view.resources.displayMetrics.density))
        return b.gpsName(name).foregroundName(name).foregroundStaleName(name)
            .minZoomIconScale(0.55f).maxZoomIconScale(1.0f).build()
    }

    /** Moves the car puck. During navigation the position is the GPS fix snapped onto the route. */
    private val smoother = app.caro.core.nav.PuckSmoother()

    fun updateCar(target: LatLng, bearing: Double?, fix: Fix?) {
        val position = smoother.next(target, bearing, fix?.speedMps)   // never slides backwards while driving
        runCatching {
            val l = Location("caro").apply {
                latitude = position.lat; longitude = position.lon; time = fix?.timeMs ?: System.currentTimeMillis()
                bearing?.let { this.bearing = it.toFloat() }
                fix?.speedMps?.let { speed = it.toFloat() }
                accuracy = (fix?.accuracyM ?: 10.0).toFloat()
            }
            map.locationComponent.forceLocationUpdate(l)
        }
        // Only trust GPS heading when actually moving; otherwise keep the last one (no spinning at traffic lights).
        if (bearing != null && (fix?.speedMps ?: 3.0) > 1.5) lastBearing = bearing
        lastPosition = position
        if (following) runCatching { moveCamera(position, lastBearing, 900) }
    }

    /** Starts following the car in the given view. CARO drives the camera itself (smooth, predictable on low-end phones). */
    fun follow(mode: ViewMode) {
        viewMode = mode; following = true
        runCatching { map.locationComponent.cameraMode = CameraMode.NONE; map.locationComponent.renderMode = RenderMode.GPS }
        lastPosition?.let { moveCamera(it, lastBearing, 800) }
    }

    fun stopFollowing() { following = false }

    /**
     * Mini (picture-in-picture) window: flat map, one zoom level out and 15 frames a second. A tilted 3D view loads
     * several times more map tiles, which a small window doesn't need and which used up memory when another app
     * (e.g. YouTube) was playing alongside.
     */
    var compact = false
        set(v) {
            if (field == v) return
            field = v
            runCatching { view.setMaximumFps(if (v) 15 else 60) }
            lastPosition?.let { if (following) runCatching { moveCamera(it, lastBearing, 0) } }
        }

    /** The phone is short of memory: let the map drop the tiles and images it doesn't need right now. */
    fun lowMemory() { runCatching { view.onLowMemory() } }

    private var lastPosition: LatLng? = null

    private fun moveCamera(p: LatLng, bearing: Double, durationMs: Int) {
        val h = view.height.takeIf { it > 0 } ?: 1600
        val w = view.width.takeIf { it > 0 } ?: 900
        val dp = view.resources.displayMetrics.density
        // Sideways (wide screen): the instruction card and trip bar sit on the left and the buttons on the right edge,
        // so put the car in the middle of the free area between them.
        val sideways = w > h && w / dp > 560
        val left = if (sideways) minOf(w * 0.48, 470.0 * dp) + 10 * dp else 0.0
        val right = if (sideways) 84.0 * dp else 0.0
        val b = CameraPosition.Builder().target(MLatLng(p.lat, p.lon))
        if (compact) {
            b.zoom(15.8).tilt(0.0).bearing(bearing).padding(0.0, h * 0.2, 0.0, 0.0)
            map.easeCamera(CameraUpdateFactory.newCameraPosition(b.build()), durationMs)
            return
        }
        when (viewMode) {
            ViewMode.DRIVE_3D -> b.zoom(17.3).tilt(60.0).bearing(bearing).padding(left, h * (if (sideways) 0.30 else 0.42), right, 0.0)
            ViewMode.HEADING_UP -> b.zoom(16.5).tilt(0.0).bearing(bearing).padding(left, h * (if (sideways) 0.15 else 0.25), right, 0.0)
            ViewMode.NORTH_UP -> b.zoom(16.0).tilt(0.0).bearing(0.0).padding(left, 0.0, right, 0.0)
        }
        map.easeCamera(CameraUpdateFactory.newCameraPosition(b.build()), durationMs)
    }

    fun showRoutes(routes: List<RankedRoute>, selected: Int) {
        val alt = routes.mapIndexedNotNull { i, r ->
            if (i == selected) null else Feature.fromGeometry(LineString.fromLngLats(r.evaluation.route.geometry.map { Point.fromLngLat(it.lon, it.lat) }))
                .also { it.addNumberProperty("idx", i) }
        }
        style.getSourceAs<GeoJsonSource>(SRC_ALT)?.setGeoJson(FeatureCollection.fromFeatures(alt))
        val sel = routes.getOrNull(selected)
        style.getSourceAs<GeoJsonSource>(SRC_SEL)?.setGeoJson(FeatureCollection.fromFeatures(sel?.let { segmentFeatures(it) } ?: emptyList()))
    }

    fun showActive(route: app.caro.core.score.RouteEvaluation?) = runCatching {
        style.getSourceAs<GeoJsonSource>(SRC_ALT)?.setGeoJson(FeatureCollection.fromFeatures(emptyList()))
        style.getSourceAs<GeoJsonSource>(SRC_SEL)?.setGeoJson(FeatureCollection.fromFeatures(route?.let { segmentFeatures(it) } ?: emptyList()))
    }

    private fun segmentFeatures(r: RankedRoute) = segmentFeatures(r.evaluation)

    private fun segmentFeatures(e: app.caro.core.score.RouteEvaluation): List<Feature> {
        val g = e.route.geometry
        if (g.size < 2) return emptyList()
        return e.segments.mapNotNull { s ->
            val from = s.segment.startIndex.coerceIn(0, g.size - 1)
            val to = (s.segment.endIndex + 1).coerceIn(from + 1, g.size)
            val pts = g.subList(from, to).map { Point.fromLngLat(it.lon, it.lat) }
            if (pts.isEmpty()) return@mapNotNull null
            Feature.fromGeometry(LineString.fromLngLats(if (pts.size >= 2) pts else listOf(pts.first(), pts.first())))
                .also { it.addStringProperty("c", congestionColor(s.prediction.congestion)) }
        }
    }

    /** Car roads from the loaded vector tiles inside a box, with bridge (+) / tunnel (-) level. */
    fun roadPieces(south: Double, west: Double, north: Double, east: Double): List<app.caro.core.nav.RoadPiece> = runCatching {
        val src = style.sources.filterIsInstance<org.maplibre.android.style.sources.VectorSource>().firstOrNull() ?: return emptyList()
        val roads = setOf("motorway", "trunk", "primary", "secondary", "tertiary", "minor", "service")
        val out = ArrayList<app.caro.core.nav.RoadPiece>()
        for (f in src.querySourceFeatures(arrayOf("transportation"), null)) {
            val cls = if (f.hasProperty("class")) f.getStringProperty("class") else null
            if (cls != null && cls !in roads) continue
            val brunnel = if (f.hasProperty("brunnel")) f.getStringProperty("brunnel") else null
            val layer = if (f.hasProperty("layer")) f.getNumberProperty("layer")?.toInt() else null
            val level = app.caro.core.nav.RoadLevels.levelOf(brunnel, layer)
            val ramp = f.hasProperty("ramp") && (f.getNumberProperty("ramp")?.toInt() ?: 0) == 1
            val lines: List<List<org.maplibre.geojson.Point>> = when (val g = f.geometry()) {
                is org.maplibre.geojson.LineString -> listOf(g.coordinates())
                is org.maplibre.geojson.MultiLineString -> g.coordinates()
                else -> emptyList()
            }
            for (l in lines) {
                if (l.none { it.latitude() in south..north && it.longitude() in west..east }) continue
                out += app.caro.core.nav.RoadPiece(level, l.map { LatLng(it.latitude(), it.longitude()) }, cls.orEmpty(), ramp)
            }
        }
        out
    }.getOrDefault(emptyList())

    fun showReports(reports: List<app.caro.core.score.RoadReport>) = runCatching {
        style.getSourceAs<GeoJsonSource>(SRC_REPORTS)?.setGeoJson(FeatureCollection.fromFeatures(reports.map { r ->
            Feature.fromGeometry(org.maplibre.geojson.Point.fromLngLat(r.position.lon, r.position.lat)).also { f ->
                f.addStringProperty("c", reportColorHex(r.kind)); f.addNumberProperty("r", 12f + 3f * minOf(r.reports, 5))
            }
        }))
    }

    private fun poiFeature(p: app.caro.core.places.Poi) =
        Feature.fromGeometry(Point.fromLngLat(p.position.lon, p.position.lat)).also { f ->
            f.addStringProperty("c", PoiLook.hex(p.category, p.brand)); f.addStringProperty("i", "poi-${p.category.code}")
        }

    /** All places, as small icons when zoomed in. */
    fun showPois(pois: List<app.caro.core.places.Poi>) = runCatching {
        style.getSourceAs<GeoJsonSource>(SRC_POIS)?.setGeoJson(FeatureCollection.fromFeatures(pois.map { poiFeature(it) }))
    }

    /** The places the Nearby panel lists (empty to clear). */
    fun showPoiHits(hits: List<app.caro.core.places.PoiHit>) = runCatching {
        style.getSourceAs<GeoJsonSource>(SRC_POI_HITS)?.setGeoJson(FeatureCollection.fromFeatures(hits.mapIndexed { i, h ->
            poiFeature(h.poi).also { it.addNumberProperty("r", if (i == 0) 24f else 0f) }
        }))
    }

    fun showTrail(points: List<LatLng>) {
        style.getSourceAs<GeoJsonSource>(SRC_TRAIL)?.setGeoJson(
            if (points.size < 2) FeatureCollection.fromFeatures(emptyList())
            else FeatureCollection.fromFeature(Feature.fromGeometry(LineString.fromLngLats(points.map { Point.fromLngLat(it.lon, it.lat) }))))
    }

    fun showDestination(p: LatLng?) {
        style.getSourceAs<GeoJsonSource>(SRC_DEST)?.setGeoJson(
            if (p == null) FeatureCollection.fromFeatures(emptyList()) else FeatureCollection.fromFeature(Feature.fromGeometry(Point.fromLngLat(p.lon, p.lat))))
    }

    fun routeAt(screen: PointF): Int? =
        map.queryRenderedFeatures(screen, LAYER_ALT).firstOrNull()?.getNumberProperty("idx")?.toInt()

    fun fit(points: List<LatLng>, bottomPaddingPx: Int) {
        if (points.size < 2) { points.firstOrNull()?.let { moveTo(it, 15.0) }; return }
        stopFollowing()
        val b = LatLngBounds.Builder().includes(points.map { MLatLng(it.lat, it.lon) }).build()
        map.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder(map.cameraPosition).tilt(0.0).bearing(0.0).padding(0.0, 0.0, 0.0, 0.0).build()))
        map.animateCamera(CameraUpdateFactory.newLatLngBounds(b, 80, 260, 80, bottomPaddingPx), 700)
    }

    fun moveTo(p: LatLng, zoom: Double) {
        following = false
        map.animateCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(MLatLng(p.lat, p.lon)).zoom(zoom).tilt(0.0).bearing(0.0).padding(0.0, 0.0, 0.0, 0.0).build()), 600)
    }

    companion object {
        private const val SRC_ALT = "caro-alt"; private const val SRC_SEL = "caro-sel"; private const val SRC_DEST = "caro-dest"; private const val SRC_TRAIL = "caro-trail"
        private const val SRC_REPORTS = "caro-reports"
        private const val SRC_POIS = "caro-pois"; private const val SRC_POI_HITS = "caro-poi-hits"
        const val LAYER_ALT = "alt-line"
    }
}

@Composable
fun CaroMap(
    styleUrl: String,
    modifier: Modifier = Modifier,
    onReady: (CaroMapController) -> Unit,
    onLongPress: (LatLng) -> Unit,
    onTap: (CaroMapController, PointF) -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val longPress = rememberUpdatedState(onLongPress)
    val tap = rememberUpdatedState(onTap)
    val view = remember {
        MapView(ctx).also { mv ->
            mv.onCreate(null)
            mv.getMapAsync { map ->
                map.setStyle(Style.Builder().fromUri(styleUrl)) { style ->
                    val c = CaroMapController(map, style, mv)
                    map.addOnMapLongClickListener { p -> longPress.value(LatLng(p.latitude, p.longitude)); true }
                    map.addOnMapClickListener { p -> tap.value(c, map.projection.toScreenLocation(p)); false }
                    map.moveCamera(CameraUpdateFactory.newCameraPosition(CameraPosition.Builder().target(MLatLng(3.139, 101.6869)).zoom(11.0).build()))
                    onReady(c)
                }
            }
        }
    }
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> view.onStart()
                Lifecycle.Event.ON_RESUME -> view.onResume()
                Lifecycle.Event.ON_PAUSE -> view.onPause()
                Lifecycle.Event.ON_STOP -> view.onStop()
                else -> {}
            }
        }
        lifecycle.addObserver(obs)
        // Memory warnings from the system (another app playing video, many apps open): free map memory early instead
        // of being killed.
        val mem = object : android.content.ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    app.caro.engine.CrashLog.note("memory low (level $level): map trimmed")
                    runCatching { view.onLowMemory() }
                }
            }
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {}
            @Deprecated("Deprecated in Java") override fun onLowMemory() { runCatching { view.onLowMemory() } }
        }
        ctx.registerComponentCallbacks(mem)
        onDispose { ctx.unregisterComponentCallbacks(mem); lifecycle.removeObserver(obs); view.onDestroy() }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
