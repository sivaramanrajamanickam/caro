package app.caro.ui

import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.EventNote
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.caro.core.geo.LatLng
import app.caro.core.score.PersonalPrefs
import app.caro.core.score.RouteMode
import app.caro.engine.DriveMode

@Composable
fun HomeScreen(vm: MainViewModel) {
    val settings by vm.settings.collectAsState()
    val online by vm.c.network.online.collectAsState()
    val plan by vm.plan.collectAsState()
    val drive by vm.drive.collectAsState()
    val loc by vm.location.collectAsState()
    val favorites by vm.favorites.collectAsState()
    var map by remember { mutableStateOf<CaroMapController?>(null) }
    var following by remember { mutableStateOf(true) }
    var viewMode by remember { mutableStateOf(ViewMode.DRIVE_3D) }     // used while driving
    var browseView by remember { mutableStateOf<ViewMode?>(null) }     // null = free map while browsing
    val inPip by app.caro.MainActivity.inPip.collectAsState()
    val reportAt by vm.reportAt.collectAsState()
    val liveReports by vm.liveReports.collectAsState()
    val nearby by vm.nearby.collectAsState()
    val pois by vm.pois.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var centredOnce by remember { mutableStateOf(false) }
    val styleUrl = settings?.server?.tileStyleUrl ?: app.caro.data.ServerConfig.DEFAULT_TILES

    Box(Modifier.fillMaxSize()) {
        CaroMap(styleUrl, Modifier.fillMaxSize(),
            onReady = { c -> map = c; c.enableCar(); c.onTrackingDismissed = { following = false }
                vm.c.navigation.levelProbe = { s, w, n, e -> c.roadPieces(s, w, n, e) } },
            onLongPress = { p -> if (drive.mode == DriveMode.IDLE) vm.chooseOnMap(p) },
            onTap = { c, pt -> if (plan.result != null) c.routeAt(pt)?.let { vm.select(it) } })

        LaunchedEffect(map, settings?.carShape, settings?.carColour, settings?.vehicle) {
            val st = settings ?: return@LaunchedEffect
            map?.setCar(if (st.motorcycle) CarShape.MOTORCYCLE else CarShape.of(st.carShape).takeIf { it != CarShape.MOTORCYCLE } ?: CarShape.SEDAN, st.carColour)
        }
        // ---- keep the map in sync with state ----
        LaunchedEffect(map, loc, drive.nav, drive.lastFix) {
            val m = map ?: return@LaunchedEffect
            val nav = drive.nav
            when {
                nav != null -> m.updateCar(nav.snapped, nav.bearingDeg, drive.lastFix)
                drive.lastFix != null -> m.updateCar(drive.lastFix!!.position, drive.lastFix!!.bearingDeg, drive.lastFix)
                loc != null -> m.updateCar(loc!!.position, loc!!.bearingDeg, loc)
            }
            if (!centredOnce && loc != null && drive.mode == DriveMode.IDLE && plan.stops.isEmpty()) { m.moveTo(loc!!.position, 15.0); centredOnce = true }
        }
        LaunchedEffect(map, plan.result, plan.selected, plan.legIndex) {
            val m = map ?: return@LaunchedEffect
            if (drive.mode != DriveMode.IDLE) return@LaunchedEffect
            val r = plan.result
            m.showRoutes(r?.ranked.orEmpty(), plan.selected)
            m.showDestination(plan.orderedStops.getOrNull(plan.legIndex)?.position ?: plan.destination?.position)
            if (r != null && r.ranked.isNotEmpty()) m.fit(r.ranked.flatMap { listOf(it.evaluation.route.geometry.first(), it.evaluation.route.geometry.last()) } +
                r.ranked.flatMap { it.evaluation.route.geometry.filterIndexed { i, _ -> i % 25 == 0 } }, 1300)
            else if (r == null) plan.destination?.let { m.moveTo(it.position, 14.0) }
        }
        LaunchedEffect(map, inPip) { map?.compact = inPip }
        LaunchedEffect(map, drive.mode, drive.route) {
            val m = map ?: return@LaunchedEffect
            when (drive.mode) {
                DriveMode.NAVIGATING -> { m.showActive(drive.route); m.showDestination(drive.route?.route?.geometry?.last()); m.follow(viewMode); following = true }
                DriveMode.RECORDING -> { m.showActive(null); m.showDestination(null); m.follow(viewMode); following = true }
                DriveMode.IDLE -> { m.showActive(null); m.showTrail(emptyList()) }
            }
        }

        LaunchedEffect(map, liveReports) { map?.showReports(liveReports) }
        LaunchedEffect(map, pois) { map?.showPois(pois) }
        LaunchedEffect(map, nearby?.hits) {
            val m = map ?: return@LaunchedEffect
            val hits = nearby?.hits.orEmpty()
            m.showPoiHits(hits)
            // Not driving: show where they are.
            if (hits.isNotEmpty() && drive.mode == DriveMode.IDLE) m.fit(hits.map { it.poi.position } + listOfNotNull(loc?.position), 900)
        }
        val nearbyPanel: @Composable () -> Unit = {
            nearby?.let { n ->
                NearbyPanel(n.category, n.hits, n.loading, n.onRoute, pois.isNotEmpty(), onCategory = vm::pickNearbyCategory, onPick = vm::pickNearby,
                    onBack = vm::nearbyBack, onOther = vm::nearbyOther, onClose = vm::closeNearby)
            }
        }
        LaunchedEffect(loc != null, drive.mode) {
            while (loc != null && drive.mode == DriveMode.IDLE) { vm.refreshNearbyReports(); kotlinx.coroutines.delay(180_000) }
        }

        if (drive.mode != DriveMode.IDLE) {
            NavOverlay(drive, following, viewMode,
                onToggleView = { viewMode = viewMode.next(); map?.follow(viewMode); following = true },
                onRecenter = { map?.follow(viewMode); following = true },
                onEnd = vm::endDrive, onAccept = { vm.c.navigation.acceptSuggestion() }, onDecline = { vm.c.navigation.declineSuggestion() },
                inPip = inPip, onPip = (ctx as? app.caro.MainActivity)?.let { a -> { a.enterPip() } }, onSkipStop = vm::skipStop, onReport = vm::beginReport, sos = { SosButton(vm) },
                online = online, onNearby = vm::openNearby)
            if (!inPip) Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 120.dp).panelWidth()) { SosBanner(vm) }
            if (reportAt != null && !inPip) Box(Modifier.align(Alignment.BottomCenter).panelWidth().navigationBarsPadding()) {
                ReportPanel(onPick = vm::sendReport, onClose = vm::cancelReport)
            }
            if (nearby != null && reportAt == null && !inPip) Box(Modifier.align(Alignment.BottomCenter).panelWidth().navigationBarsPadding()) { nearbyPanel() }
            return@Box
        }

        // ---- idle: search bar, favourites, buttons, route sheet ----
        Column(Modifier.statusBarsPadding().padding(12.dp).panelWidth()) {
            Surface(shape = RoundedCornerShape(28.dp), shadowElevation = 6.dp, modifier = Modifier.fillMaxWidth().clickable { vm.addingStop = false; vm.go(Screen.SEARCH) }) {
                Row(Modifier.padding(start = 18.dp, end = 6.dp).height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text("Where to?", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    IconButton(onClick = { vm.go(Screen.HISTORY) }) { Icon(Icons.Filled.Insights, "Trips and learning") }
                    IconButton(onClick = { vm.go(Screen.SETTINGS) }) { Icon(Icons.Filled.Settings, "Settings") }
                }
            }
            val trips by vm.trips.collectAsState()
            var showTrips by remember { mutableStateOf(false) }
            if (plan.stops.isEmpty() && trips.isNotEmpty()) Surface(shape = RoundedCornerShape(20.dp), shadowElevation = 3.dp,
                modifier = Modifier.padding(top = 10.dp).clickable { showTrips = true }) {
                Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.EventNote, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp)); Spacer(Modifier.width(6.dp))
                    Text("My trips (${trips.size})", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                    trips.firstOrNull { (it.leaveAtMs ?: 0) > System.currentTimeMillis() }?.let { t ->
                        Text(" · next ${java.text.SimpleDateFormat("EEE h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(t.leaveAtMs!!))}",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            if (showTrips) TripsDialog(trips, onOpen = { showTrips = false; vm.openTrip(it) }, onDelete = vm::deleteTrip, onClose = { showTrips = false })
            if (plan.stops.isEmpty() && favorites.isNotEmpty()) LazyRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 2.dp)) {
                items(favorites, key = { it.id }) { f ->
                    val pi = PlaceIcons.of(f.icon)
                    Surface(shape = RoundedCornerShape(20.dp), shadowElevation = 3.dp, modifier = Modifier.clickable { vm.choose(Destination(f.label, f.address, LatLng(f.lat, f.lon))) }) {
                        Row(Modifier.padding(start = 6.dp, end = 14.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            PlaceBadge(pi, 28); Spacer(Modifier.width(6.dp))
                            Text(f.label, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }

        Column(Modifier.align(if (plan.stops.isEmpty()) Alignment.BottomCenter else Alignment.BottomStart).then(if (plan.stops.isEmpty()) Modifier.fillMaxWidth() else Modifier.panelWidth())) {
            if (plan.stops.isEmpty() && settings?.askStructures != false) StructureQuestionCard(vm)
            if (plan.stops.isEmpty()) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalAlignment = Alignment.Bottom) {
                    ExtendedFloatingActionButton(onClick = vm::startRecording, icon = { Icon(Icons.Filled.FiberManualRecord, null, tint = Color(0xFFE53935)) },
                        text = { Text("Record drive") }, containerColor = MaterialTheme.colorScheme.surface)
                    Spacer(Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Preview the driving view without starting navigation: tap cycles 3D / 2D heading-up / north-up / free map.
                        SosButton(vm)
                        MapButton(Icons.Filled.Campaign, "Report", "Report something on the road", vm::beginReport, tint = Color(0xFFE5462E))
                        MapButton(Icons.Filled.LocalGasStation, "Nearby", "Petrol, food, coffee, mosques nearby", vm::openNearby, tint = Color(0xFFF57C00))
                        MapButton(browseView?.icon() ?: FreeMapIcon, browseView?.word() ?: "Free", "Map view, tap to change", {
                            browseView = when (browseView) { null -> ViewMode.DRIVE_3D; ViewMode.NORTH_UP -> null; else -> browseView!!.next() }
                            val v = browseView
                            if (v == null) { map?.stopFollowing(); loc?.let { map?.moveTo(it.position, 15.0) } } else { map?.follow(v); following = true }
                        })
                        FloatingActionButton(onClick = { loc?.let { map?.moveTo(it.position, 16.0) }; browseView = null }, containerColor = MaterialTheme.colorScheme.surface) {
                            Icon(Icons.Filled.MyLocation, "My location", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            } else {
                RouteSheet(vm, plan, settings?.mode ?: RouteMode.FASTEST, settings?.prefs ?: PersonalPrefs(), onClose = vm::clearPlan)
            }
        }
        if (reportAt != null) Box(Modifier.align(Alignment.BottomCenter).panelWidth().navigationBarsPadding()) {
            ReportPanel(onPick = vm::sendReport, onClose = vm::cancelReport)
        }
        if (nearby != null && reportAt == null) Box(Modifier.align(Alignment.BottomCenter).panelWidth().navigationBarsPadding()) { nearbyPanel() }
        Box(Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 70.dp).panelWidth()) { SosBanner(vm) }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
/** Optional, after a trip: "was that a flyover?" Fades away by itself after a minute. */
@Composable
private fun StructureQuestionCard(vm: MainViewModel) {
    val qs by vm.structureQuestions.collectAsState()
    val q = qs.firstOrNull()
    var visible by remember { mutableStateOf(false) }
    var leftMs by remember { mutableStateOf(60_000L) }
    LaunchedEffect(q != null) {
        if (q == null) return@LaunchedEffect
        visible = true; leftMs = 60_000L
        while (leftMs > 0) { kotlinx.coroutines.delay(250); leftMs -= 250 }
        visible = false; kotlinx.coroutines.delay(800); vm.skipStructureQuestions()
    }
    androidx.compose.animation.AnimatedVisibility(visible && q != null, enter = androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(800))) {
        val cur = q ?: return@AnimatedVisibility
        val where = cur.roadName.ifBlank { "the last junction" }
        val way = when (cur.side) { "left" -> "the left branch"; "right" -> "the right branch"; else -> "the road straight on" }
        Surface(shape = RoundedCornerShape(20.dp), shadowElevation = 10.dp, modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Quick question (optional)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                    IconButton(onClick = { visible = false; vm.skipStructureQuestions() }) { Icon(Icons.Filled.Close, "Not now") }
                }
                Text("On $where you took $way. Was it a flyover?", style = MaterialTheme.typography.bodyMedium)
                Text("The map doesn't show one there, so your answer helps every CARO driver.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.FilledTonalButton(onClick = { vm.answerStructure(cur, 1) }) { Text("Yes, went up") }
                    androidx.compose.material3.FilledTonalButton(onClick = { vm.answerStructure(cur, 0) }) { Text("No, stayed below") }
                    androidx.compose.material3.OutlinedButton(onClick = { vm.answerStructure(cur, -1) }) { Text("Underpass") }
                    androidx.compose.material3.OutlinedButton(onClick = { vm.answerStructure(cur, app.caro.core.nav.StructureRecord.NONE) }) { Text("No flyover here") }
                    androidx.compose.material3.TextButton(onClick = { vm.answerStructure(cur, null) }) { Text("Not sure") }
                }
                androidx.compose.material3.LinearProgressIndicator(progress = { leftMs / 60_000f }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp).height(2.dp))
            }
        }
    }
}


/** Saved trips: tap one to plan it from where you are now, then Start. */
@Composable
private fun TripsDialog(trips: List<app.caro.engine.TripPlan>, onOpen: (Long) -> Unit, onDelete: (Long) -> Unit, onClose: () -> Unit) {
    androidx.compose.material3.AlertDialog(onDismissRequest = onClose,
        title = { Text("My trips") },
        text = {
            androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(trips, key = { it.id }) { t ->
                    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth().clickable { onOpen(t.id) }) {
                        Row(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(t.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(t.stops.joinToString(" → ") { it.name }, style = MaterialTheme.typography.labelSmall, maxLines = 2,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                t.leaveAtMs?.let { Text("Leave " + java.text.SimpleDateFormat("EEE d MMM, h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(it)),
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary) }
                            }
                            IconButton(onClick = { onDelete(t.id) }) { Icon(Icons.Filled.Delete, "Delete trip") }
                        }
                    }
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(onClick = onClose) { Text("Close") } })
}
