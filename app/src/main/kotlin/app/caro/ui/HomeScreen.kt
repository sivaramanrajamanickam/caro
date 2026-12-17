package app.caro.ui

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
    val plan by vm.plan.collectAsState()
    val drive by vm.drive.collectAsState()
    val loc by vm.location.collectAsState()
    val favorites by vm.favorites.collectAsState()
    var map by remember { mutableStateOf<CaroMapController?>(null) }
    var following by remember { mutableStateOf(true) }
    var viewMode by remember { mutableStateOf(ViewMode.DRIVE_3D) }     // used while driving
    var browseView by remember { mutableStateOf<ViewMode?>(null) }     // null = free map while browsing
    val inPip by app.caro.MainActivity.inPip.collectAsState()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var centredOnce by remember { mutableStateOf(false) }
    val styleUrl = settings?.server?.tileStyleUrl ?: app.caro.data.ServerConfig.DEFAULT_TILES

    Box(Modifier.fillMaxSize()) {
        CaroMap(styleUrl, Modifier.fillMaxSize(),
            onReady = { c -> map = c; c.enableCar(); c.onTrackingDismissed = { following = false }
                vm.c.navigation.levelProbe = { s, w, n, e -> c.roadPieces(s, w, n, e) } },
            onLongPress = { p -> if (drive.mode == DriveMode.IDLE) vm.chooseOnMap(p) },
            onTap = { c, pt -> if (plan.result != null) c.routeAt(pt)?.let { vm.select(it) } })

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
        LaunchedEffect(map, drive.mode, drive.route) {
            val m = map ?: return@LaunchedEffect
            when (drive.mode) {
                DriveMode.NAVIGATING -> { m.showActive(drive.route); m.showDestination(drive.route?.route?.geometry?.last()); m.follow(viewMode); following = true }
                DriveMode.RECORDING -> { m.showActive(null); m.showDestination(null); m.follow(viewMode); following = true }
                DriveMode.IDLE -> { m.showActive(null); m.showTrail(emptyList()) }
            }
        }

        if (drive.mode != DriveMode.IDLE) {
            NavOverlay(drive, following, viewMode,
                onToggleView = { viewMode = viewMode.next(); map?.follow(viewMode); following = true },
                onRecenter = { map?.follow(viewMode); following = true },
                onEnd = vm::endDrive, onAccept = { vm.c.navigation.acceptSuggestion() }, onDecline = { vm.c.navigation.declineSuggestion() },
                inPip = inPip, onPip = (ctx as? app.caro.MainActivity)?.let { a -> { a.enterPip() } })
            return@Box
        }

        // ---- idle: search bar, favourites, buttons, route sheet ----
        Column(Modifier.statusBarsPadding().padding(12.dp)) {
            Surface(shape = RoundedCornerShape(28.dp), shadowElevation = 6.dp, modifier = Modifier.fillMaxWidth().clickable { vm.addingStop = false; vm.go(Screen.SEARCH) }) {
                Row(Modifier.padding(start = 18.dp, end = 6.dp).height(56.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Search, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Text("Where to?", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    IconButton(onClick = { vm.go(Screen.HISTORY) }) { Icon(Icons.Filled.Insights, "Trips and learning") }
                    IconButton(onClick = { vm.go(Screen.SETTINGS) }) { Icon(Icons.Filled.Settings, "Settings") }
                }
            }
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

        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) {
            if (plan.stops.isEmpty()) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), verticalAlignment = Alignment.Bottom) {
                    ExtendedFloatingActionButton(onClick = vm::startRecording, icon = { Icon(Icons.Filled.FiberManualRecord, null, tint = Color(0xFFE53935)) },
                        text = { Text("Record drive") }, containerColor = MaterialTheme.colorScheme.surface)
                    Spacer(Modifier.weight(1f))
                    Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        // Preview the driving view without starting navigation: tap cycles 3D / 2D heading-up / north-up / free map.
                        androidx.compose.material3.SmallFloatingActionButton(onClick = {
                            browseView = when (browseView) { null -> ViewMode.DRIVE_3D; ViewMode.NORTH_UP -> null; else -> browseView!!.next() }
                            val v = browseView
                            if (v == null) { map?.stopFollowing(); loc?.let { map?.moveTo(it.position, 15.0) } } else { map?.follow(v); following = true }
                        }, containerColor = MaterialTheme.colorScheme.surface) {
                            Text(browseView?.label ?: "3D", fontWeight = FontWeight.Bold, color = if (browseView != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FloatingActionButton(onClick = { loc?.let { map?.moveTo(it.position, 16.0) }; browseView = null }, containerColor = MaterialTheme.colorScheme.surface) {
                            Icon(Icons.Filled.MyLocation, "My location", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            } else {
                RouteSheet(vm, plan, settings?.mode ?: RouteMode.FASTEST, settings?.prefs ?: PersonalPrefs(), onClose = vm::clearPlan)
            }
        }
    }
}
