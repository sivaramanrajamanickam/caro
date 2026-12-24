package app.caro.ui

import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallSplit
import androidx.compose.material.icons.filled.Campaign
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.ForkLeft
import androidx.compose.material.icons.filled.ForkRight
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.RampLeft
import androidx.compose.material.icons.filled.RampRight
import androidx.compose.material.icons.filled.RoundaboutLeft
import androidx.compose.material.icons.filled.Straight
import androidx.compose.material.icons.filled.TurnLeft
import androidx.compose.material.icons.filled.TurnRight
import androidx.compose.material.icons.filled.TurnSharpLeft
import androidx.compose.material.icons.filled.TurnSharpRight
import androidx.compose.material.icons.filled.TurnSlightLeft
import androidx.compose.material.icons.filled.TurnSlightRight
import androidx.compose.material.icons.filled.UTurnRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Traffic
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.caro.core.model.Lane
import app.caro.core.model.Maneuver
import app.caro.core.model.ManeuverType
import app.caro.core.nav.AlertKind
import app.caro.core.nav.Instructions
import app.caro.engine.DriveMode
import app.caro.engine.DriveUi

fun maneuverIcon(m: Maneuver?): ImageVector {
    if (m == null) return Icons.Filled.Straight
    val mod = m.modifier ?: "straight"
    return when (m.type) {
        ManeuverType.ARRIVE -> Icons.Filled.Flag
        ManeuverType.ROUNDABOUT, ManeuverType.ROTARY, ManeuverType.ROUNDABOUT_TURN -> Icons.Filled.RoundaboutLeft
        ManeuverType.FORK -> if ("left" in mod) Icons.Filled.ForkLeft else Icons.Filled.ForkRight
        ManeuverType.OFF_RAMP, ManeuverType.ON_RAMP -> if ("left" in mod) Icons.Filled.RampLeft else Icons.Filled.RampRight
        ManeuverType.MERGE -> Icons.Filled.Merge
        else -> laneIcon(mod)
    }
}

private fun laneIcon(ind: String): ImageVector = when (ind) {
    "left" -> Icons.Filled.TurnLeft
    "right" -> Icons.Filled.TurnRight
    "slight left" -> Icons.Filled.TurnSlightLeft
    "slight right" -> Icons.Filled.TurnSlightRight
    "sharp left" -> Icons.Filled.TurnSharpLeft
    "sharp right" -> Icons.Filled.TurnSharpRight
    "uturn" -> Icons.Filled.UTurnRight
    else -> Icons.Filled.Straight
}

