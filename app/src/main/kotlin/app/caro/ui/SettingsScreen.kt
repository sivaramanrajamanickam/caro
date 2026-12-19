package app.caro.ui

import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.horizontalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.material.icons.filled.Delete
import android.app.DatePickerDialog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.caro.core.time.WeekendRule
import java.time.LocalDate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
    val s = vm.settings.collectAsState().value ?: return
    val ctx = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    Scaffold(topBar = { TopAppBar(title = { Text("Settings") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }) }) { pad ->
        Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(pad).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp)) {
            Section("Vehicle")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("CAR" to "🚗  Car", "MOTORCYCLE" to "🏍  Motorcycle").forEach { (k, l) ->
                    androidx.compose.material3.FilterChip(selected = s.vehicle == k, onClick = { vm.setVehicle(k) }, label = { Text(l) })
                }
            }
            Text(if (s.motorcycle)
                "Routes use motorcycle lanes, back lanes and tracks open to motorcycles, and keep off roads closed to them (such as the SMART tunnel). " +
                    "They are worked out on the phone from the road network around your trip (a few MB, downloaded once). " +
                    "Motorcycles ride toll-free. Your rides learn separately from car trips and stay on this phone. You'll hear a warning when rain is falling on your route."
            else "Cars use the normal route server, with learned traffic shared anonymously if you allow it.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))

            Section("Appearance")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("auto" to "Auto (follow phone)", "day" to "Day", "night" to "Night").forEach { (k, l) ->
                    androidx.compose.material3.FilterChip(selected = s.theme == k, onClick = { vm.setTheme(k) }, label = { Text(l) })
                }
            }

            Text(if (s.motorcycle) "Your motorcycle on the map" else "Your car on the map", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
            CarPicker(if (s.motorcycle) CarShape.MOTORCYCLE.name else s.carShape, s.carColour, motorcycle = s.motorcycle) { shape, colour ->
                vm.setCar(if (s.motorcycle) s.carShape else shape, colour)
            }

            Text("Screen rotation", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("auto" to "Auto (phone setting)", "portrait" to "Upright", "landscape" to "Sideways").forEach { (k, l) ->
                    androidx.compose.material3.FilterChip(selected = s.orientation == k, onClick = { vm.setDisplay(k, s.pipAuto) }, label = { Text(l) })
                }
            }
            Toggle("Small floating window (picture-in-picture) when you leave CARO while navigating", s.pipAuto) { vm.setDisplay(s.orientation, it) }
            Toggle("Show the \"what if I average … km/h\" tool on the route list", s.whatIfEnabled) { vm.setWhatIf(it, s.whatIfKmh) }

            Section("Better place search (optional)")
            val ps by vm.placesStatus.collectAsState()
            Text("Downloads about 35 MB once (about 75 MB on the phone) of schools, shops, clinics, offices and more from Overture Maps " +
                "(open data from Meta, Microsoft, OpenStreetMap and others). Finds far more places than the free map alone, and search works offline. " +
                "Each update replaces the old file, so it never grows.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Toggle("Download place data", s.placesEnabled) { vm.setPlaces(it, s.placesWifiOnly, s.placesMonths) }
            if (s.placesEnabled) {
                Toggle("Wi-Fi only", s.placesWifiOnly) { vm.setPlaces(true, it, s.placesMonths) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(1 to "Update monthly", 3 to "Every 3 months", 0 to "Never").forEach { (m, l) ->
                        androidx.compose.material3.FilterChip(selected = s.placesMonths == m, onClick = { vm.setPlaces(true, s.placesWifiOnly, m) }, label = { Text(l) })
                    }
                }
                Text(buildString {
                    if (ps.installed) append("Installed: ${"%,d".format(ps.count)} places, ${ps.bytes / 1_000_000} MB, data ${ps.release ?: "?"}") else append("Not downloaded yet${if (s.placesWifiOnly) " (waiting for Wi-Fi)" else ""}")
                    ps.message?.let { append(" · $it") }
                }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
                TextButton(onClick = vm::updatePlacesNow, enabled = !ps.busy) { Text(if (ps.installed) "Check for update now" else "Download now") }
            }

            Section("Emergency button (SOS)")
            SosSettingsPanel(vm, s.sos)

            Section("Offline maps")
            val maps by vm.savedMaps.collectAsState()
            LaunchedEffect(Unit) { vm.refreshSavedMaps() }
            Text("CARO quietly saves the map 3 km around each route, and the road network 10 km around it, while you have signal. " +
                "With no signal the map, turn-by-turn and re-routing (worked out on the phone, inside that strip) keep going. " +
                "A cut-off download carries on by itself when the signal comes back. Route maps not marked Keep are deleted when the trip ends.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (maps.isEmpty()) Text("No offline maps saved.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
            maps.forEach { m ->
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                        Text("${"%.0f".format(m.sizeBytes / 1_048_576.0)} MB" + (if (!m.complete) " · incomplete" else "") +
                            (if (m.createdMs > 0) " · " + java.text.SimpleDateFormat("d MMM", java.util.Locale.getDefault()).format(java.util.Date(m.createdMs)) else ""),
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("Keep", style = MaterialTheme.typography.labelMedium); Spacer(Modifier.width(4.dp))
                    Switch(m.keep, { vm.keepSavedMap(m.id, it) })
                    IconButton(onClick = { vm.deleteSavedMap(m.id) }) { Icon(Icons.Filled.Delete, "Delete offline map") }
                }
            }
            var roadNetMb by remember { mutableStateOf(vm.roadNetworkMb()) }
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Road network for offline re-routing", style = MaterialTheme.typography.bodyMedium)
                    Text("${"%.1f".format(roadNetMb)} MB · reused by later trips, unused areas go after 60 days",
                        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(onClick = { vm.clearRoadNetwork(); roadNetMb = 0.0 }) { Icon(Icons.Filled.Delete, "Delete offline road network") }
            }

            Section("Voice & alerts")
            Toggle("Spoken directions", s.voice, vm::setVoice)
            Toggle("Warn about sharp bends", s.alertBends) { vm.setAlerts(it, s.alertTraffic, s.alertLanes) }
            Toggle("Warn about slow traffic ahead", s.alertTraffic) { vm.setAlerts(s.alertBends, it, s.alertLanes) }
            Toggle("Lane guidance (where the map has lane data)", s.alertLanes) { vm.setAlerts(s.alertBends, s.alertTraffic, it) }
            Toggle("After a trip, ask about flyovers the map may be missing (shows for up to a minute)", s.askStructures, vm::setAskStructures)

            Section("Toll prices")
            if (s.motorcycle) Text("Motorcycle mode: motorcycles ride free on Malaysian toll roads and bridges, so routes show \"No toll\".",
                style = MaterialTheme.typography.bodySmall, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
            Text("Official LLM rates. PLUS, LPT1, LEKAS, SDE, SKVE and WCE are priced from where you enter to where you exit; " +
                "highways with a flat toll at each plaza (KESAS, SMART, DUKE, MEX, LDP, the Penang bridges and more) are priced plaza by plaza. " +
                "Where a plaza can't be matched to the map, the route shows \"+\".",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(1 to "Car", 2 to "Van / small lorry", 3 to "Lorry 3+ axles", 4 to "Taxi", 5 to "Bus").forEach { (k, label) ->
                    FilterChip(selected = s.tollClass == k, onClick = { vm.setTollClass(k) }, label = { Text(label, maxLines = 1) })
                }
            }

            Section("Privacy")
            Text("CARO stores your GPS trips on this phone to learn road travel times. Raw GPS points are deleted 7 days after a trip is processed. " +
                "If sharing is on, only per-road-segment summaries (road id, time slot, travel time) are uploaded with a random ID, never your GPS trail, name or phone number. " +
                "Your data is never sold.", style = MaterialTheme.typography.bodySmall)
            Toggle("Share anonymous road summaries", s.shareAnonymous, vm::setShare)
            if (s.shareAnonymous && s.syncStatus.isNotBlank())
                Text(s.syncStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (s.server.syncConfigured) "Shared database: connected" else "Shared database: not set up yet (add the Supabase secrets in GitHub, or enter them below)",
                style = MaterialTheme.typography.labelMedium, color = if (s.server.syncConfigured) Good else MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.padding(top = 6.dp)) { Text("Delete all my data on this phone", color = MaterialTheme.colorScheme.error) }

            Section("Driving-style calibration")
            Text("CARO learns how your pace compares with typical traffic on clear, straight roads, so your trips can be compared fairly with other drivers' trips. " +
                "It never suggests driving faster. Current factor: ${"%.2f".format(s.calibration.ratio)} from ${s.calibration.samples} samples.", style = MaterialTheme.typography.bodySmall)
            Text("Learned driving style: pulls away at ${"%.1f".format(s.driving.accelMps2)} m/s², brakes at ${"%.1f".format(s.driving.brakeMps2)} m/s² " +
                "(${s.driving.trips} trips). Each full stop costs you about ${s.driving.stopLossS(50 / 3.6).toInt()} s at 50 km/h, on top of waiting at the light.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 4.dp))
            Toggle("Use personal calibration", s.calibration.enabled, vm::setCalibrationEnabled)
            TextButton(onClick = vm::resetCalibration) { Text("Reset calibration") }

            Section("Calendar")
            Text("Weekend", style = MaterialTheme.typography.bodyMedium)
            Row {
                FilterChip(s.weekend == WeekendRule.SAT_SUN, { vm.setWeekend(WeekendRule.SAT_SUN) }, { Text("Sat–Sun") }, Modifier.padding(end = 8.dp))
                FilterChip(s.weekend == WeekendRule.FRI_SAT, { vm.setWeekend(WeekendRule.FRI_SAT) }, { Text("Fri–Sat (Kedah, Kelantan, Terengganu)") })
            }
            Text("Public holidays: fixed national days are built in. Add moving ones (Hari Raya, CNY, Deepavali…) and state holidays here.", style = MaterialTheme.typography.bodySmall)
            s.holidays.sorted().forEach { d ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(d.toString(), Modifier.weight(1f)); IconButton(onClick = { vm.removeHoliday(d) }) { Icon(Icons.Filled.Close, "Remove") }
                }
            }
            TextButton(onClick = {
                val t = LocalDate.now()
                DatePickerDialog(ctx, { _, y, m, d -> vm.addHoliday(LocalDate.of(y, m + 1, d)) }, t.year, t.monthValue - 1, t.dayOfMonth).show()
            }) { Text("Add holiday date") }

            Section("Data")
            Button(onClick = vm::exportCsv) { Text("Export segment data (CSV for Excel / Google Sheets)") }

            Section("Servers")
            fun part(v: String, i: Int) = v.split(',').map { it.trim() }.filter { it.isNotEmpty() }.getOrElse(i) { "" }
            fun join(a: String, b: String) = listOf(a.trim(), b.trim()).filter { it.isNotEmpty() }.joinToString(",")
            var osrm by remember { mutableStateOf(part(s.server.osrmUrl, 0)) }
            var osrmBackup by remember { mutableStateOf(part(s.server.osrmUrl, 1)) }
            var photon by remember { mutableStateOf(part(s.server.photonUrl, 0)) }
            var photonBackup by remember { mutableStateOf(part(s.server.photonUrl, 1)) }
            var weather by remember { mutableStateOf(s.server.weatherUrl) }
            var tiles by remember { mutableStateOf(s.server.tileStyleUrl) }
            var sbUrl by remember { mutableStateOf(if (s.server.supabaseUrl == app.caro.BuildConfig.SUPABASE_URL) "" else s.server.supabaseUrl) }
            var sbKey by remember { mutableStateOf("") }
            Text("CARO tries servers in this order: 1) main server (free public one by default), 2) your backup server, e.g. your PC, " +
                "3) the free FOSSGIS server (OpenStreetMap Germany). A server that fails rests 2 minutes, then gets first chance again.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Routing now using: ${vm.c.osrm.failover.current ?: "not used yet"}\nSearch now using: ${vm.c.photon.failover.current ?: "not used yet"}",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
            Field("Main routing server (OSRM)", osrm) { osrm = it }
            Field("Backup routing server, e.g. your PC (optional)", osrmBackup) { osrmBackup = it }
            Text("Last backup (built in, always on): German FOSSGIS server, routing.openstreetmap.de",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, bottom = 6.dp))
            Field("Main place search (Photon)", photon) { photon = it }
            Field("Backup place search, e.g. your PC (optional)", photonBackup) { photonBackup = it }
            Field("Weather (Open-Meteo)", weather) { weather = it }
            Field("Map style", tiles) { tiles = it }
            Field("Supabase URL (blank = from GitHub secret${if (app.caro.BuildConfig.SUPABASE_URL.isNotBlank()) ", set" else ", not set"})", sbUrl) { sbUrl = it }
            Field("Supabase anon key (blank = from GitHub secret)", sbKey) { sbKey = it }
            Button(onClick = { vm.saveServer(join(osrm, osrmBackup), join(photon, photonBackup), weather, tiles, sbUrl, sbKey) }, modifier = Modifier.padding(vertical = 8.dp)) { Text("Save servers") }

            Section("About")
            Text("CARO ${app.caro.BuildConfig.VERSION_NAME} · this phone compares ${vm.c.candidatesPerCheck} route candidates per check (${"%.1f".format(vm.c.totalRamMb / 1024.0)} GB RAM)",
                style = MaterialTheme.typography.bodySmall)
            Text("Map data © OpenStreetMap contributors. Tiles: OpenFreeMap. Routing: OSRM. Search: Photon by Komoot; offline places: Overture Maps Foundation (CDLA-Permissive-2.0). Weather: Open-Meteo.",
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 40.dp))
        }
    }
    if (confirmDelete) AlertDialog(onDismissRequest = { confirmDelete = false },
        title = { Text("Delete everything?") },
        text = { Text("This removes all trips, GPS history, learned road times, shortcuts and calibration from this phone, and gives you a new anonymous ID. Saved places are kept.") },
        confirmButton = { TextButton(onClick = { vm.deleteAllData(); confirmDelete = false }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } })
}

@Composable private fun Section(t: String) {
    HorizontalDivider(Modifier.padding(top = 18.dp))
    Text(t, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(vertical = 10.dp))
}

@Composable private fun Toggle(label: String, v: Boolean, f: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(v, f) }
}

