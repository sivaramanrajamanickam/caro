package app.caro.ui

import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Checkbox
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudDownload
import android.app.TimePickerDialog
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.runtime.collectAsState
import kotlin.math.roundToInt
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.caro.core.predict.CongestionLevel
import app.caro.core.score.PersonalPrefs
import app.caro.core.score.RankedRoute
import app.caro.core.score.RouteMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val hm = DateTimeFormatter.ofPattern("h:mm a")
fun clock(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(hm)
fun mins(s: Double): String { val m = (s / 60).toInt().coerceAtLeast(1); return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }

fun routeColor(i: Int) = listOf(Color(0xFF1565F0), Color(0xFF00897B), Color(0xFF8E24AA), Color(0xFFEF6C00), Color(0xFF546E7A))[i % 5]

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouteSheet(vm: MainViewModel, plan: PlanUi, mode: RouteMode, prefs: PersonalPrefs, onClose: () -> Unit) {
    var showPrefs by remember { mutableStateOf(false) }
    val st = vm.settings.collectAsState().value
    var whatIfOpen by remember { mutableStateOf(false) }
    var whatIfKmh by remember(st?.whatIfKmh) { mutableStateOf((st?.whatIfKmh ?: 40).toFloat()) }
    val ctx = LocalContext.current
    Surface(shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), shadowElevation = 12.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.navigationBarsPadding().padding(top = 10.dp).heightIn(max = 560.dp).animateContentSize()) {
            Box(Modifier.align(Alignment.CenterHorizontally).size(40.dp, 4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.outline))
            Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    if (plan.multi) {
                        val total = plan.legs.mapIndexed { k, l -> l.ranked.getOrNull(plan.selectedPerLeg.getOrElse(k) { 0 })?.evaluation }
                        Text("Trip with ${plan.stops.size} stops", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        if (total.isNotEmpty() && total.all { it != null }) Text("${mins(total.sumOf { it!!.predictedS })} driving · arrive at last stop ${clock(total.last()!!.etaMs)} (5 min per stop)",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(plan.destination?.name ?: "", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(plan.destination?.address ?: "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close") }
            }
            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                AssistChip(onClick = {
                    val now = java.time.LocalTime.now()
                    TimePickerDialog(ctx, { _, h, m ->
                        var t = java.time.LocalDate.now().atTime(h, m).atZone(ZoneId.systemDefault())
                        if (t.toInstant().toEpochMilli() < System.currentTimeMillis() - 60_000) t = t.plusDays(1)
                        vm.setDeparture(t.toInstant().toEpochMilli())
                    }, now.hour, now.minute, false).show()
                }, label = { Text(plan.departureMs?.let { "Leave ${clock(it)}" } ?: "Leave now") }, leadingIcon = { Icon(Icons.Filled.Schedule, null, Modifier.size(18.dp)) })
                if (plan.departureMs != null) TextButton(onClick = { vm.setDeparture(null) }) { Text("Now") }
                plan.result?.weather?.let { w -> AssistChip(onClick = {}, label = { Text(w.label) }, leadingIcon = { Icon(Icons.Filled.WaterDrop, null, Modifier.size(18.dp)) }) }
                Spacer(Modifier.weight(1f))
                if (st?.whatIfEnabled == true) androidx.compose.material3.FilterChip(selected = whatIfOpen, onClick = { whatIfOpen = !whatIfOpen },
                    label = { Text(if (whatIfOpen) "${whatIfKmh.toInt()} km/h" else "What if") },
                    leadingIcon = { Icon(Icons.Filled.Speed, null, Modifier.size(18.dp)) })
                IconButton(onClick = { showPrefs = !showPrefs }) { Icon(Icons.Filled.Tune, "Preferences") }
            }
            plan.result?.let { res ->
                val note = listOfNotNull(
                    res.rainNote?.let { "🌧 $it. Ride carefully." },
                    if (res.carRoutes) "🏍 Couldn't find a motorcycle route on the phone yet, so these are car routes." else null,
                ).joinToString("  ")
                if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                    color = Color(0xFF1565C0), modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                RouteMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(selected = mode == m, onClick = { vm.setMode(m) }, shape = SegmentedButtonDefaults.itemShape(i, RouteMode.entries.size)) {
                        Text(when (m) { RouteMode.FASTEST -> "Fastest"; RouteMode.BALANCED -> "Balanced"; RouteMode.PERSONAL -> "My way" })
                    }
                }
            }
            if (showPrefs) PrefsPanel(prefs, vm::setPrefs)
            if (whatIfOpen && st?.whatIfEnabled == true) Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                Text("What if I average ${whatIfKmh.toInt()} km/h door to door?", style = MaterialTheme.typography.titleSmall)
                androidx.compose.material3.Slider(value = whatIfKmh, onValueChange = { whatIfKmh = (it / 5).roundToInt() * 5f },
                    valueRange = 10f..120f, steps = 21, onValueChangeFinished = { vm.setWhatIf(true, whatIfKmh.toInt()) })
                Text("Each route below shows how long it would take at this average (including stops), next to CARO's own prediction. " +
                    "Just for comparison: it doesn't change which route is recommended.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            StopsPanel(vm, plan)
            if (plan.loading) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp))
                Text("Comparing routes segment by segment…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 20.dp))
            }
            plan.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(20.dp)) }
            val ranked = plan.result?.ranked.orEmpty()
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp)) {
                fun tolled(r: RankedRoute) = r.evaluation.tollPlazas > 0 || (r.evaluation.toll?.sen ?: 0) > 0 ||
                    r.evaluation.route.segments.any { "toll" in it.classes }
                val someTolled = ranked.any { tolled(it) }
                ranked.forEachIndexed { i, r -> RouteCard(i, r, i == plan.selected, onClick = { vm.select(i) },
                    whatIfKmh = if (whatIfOpen && st?.whatIfEnabled == true) whatIfKmh.toDouble() else null,
                    noTolls = someTolled && !tolled(r)) }
                plan.result?.let { res ->
                    Text(buildString {
                        append("${ranked.size} routes compared from ${res.requests} routing requests in ${"%.1f".format(res.computedMs / 1000.0)} s")
                        if (res.liveSegments > 0) append(" · live traffic on ${res.liveSegments} segments")
                        if (res.sharedSegments > 0) append(" · shared history on ${res.sharedSegments}")
                        if (ranked.size < 3) append(" · only ${ranked.size} genuinely different route${if (ranked.size == 1) "" else "s"} exist here")
                    }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
                }
            }
            Button(onClick = vm::startNavigation, enabled = ranked.isNotEmpty() && !plan.loading,
                modifier = Modifier.fillMaxWidth().padding(16.dp).height(54.dp), shape = RoundedCornerShape(16.dp)) {
                Icon(Icons.Filled.Navigation, null); Spacer(Modifier.width(8.dp))
                Text(if (plan.departureMs != null && plan.departureMs > System.currentTimeMillis() + 120_000) "Start (plan was for ${clock(plan.departureMs)})" else "Start", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

@Composable
private fun StopsPanel(vm: MainViewModel, plan: PlanUi) {
    Column(Modifier.padding(horizontal = 16.dp)) {
        if (plan.multi) {
            plan.stops.forEachIndexed { i, d ->
                val visit = plan.order.indexOf(i).takeIf { it >= 0 }?.plus(1)
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                    Box(Modifier.size(26.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                        Text("${visit ?: i + 1}", color = Color.White, style = MaterialTheme.typography.labelMedium)
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(d.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                    if (plan.keepOrder) {
                        IconButton(onClick = { vm.moveStop(i, -1) }, enabled = i > 0) { Icon(Icons.Filled.KeyboardArrowUp, "Move up") }
                        IconButton(onClick = { vm.moveStop(i, 1) }, enabled = i < plan.stops.lastIndex) { Icon(Icons.Filled.KeyboardArrowDown, "Move down") }
                    }
                    IconButton(onClick = { vm.removeStop(i) }) { Icon(Icons.Filled.Close, "Remove stop") }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Best order (quickest)", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(!plan.keepOrder, { vm.setKeepOrder(!it) })
            }
            if (!plan.keepOrder) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Keep last stop as final destination", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Switch(plan.lastIsFinal, vm::setLastIsFinal)
            }
            if (plan.legs.size > 1) androidx.compose.foundation.lazy.LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(plan.legs.size) { k ->
                    androidx.compose.material3.FilterChip(selected = k == plan.legIndex, onClick = { vm.selectLeg(k) },
                        label = { Text("Leg ${k + 1}: ${plan.orderedStops.getOrNull(k)?.name?.take(14) ?: ""}") })
                }
            }
        }
        var saving by remember { mutableStateOf(false) }
        Row {
            TextButton(onClick = vm::addStop) { Icon(Icons.Filled.AddLocationAlt, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Add stop") }
            TextButton(onClick = { saving = true }) { Icon(Icons.Filled.BookmarkAdd, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Save trip for later") }
        }
        if (saving) SaveTripDialog(plan.destination?.name ?: "Trip", onSave = { n, at -> vm.saveTrip(n, at); saving = false }, onDismiss = { saving = false })
    }
}

@Composable
private fun PrefsPanel(p: PersonalPrefs, onChange: (PersonalPrefs) -> Unit) {
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp)) {
            Text("“My way” preferences", style = MaterialTheme.typography.titleSmall)
            @Composable fun row(label: String, v: Boolean, f: (Boolean) -> Unit) = Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium); Switch(v, f)
            }
            row("Avoid tolls", p.avoidTolls) { onChange(p.copy(avoidTolls = it)) }
            row("Avoid highways", p.avoidMotorways) { onChange(p.copy(avoidMotorways = it)) }
            row("Fewer turns", p.fewerTurns) { onChange(p.copy(fewerTurns = it)) }
            row("Avoid small residential roads", p.avoidMinorRoads) { onChange(p.copy(avoidMinorRoads = it)) }
            Text("Prefer predictable over quickest: ${(p.reliabilityWeight * 100).toInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(p.reliabilityWeight.toFloat(), { onChange(p.copy(reliabilityWeight = it.toDouble())) })
            Text("Road rules always apply; preferences only change the ranking.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RouteCard(i: Int, r: RankedRoute, selected: Boolean, onClick: () -> Unit, whatIfKmh: Double? = null, noTolls: Boolean = false) {
    val e = r.evaluation
    var expanded by remember { mutableStateOf(false) }
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp).animateContentSize(),
        shape = RoundedCornerShape(18.dp),
        border = if (selected) BorderStroke(2.dp, routeColor(i)) else BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
        colors = CardDefaults.cardColors(containerColor = if (selected) routeColor(i).copy(alpha = 0.06f) else MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(12.dp).clip(CircleShape).background(routeColor(i)))
                Spacer(Modifier.width(10.dp))
                Text(mins(e.predictedS), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Arrive ${clock(e.etaMs)}", style = MaterialTheme.typography.bodyMedium)
                    Text("${mins(e.p10S)} – ${mins(e.p90S)} · ${"%.1f".format(e.route.distanceM / 1000)} km", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                ScoreRing(r.efficiencyScore)
            }
            if (whatIfKmh != null && whatIfKmh > 0) {
                val s = e.route.distanceM / (whatIfKmh / 3.6)
                val diff = s - e.predictedS
                val departMs = e.etaMs - (e.predictedS * 1000).toLong()
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(10.dp), modifier = Modifier.padding(top = 8.dp).fillMaxWidth()) {
                    Text("At ${whatIfKmh.toInt()} km/h: ${mins(s)} · arrive ${clock(departMs + (s * 1000).toLong())}  " +
                        "(${if (kotlin.math.abs(diff) < 60) "same as" else if (diff < 0) "${mins(-diff)} quicker than" else "${mins(diff)} slower than"} CARO's ${mins(e.predictedS)})",
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            Spacer(Modifier.height(6.dp))
            Text((if (e.route.source == "shortcut") "Your shortcut · " else "") + "via " + (e.route.mainRoads(2).joinToString(", ").ifBlank { "local roads" }),
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                r.labels.forEach { Tag(it, Color(0xFF1E9E5A)) }
                Tag(confidenceLabel(e.confidence), when { e.confidence >= 0.6 -> Good; e.confidence >= 0.3 -> Warn; else -> Color(0xFF7A8AA6) })
                TrafficBar(e)
                val toll = e.toll
                when {
                    // Some plazas on the route aren't in the price list (open-system highways): show the known part with "+".
                    toll != null && toll.free -> Tag("No toll (motorcycle)", Color(0xFF2E7D32))
                    toll != null -> Tag("Toll RM ${"%.2f".format(toll.rm)}" + (if (e.tollPlazas > toll.plazasPriced) "+" else ""), Color(0xFF6D4C41))
                    e.tollPlazas > 0 -> Tag("${e.tollPlazas} toll plaza${if (e.tollPlazas > 1) "s" else ""}", Color(0xFF6D4C41))
                    noTolls -> Tag("No tolls", Color(0xFF2E7D32))
                }
                app.caro.core.route.Bypass.on(e.route).firstOrNull()?.let { b ->
                    Tag((if (b.confirmed) "via " else "likely bypass: ") + b.name.take(28), Color(0xFF00796B))
                }
            }
            e.reportNote?.let { note ->
                Text("⚠ $note: +${mins(e.reportPenaltyS)} added", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium,
                    color = Color(0xFFE5462E), modifier = Modifier.padding(top = 4.dp))
            }
            r.reasons.take(if (expanded) 10 else 2).forEach {
                Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 3.dp))
            }
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.padding(top = 0.dp)) { Text(if (expanded) "Hide road segments" else "Why this time? Show ${e.segments.size} road segments") }
            if (expanded) SegmentTable(r)
        }
    }
}

fun confidenceLabel(c: Double) = when { c >= 0.6 -> "High confidence"; c >= 0.3 -> "Medium confidence"; else -> "Low confidence (learning)" }

@Composable
fun Tag(text: String, color: Color) {
    Text(text, style = MaterialTheme.typography.labelSmall, color = color, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 3.dp))
}

@Composable
private fun ScoreRing(score: Int) {
    val c = when { score >= 80 -> Good; score >= 60 -> Warn; else -> Bad }
    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(46.dp)) {
        androidx.compose.material3.CircularProgressIndicator(progress = { score / 100f }, color = c, trackColor = c.copy(alpha = 0.15f), strokeWidth = 4.dp, modifier = Modifier.size(46.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("$score", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
            Text("eff.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** A thin bar showing the predicted traffic along the route, proportional to distance. */
@Composable
private fun TrafficBar(e: app.caro.core.score.RouteEvaluation) {
    Row(Modifier.width(120.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).padding(top = 0.dp)) {
        val total = e.segments.sumOf { it.segment.lengthM }.coerceAtLeast(1.0)
        e.segments.forEach { s ->
            Box(Modifier.weight((s.segment.lengthM / total).toFloat().coerceAtLeast(0.001f)).height(8.dp)
                .background(if (s.prediction.congestion == CongestionLevel.UNKNOWN) Color(0xFFB7C6E3) else Color(android.graphics.Color.parseColor(congestionColor(s.prediction.congestion)))))
        }
    }
}

@Composable
private fun SegmentTable(r: RankedRoute) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp)) {
        Row { listOf("Road segment" to 2.2f, "Reach" to 1f, "Time" to 1f, "Traffic" to 1.3f).forEach { (t, w) ->
            Text(t, Modifier.weight(w), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold) } }
        // Group consecutive segments on the same road so the table stays readable.
        val groups = ArrayList<MutableList<app.caro.core.score.SegmentEval>>()
        r.evaluation.segments.forEach { s -> if (groups.lastOrNull()?.last()?.segment?.roadName == s.segment.roadName) groups.last() += s else groups += mutableListOf(s) }
        groups.forEach { g ->
            val worst = g.maxBy { it.prediction.congestion.ordinal.takeIf { o -> o != CongestionLevel.UNKNOWN.ordinal } ?: -1 }.prediction
            val km = g.sumOf { it.segment.lengthM } / 1000
            Row(Modifier.padding(vertical = 3.dp)) {
                Text("${g.first().segment.roadName.ifBlank { "Unnamed road" }} (${"%.1f".format(km)} km, ${g.size} seg)", Modifier.weight(2.2f), style = MaterialTheme.typography.labelSmall, maxLines = 2)
                Text(clock(g.first().arrivalMs), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                Text(mins(g.sumOf { it.prediction.meanS }), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                Text(if (worst.congestion == CongestionLevel.UNKNOWN) "No data yet" else (if (worst.congestionIsLive) "Live: " else "Usual: ") + worst.congestion.label.lowercase(),
                    Modifier.weight(1.3f), style = MaterialTheme.typography.labelSmall, color = Color(android.graphics.Color.parseColor(congestionColor(worst.congestion))))
            }
        }
        Text("Each segment is predicted for the time you'll reach it, using your past drives, shared data (when connected), live reports and weather.",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
    }
}

/** "Save map for no signal": downloads the route plus 5 km around it. */
@Composable
private fun OfflineMapRow(vm: MainViewModel) {
    val st by vm.offlineMap.collectAsState()
    var keep by remember { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            when (val s = st) {
                is app.caro.engine.OfflineDownload.Running -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CloudDownload, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(8.dp))
                        Text("Saving offline map… ${s.percent}% (${"%.0f".format(s.mb)} MB)", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        TextButton(onClick = vm::cancelOfflineMap) { Text("Cancel") }
                    }
                    LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
                }
                is app.caro.engine.OfflineDownload.Done -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.CloudDone, null, tint = Good); Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Offline map ready (${"%.0f".format(s.mb)} MB)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(if (s.keep) "Kept for future trips" else "Deleted after this trip", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Text("Keep", style = MaterialTheme.typography.labelMedium); Spacer(Modifier.width(4.dp))
                    Switch(checked = s.keep, onCheckedChange = { vm.keepSavedMap(s.id, it) })
                }
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.CloudDownload, null, tint = MaterialTheme.colorScheme.primary); Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Save map for no signal", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text("Route + 5 km around it, about ${"%.0f".format(vm.offlineEstimateMb().coerceAtLeast(1.0))} MB", style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalButton(onClick = { vm.downloadOfflineMap(keep) }) { Text("Download") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keep, onCheckedChange = { keep = it })
                        Text("Keep after the trip (otherwise deleted to save space)", style = MaterialTheme.typography.labelSmall)
                    }
                    (s as? app.caro.engine.OfflineDownload.Failed)?.let { Text(it.message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall) }
                }
            }
        }
    }
}


/** Name the trip and (optionally) pick when to leave: CARO reminds you 15 minutes before, with the drive time. */
@Composable
private fun SaveTripDialog(defaultName: String, onSave: (String, Long?) -> Unit, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var name by remember { mutableStateOf(defaultName) }
    var leaveAt by remember { mutableStateOf<Long?>(null) }
    fun pick() {
        val cal = java.util.Calendar.getInstance().apply { leaveAt?.let { timeInMillis = it } }
        android.app.DatePickerDialog(ctx, { _, y, m, d ->
            android.app.TimePickerDialog(ctx, { _, h, min ->
                leaveAt = java.util.Calendar.getInstance().apply { set(y, m, d, h, min, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
            }, cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE), false).show()
        }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).show()
    }
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss,
        title = { Text("Save trip for later") },
        text = {
            Column {
                androidx.compose.material3.OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                OutlinedButton(onClick = ::pick, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Schedule, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp))
                    Text(leaveAt?.let { "Leave " + java.text.SimpleDateFormat("EEE d MMM, h:mm a", java.util.Locale.ENGLISH).format(java.util.Date(it)) } ?: "Set a time to leave (optional)")
                }
                if (leaveAt != null) TextButton(onClick = { leaveAt = null }) { Text("No reminder") }
                Text("Saved on this phone. Open it any time from My trips on the main screen.", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = { Button(onClick = { onSave(name, leaveAt) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
