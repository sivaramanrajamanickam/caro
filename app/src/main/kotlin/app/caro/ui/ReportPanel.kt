package app.caro.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CarCrash
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Flood
import androidx.compose.material.icons.filled.LocalPolice
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.caro.core.score.ReportKind

fun reportIcon(k: ReportKind): ImageVector = when (k) {
    ReportKind.JAM -> Icons.Filled.Traffic
    ReportKind.ACCIDENT -> Icons.Filled.CarCrash
    ReportKind.FLOOD -> Icons.Filled.Flood
    ReportKind.POLICE -> Icons.Filled.LocalPolice
    ReportKind.SPEEDCAM -> Icons.Filled.PhotoCamera
    ReportKind.HAZARD -> Icons.Filled.Warning
}

fun reportColor(k: ReportKind) = Color(android.graphics.Color.parseColor(reportColorHex(k)))

/**
 * Second (and last) tap of a report: six big tiles. The place was already pinned on the first tap
 * (the report button), so a report made while driving lands where you saw it, not 200 m later.
 * Closes by itself after 10 seconds if nothing is picked.
 */
@Composable
fun ReportPanel(onPick: (ReportKind) -> Unit, onClose: () -> Unit) {
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(10_000); onClose() }
    Surface(shape = RoundedCornerShape(24.dp), shadowElevation = 12.dp, modifier = Modifier.fillMaxWidth().padding(10.dp)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("What's on the road here?", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Cancel report") }
            }
            ReportKind.entries.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { k ->
                        Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(reportColor(k).copy(alpha = 0.12f)).clickable { onPick(k) }.padding(vertical = 12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(48.dp).clip(CircleShape).background(reportColor(k)), contentAlignment = Alignment.Center) {
                                Icon(reportIcon(k), null, tint = Color.White, modifier = Modifier.size(28.dp))
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(k.label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center, maxLines = 1)
                        }
                    }
                }
            }
            Text("Pinned where you were when you tapped Report. Live reports last 48 hours; speed cameras are kept.",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
        }
    }
}
