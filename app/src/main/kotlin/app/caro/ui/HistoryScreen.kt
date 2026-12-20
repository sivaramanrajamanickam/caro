package app.caro.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(vm: MainViewModel, onBack: () -> Unit) {
    val journeys by vm.journeys.collectAsState()
    val summary by vm.outcomes.collectAsState()
    val learned by vm.learnedSegments.collectAsState()
    val settings by vm.settings.collectAsState()
    var forget by remember { mutableStateOf<app.caro.data.JourneyEntity?>(null) }
    forget?.let { j ->
        AlertDialog(onDismissRequest = { forget = null },
            title = { Text("Delete this trip from learning?") },
            text = { Text("Use this for test drives (fake-location apps) or trips that weren't real driving. Its road times are removed, " +
                "what this phone learned on those roads is rebuilt from your other trips, and its shared summaries are deleted from the server " +
                "if they haven't been merged yet. This can't be undone.") },
            confirmButton = { TextButton(onClick = { vm.forgetTrip(j.id); forget = null }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { forget = null }) { Text("Cancel") } })
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text("Trips & learning") }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            actions = { IconButton(onClick = { vm.processNow() }) { Icon(Icons.Filled.Sync, "Process now") } })
    }) { pad ->
        LazyColumn(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(pad).padding(horizontal = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Card(shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(16.dp).fillMaxWidth()) {
                        Text("How accurate is CARO for you?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        val s = summary
                        if (s == null) Text("Drive with CARO navigation a few times. Each trip compares the predicted time with the real one.", style = MaterialTheme.typography.bodyMedium)
                        else {
                            Row(Modifier.padding(top = 8.dp)) {
                                Stat("${s.trips}", "trips", Modifier.weight(1f))
                                Stat(mins(s.maeS), "avg error", Modifier.weight(1f))
                                Stat("${s.mapePct.toInt()}%", "avg % error", Modifier.weight(1f))
                                Stat("${s.inRangePct.toInt()}%", "within range", Modifier.weight(1f))
                            }
                            Text(if (s.biasS > 60) "CARO tends to under-estimate by ${mins(s.biasS)}." else if (s.biasS < -60) "CARO tends to over-estimate by ${mins(-s.biasS)}." else "No consistent bias.",
                                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                        }
                        Text("$learned road segments learned on this phone · driving-style factor ${"%.2f".format(settings?.calibration?.ratio ?: 1.0)} " +
                            "(${settings?.calibration?.samples ?: 0} calibration samples)", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
            items(journeys, key = { it.id }) { j ->
                Card(shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.padding(14.dp).fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text((if (j.mode.startsWith(app.caro.engine.MOTO_PREFIX)) "🏍 " else "") + if (j.mode.endsWith("RECORD_ONLY")) "Recorded drive" else (j.destName ?: "Trip"), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(java.time.Instant.ofEpochMilli(j.startedMs).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("d MMM, h:mm a")),
                                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (j.status != "ACTIVE") IconButton(onClick = { forget = j }) { Icon(Icons.Filled.Delete, "Delete trip from learning") }
                        }
                        Row(Modifier.padding(top = 4.dp)) {
                            j.predictedS?.let { Text("Predicted ${mins(it)}", style = MaterialTheme.typography.bodyMedium); Spacer(Modifier.width(12.dp)) }
                            j.actualS?.let { a ->
                                Text("Actual ${mins(a)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                j.predictedS?.let { p ->
                                    val d = a - p
                                    Spacer(Modifier.width(8.dp))
                                    Tag(if (kotlin.math.abs(d) < 60) "on time" else if (d > 0) "+${mins(d)}" else "−${mins(-d)}", if (kotlin.math.abs(d) < 120) Good else if (d > 0) Bad else Warn)
                                }
                            }
                        }
                        j.distanceM?.let { Text("${"%.1f".format(it / 1000)} km · ${j.reroutes} re-route(s)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        Text(when (j.status) { "ACTIVE" -> "In progress"; "ENDED" -> "Waiting to learn (needs internet)"; "PROCESSED" -> j.note ?: "Learned"; else -> j.note ?: j.status },
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun Stat(value: String, label: String, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}
