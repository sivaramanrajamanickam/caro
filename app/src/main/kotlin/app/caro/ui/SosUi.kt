package app.caro.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sos
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

val SosRed = Color(0xFFD50000)

@Composable
fun SosButton(vm: MainViewModel) = MapButton(Icons.Filled.Sos, "SOS", "Emergency: share my location", vm::pressSos, tint = Color.White, container = SosRed)

/** Countdown before sending (so a mis-tap can be cancelled), then a bar while live location is being shared. */
@Composable
fun SosBanner(vm: MainViewModel) {
    val count by vm.sosCountdown.collectAsState()
    val active by vm.sosActive.collectAsState()
    val status by vm.sosStatus.collectAsState()
    if (count == null && !active) return
    Surface(color = SosRed, shape = RoundedCornerShape(20.dp), shadowElevation = 12.dp, modifier = Modifier.fillMaxWidth().padding(10.dp)) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Sos, null, tint = Color.White)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (count != null) "Sending emergency location in $count…" else "Emergency: sharing your location",
                    color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (count == null) Text(status, color = Color(0xFFFFCDD2), style = MaterialTheme.typography.bodySmall)
            }
            Button(onClick = { if (count != null) vm.cancelSos() else vm.stopSos() }, colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = SosRed)) {
                Text(if (count != null) "Cancel" else "Stop", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun SosColumn(content: @Composable () -> Unit) = Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