@Composable
private fun LaneRow(lanes: List<Lane>) {
    Row(Modifier.padding(top = 8.dp).clip(RoundedCornerShape(10.dp)).background(Color(0x33000000)).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        val anyPreferred = lanes.any { it.preferred }
        lanes.forEach { l ->
            // Advised lane: bright green with a white arrow. Other lanes that work: white. Wrong lanes: faint.
            val bg = when { l.preferred -> Color(0xFF2E9E5B); l.valid && !anyPreferred -> Color.White; l.valid -> Color(0xCCFFFFFF); else -> Color(0x22FFFFFF) }
            val tint = when { l.preferred -> Color.White; l.valid -> BrandDark; else -> Color(0x88FFFFFF) }
            Box(Modifier.size(if (l.preferred) 38.dp else 34.dp).clip(RoundedCornerShape(6.dp)).background(bg), contentAlignment = Alignment.Center) {
                Icon(laneIcon(l.indications.firstOrNull() ?: "straight"), null, tint = tint, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
fun NavOverlay(d: DriveUi, following: Boolean, viewMode: ViewMode, onToggleView: () -> Unit, onRecenter: () -> Unit, onEnd: () -> Unit, onAccept: () -> Unit, onDecline: () -> Unit,
               inPip: Boolean = false, onPip: (() -> Unit)? = null, onSkipStop: (() -> Unit)? = null, onReport: (() -> Unit)? = null, sos: (@Composable () -> Unit)? = null,
               online: Boolean = true, onNearby: (() -> Unit)? = null) {
    if (inPip) { PipOverlay(d); return }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        // Sideways: keep the instruction card on the left so the road ahead stays visible.
        val wide = maxWidth > 560.dp   // sideways phones and any tablet: card left, trip bar right
        val cardWidth = if (wide) Modifier.width(minOf(maxWidth * 0.48f, 460.dp)) else Modifier.fillMaxWidth()
        Column(Modifier.statusBarsPadding().padding(10.dp).then(cardWidth)) {
            if (d.mode == DriveMode.NAVIGATING) {
                val nav = d.nav
                Surface(color = BrandDark, shape = RoundedCornerShape(22.dp), shadowElevation = 8.dp, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(maneuverIcon(nav?.nextManeuver), null, tint = Color.White, modifier = Modifier.size(56.dp))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(nav?.let { Instructions.distance(it.distanceToManeuverM) } ?: "Getting GPS…", color = Color.White,
                                    style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                                Text(nav?.nextManeuver?.let { Instructions.text(it) } ?: "Head towards the highlighted route", color = Color(0xFFDCE7FF),
                                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        val lanes = nav?.lanes?.ifEmpty { null } ?: nav?.nextManeuver?.lanes.orEmpty()
                        if (lanes.isNotEmpty() && (nav?.distanceToManeuverM ?: 9999.0) < 1500) LaneRow(lanes)
                    }
                }
                nav?.thenManeuver?.takeIf { (nav.nextManeuver?.let { m -> it.distanceAlongM - m.distanceAlongM } ?: 9999.0) < 300 }?.let { then ->
                    Surface(color = Brand, shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp), modifier = Modifier.padding(start = 14.dp)) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("Then", color = Color.White, style = MaterialTheme.typography.labelLarge)
                            Spacer(Modifier.width(6.dp)); Icon(maneuverIcon(then), null, tint = Color.White, modifier = Modifier.size(22.dp))
                        }
                    }
                }
            } else {
                Surface(color = Color(0xFF8E24AA), shape = RoundedCornerShape(22.dp), shadowElevation = 8.dp, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.FiberManualRecord, null, tint = Color(0xFFFF5252))
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text("Recording drive", color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                            Text("Navigate with any app. CARO learns each road's real travel time.", color = Color(0xFFF3E5F5), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
            // Pre-alerts: lane changes, sharp bends, slow traffic, re-routes.
            // The banner keeps showing its last text while it slides away (the alert itself is already cleared by then;
            // reading d.banner during the exit animation was the crash in the 18 Dec test drive).
            val shown = d.banner?.takeIf { it.kind in setOf(AlertKind.LANE, AlertKind.BEND, AlertKind.TRAFFIC, AlertKind.REROUTE, AlertKind.REPORT) }
            var lastBanner by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(shown) }
            if (shown != null) lastBanner = shown
            AnimatedVisibility(shown != null, enter = slideInVertically(), exit = slideOutVertically()) {
                val b = shown ?: lastBanner ?: return@AnimatedVisibility
                val (bg, icon) = when (b.kind) {
                    AlertKind.BEND -> Color(0xFFF28705) to Icons.Filled.Warning
                    AlertKind.TRAFFIC -> Color(0xFFE5462E) to Icons.Filled.Traffic
                    AlertKind.LANE -> Color(0xFF00897B) to Icons.Filled.CallSplit
                    AlertKind.REPORT -> Color(0xFFC62828) to Icons.Filled.Campaign
                    else -> Color(0xFF37474F) to Icons.Filled.CallSplit
                }
                Surface(color = bg, shape = RoundedCornerShape(16.dp), shadowElevation = 6.dp, modifier = Modifier.padding(top = 8.dp).fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(icon, null, tint = Color.White); Spacer(Modifier.width(10.dp))
                        Text(b.text, color = Color.White, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                    }
                }
            }
            d.suggestion?.let { s ->
                Card(Modifier.padding(top = 8.dp).fillMaxWidth(), shape = RoundedCornerShape(18.dp), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(8.dp)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("Faster route available", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Good)
                        Text(s.reason, style = MaterialTheme.typography.bodyMedium)
                        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = onAccept, colors = ButtonDefaults.buttonColors(containerColor = Good)) { Text("Switch") }
                            FilledTonalButton(onClick = onDecline) { Text("Keep current") }
                        }
                    }
                }
            }
        }

        // The map buttons. Sideways: a column down the right edge, so the middle of the screen (the car) stays clear.
        val buttons: @Composable () -> Unit = {
                // Small floating window, so you can use WhatsApp/music and still see the next turn.
                sos?.invoke()
                // Report (accident, jam, police...): first of two taps.
                if (onReport != null) MapButton(Icons.Filled.Campaign, "Report", "Report something on the road", onReport, tint = Color(0xFFE5462E))
                // Petrol, food, coffee, mosques... ahead on the way (and "Other" to search any stop): picked one becomes a stop.
                if (onNearby != null) MapButton(Icons.Filled.LocalGasStation, "Nearby", "Petrol, food, coffee, mosques on the way", onNearby, tint = Color(0xFFF57C00))
                // Small floating window, so you can use WhatsApp/music and still see the next turn.
                if (onPip != null) MapButton(Icons.Filled.PictureInPictureAlt, "Mini", "Small floating window", onPip)
                if (!following) MapButton(Icons.Filled.MyLocation, "Centre", "Re-centre on the car", onRecenter)
                // Cycle the view: 3D driving view -> flat heading-up -> north-up.
                MapButton(viewMode.icon(), viewMode.word(), "Map view: ${viewMode.word()}, tap to change", onToggleView)
            }
        if (wide) Column(Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { buttons() }
        // Trip bar: full width at the bottom upright; sideways it sits under the instruction card on the left.
        Column(Modifier.align(if (wide) Alignment.BottomStart else Alignment.BottomCenter).then(if (wide) cardWidth.padding(start = 10.dp) else Modifier.fillMaxWidth())) {
            if (!wide) Row(Modifier.align(Alignment.End).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) { buttons() }
            // Heading to a stop on the way: say so clearly, with where the trip goes next and a way to skip it.
            if (d.mode == DriveMode.NAVIGATING && d.stopIcon != null) {
                Surface(shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp), color = Color(0xFFFFF3E0), shadowElevation = 6.dp,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp)) {
                    Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(d.stopIcon, style = MaterialTheme.typography.titleLarge)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("Stop: ${d.destinationName.orEmpty()}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold,
                                color = Color(0xFF6D3A00), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            d.stopThen?.let { Text("Then on to $it", style = MaterialTheme.typography.labelMedium, color = Color(0xFF8A5A2B), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        if (onSkipStop != null) androidx.compose.material3.TextButton(onClick = onSkipStop) { Text("Skip", color = Color(0xFFB45309), fontWeight = FontWeight.Bold) }
                    }
                }
            }
            Surface(shape = if (wide) RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp) else RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp), shadowElevation = 12.dp) {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 18.dp, vertical = 12.dp)) {
                    if (d.rechecking) LinearProgressIndicator(Modifier.fillMaxWidth().height(3.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            if (d.mode == DriveMode.NAVIGATING) {
                                val nav = d.nav
                                val remaining = nav?.remainingS ?: d.route?.predictedS ?: 0.0
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(mins(remaining), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Good)
                                    Spacer(Modifier.width(10.dp))
                                    // Green: online. Red: no internet, the map and guidance run from the route's saved copy.
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(if (online) Color(0xFF2E9E5B) else Color(0xFFE53935))
                                        .semantics { contentDescription = if (online) "Online" else "Offline, using the saved map" })
                                }
                                Text("${clock(System.currentTimeMillis() + (remaining * 1000).toLong())} · ${"%.1f".format((nav?.remainingM ?: d.route?.route?.distanceM ?: 0.0) / 1000)} km" +
                                    (if (d.stopsLeft > 0) " · ${d.stopsLeft} more stop${if (d.stopsLeft > 1) "s" else ""}" else "") +
                                    (d.tollLeftSen?.takeIf { it > 0 }?.let { " · Toll RM ${"%.2f".format(it / 100.0)}" } ?: ""),
                                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(nav?.currentRoad?.ifBlank { null } ?: d.destinationName.orEmpty(), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            } else {
                                val mins = ((System.currentTimeMillis() - d.startedMs) / 60_000).toInt()
                                Text("$mins min · ${"%.1f".format(d.recordedKm)} km", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                                Text("GPS accuracy ${d.lastFix?.accuracyM?.toInt() ?: "--"} m", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        val kmhNow = ((d.lastFix?.speedMps ?: 0.0) * 3.6).toInt()
                        val over = d.speedLimitKmh != null && kmhNow > d.speedLimitKmh + 5
                        d.speedLimitKmh?.let { lim ->
                            // Malaysian-style limit sign: red ring, black number.
                            Box(Modifier.size(44.dp).clip(CircleShape).background(Color(0xFFD32F2F)).padding(5.dp).clip(CircleShape).background(Color.White)
                                .semantics { contentDescription = "Speed limit $lim" }, contentAlignment = Alignment.Center) {
                                Text("$lim", color = Color.Black, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleSmall)
                            }
                            Spacer(Modifier.width(6.dp))
                        }
                        Box(Modifier.size(58.dp).clip(CircleShape).background(if (over) Color(0xFFD32F2F) else MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("$kmhNow", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = if (over) Color.White else Color.Unspecified)
                                Text("km/h", style = MaterialTheme.typography.labelSmall, color = if (over) Color.White else Color.Unspecified)
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Button(onClick = onEnd, colors = ButtonDefaults.buttonColors(containerColor = Bad), shape = RoundedCornerShape(14.dp)) { Text(if (d.mode == DriveMode.RECORDING) "Stop" else "End") }
                    }
                    d.lightAhead?.let { (m, w) ->
                        // Learned from drives through this light at this hour.
                        val wait = when {
                            w <= 0 -> " · learning its timing"
                            w < 8 -> " · usually green"
                            w >= 90 -> " · usually ~${(w + 30) / 60} min wait now"
                            else -> " · usually ~${(w + 4) / 5 * 5} s wait now"
                        }
                        Text("🚦 Traffic light in ${(m + 24) / 25 * 25} m$wait", style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium, color = Color(0xFFE65100), modifier = Modifier.padding(top = 4.dp))
                    }
                    d.lastCheckSummary?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp)) }
                }
            }
        }
    }
}

/** Tiny layout for the floating window: next turn, distance and time left only. */
@Composable
private fun PipOverlay(d: DriveUi) {
    val nav = d.nav
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Surface(color = if (d.mode == DriveMode.RECORDING) Color(0xFF8E24AA) else BrandDark, shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp),
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (d.mode == DriveMode.NAVIGATING) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(maneuverIcon(nav?.nextManeuver), null, tint = Color.White, modifier = Modifier.size(36.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(nav?.let { Instructions.distance(it.distanceToManeuverM) } ?: "GPS…", color = Color.White,
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    d.banner?.takeIf { it.kind == AlertKind.LANE }?.let {
                        Text(it.text, color = Color(0xFFB2DFDB), style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    val remaining = nav?.remainingS ?: d.route?.predictedS ?: 0.0
                    Text(mins(remaining), color = Color(0xFFDCE7FF), style = MaterialTheme.typography.labelMedium)
                } else {
                    Text("Recording", color = Color.White, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text("${"%.1f".format(d.recordedKm)} km", color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