@Composable private fun Field(label: String, v: String, f: (String) -> Unit) {
    OutlinedTextField(v, f, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp))
}

@Composable
private fun SosSettingsPanel(vm: MainViewModel, sos: app.caro.data.SosSettings) {
    var token by remember(sos.telegramToken) { mutableStateOf(sos.telegramToken) }
    var chat by remember(sos.telegramChatId) { mutableStateOf(sos.telegramChatId) }
    var wa by remember(sos.whatsapp) { mutableStateOf(sos.whatsapp) }
    var msg by remember(sos.message) { mutableStateOf(sos.message) }
    var chats by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    fun current() = sos.copy(telegramToken = token, telegramChatId = chat, whatsapp = wa, message = msg)
    Text("The red SOS button counts down 5 seconds (tap Cancel if it was a mistake), then sends your location and keeps sharing it. " +
        "These details stay only on this phone.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text("Telegram (fully automatic, live location on a map)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    Text("1. In Telegram, open @BotFather, send /newbot and follow the steps. Copy the token it gives you.\n" +
        "2. Open your new bot and press Start (or add it to a family group).\n3. Paste the token below and tap Find my chat.",
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Field("Bot token", token) { token = it }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(chat, { chat = it }, label = { Text("Chat id") }, singleLine = true, modifier = Modifier.weight(1f))
        TextButton(onClick = { vm.findTelegramChats(token) { found -> chats = found; if (found.size == 1) chat = found.first().first } }, enabled = token.isNotBlank()) { Text("Find my chat") }
    }
    if (chats.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        chats.forEach { (id, name) -> androidx.compose.material3.FilterChip(selected = chat == id, onClick = { chat = id }, label = { Text(name) }) }
    }
    Text("WhatsApp (opens the chat with your location ready; you tap Send)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
    Field("WhatsApp number, e.g. 60123456789", wa) { wa = it }
    Field("Message", msg) { msg = it }
    Text("Share for", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(5, 10, 15, 30).forEach { m -> androidx.compose.material3.FilterChip(selected = sos.minutes == m, onClick = { vm.setSos(current().copy(minutes = m)) }, label = { Text("$m min") }) }
    }
    Text("Update every", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(30 to "30 s", 60 to "1 min", 120 to "2 min").forEach { (sec, l) -> androidx.compose.material3.FilterChip(selected = sos.everySeconds == sec, onClick = { vm.setSos(current().copy(everySeconds = sec)) }, label = { Text(l) }) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
        androidx.compose.material3.Button(onClick = { vm.setSos(current()) }) { Text("Save") }
        TextButton(onClick = { vm.setSos(current()); vm.testTelegram(current()) }, enabled = token.isNotBlank() && chat.isNotBlank()) { Text("Send Telegram test") }
    }
    Text(when {
        sos.telegramReady && sos.whatsappReady -> "Ready: Telegram (automatic) and WhatsApp"
        sos.telegramReady -> "Ready: Telegram (automatic)"
        sos.whatsappReady -> "Ready: WhatsApp (you tap Send)"
        else -> "Not set up yet"
    }, style = MaterialTheme.typography.labelMedium, color = if (sos.anyReady) Good else MaterialTheme.colorScheme.error)
}


/** Car shape chips, colour swatches and a live preview of the map icon. */
@androidx.compose.runtime.Composable
private fun CarPicker(shape: String, colour: Int, motorcycle: Boolean = false, onPick: (String, Int) -> Unit) {
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    val current = CarShape.of(shape)
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        if (current != CarShape.DOT) {
            val img = androidx.compose.runtime.remember(current, colour) { CarIcon.bitmap(current, colour, density).asImageBitmap() }
            androidx.compose.foundation.Image(img, contentDescription = "Car preview", modifier = Modifier.padding(4.dp))
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!motorcycle) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CarShape.cars.forEach { sh ->
                    androidx.compose.material3.FilterChip(selected = current == sh, onClick = { onPick(sh.name, colour) }, label = { Text(sh.label) })
                }
            }
            if (current != CarShape.DOT) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CarColours.forEach { (name, c) ->
                    androidx.compose.foundation.layout.Box(
                        Modifier.size(34.dp).clip(androidx.compose.foundation.shape.CircleShape)
                            .background(androidx.compose.ui.graphics.Color(c))
                            .border(if (c == colour) 3.dp else 1.dp, if (c == colour) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                androidx.compose.foundation.shape.CircleShape)
                            .clickable { onPick(current.name, c) }
                            .semantics { contentDescription = name })
                }
            }
        }
    }
}
