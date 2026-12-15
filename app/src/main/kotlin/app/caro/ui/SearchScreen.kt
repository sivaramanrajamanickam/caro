package app.caro.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.StarOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.caro.core.geo.LatLng
import app.caro.data.FavoritePlace
import app.caro.data.RecentPlace
import app.caro.net.PlaceResult

@Composable
fun PlaceBadge(icon: PlaceIcon, size: Int = 40) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(icon.color.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
        Icon(icon.icon, null, tint = icon.color, modifier = Modifier.size((size * 0.55).dp))
    }
}

fun distanceLabel(m: Double?): String = when {
    m == null -> ""
    m < 1000 -> "${(m / 10).toInt() * 10} m"
    m < 10_000 -> "%.1f km".format(m / 1000)
    else -> "${(m / 1000).toInt()} km"
}

@Composable
fun SearchScreen(
    vm: MainViewModel,
    favorites: List<FavoritePlace>,
    recents: List<RecentPlace>,
    onBack: () -> Unit,
    onPickOnMap: () -> Unit,
) {
    val s by vm.search.collectAsState()
    val focus = remember { FocusRequester() }
    var editing by remember { mutableStateOf<FavoritePlace?>(null) }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().imePadding()) {
        Surface(shadowElevation = 3.dp, shape = RoundedCornerShape(28.dp), modifier = Modifier.padding(12.dp).fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { vm.clearSearch(); onBack() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                TextField(
                    value = s.query, onValueChange = vm::query, singleLine = true,
                    placeholder = { Text("Where to?") },
                    modifier = Modifier.weight(1f).focusRequester(focus),
                    colors = TextFieldDefaults.colors(focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { vm.query(s.query) }),
                )
                if (s.loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                if (s.query.isNotEmpty()) IconButton(onClick = { vm.query("") }) { Icon(Icons.Filled.Close, "Clear") }
            }
        }

        LazyColumn(Modifier.fillMaxSize()) {
            if (s.query.length < 2) {
                item {
                    Text("Saved places", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 8.dp))
                    LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(favorites, key = { it.id }) { f ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp).clip(RoundedCornerShape(16.dp))
                                .clickable { vm.choose(Destination(f.label, f.address, LatLng(f.lat, f.lon))) }.padding(6.dp)) {
                                PlaceBadge(PlaceIcons.of(f.icon), 52)
                                Spacer(Modifier.height(6.dp))
                                Text(f.label, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("Edit", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.clickable { editing = f })
                            }
                        }
                        item {
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp).padding(6.dp)) {
                                Box(Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Filled.Add, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Spacer(Modifier.height(6.dp))
                                Text("Add", style = MaterialTheme.typography.labelLarge)
                                Text("tap ☆ Save", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth().clickable { onPickOnMap() }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Map, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text("Choose on map", style = MaterialTheme.typography.bodyLarge)
                            Text("Long-press anywhere on the map", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    Row(Modifier.fillMaxWidth().clickable {
                        val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString().orEmpty()
                        if (clip.isBlank()) vm.toast("Copy a Google Maps / Waze link or an address first, then tap here.") else vm.handleShared(clip)
                    }.padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ContentPaste, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(16.dp))
                        Column {
                            Text("Paste a link or address", style = MaterialTheme.typography.bodyLarge)
                            Text("From Google Maps, Waze, WhatsApp or a website. Or use Share > CARO in those apps.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider()
                }
                if (recents.isNotEmpty()) item {
                    Text("Recent", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 20.dp, top = 14.dp, bottom = 4.dp))
                }
                items(recents, key = { "r${it.id}" }) { r ->
                    ResultRow(Icons.Filled.History, r.name, r.address, null,
                        onClick = { vm.choose(Destination(r.name, r.address, LatLng(r.lat, r.lon))) },
                        onStar = { editing = FavoritePlace(label = r.name, icon = "star", lat = r.lat, lon = r.lon, address = r.address) })
                }
            } else {
                s.error?.let { e -> item { Text(e, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(20.dp)) } }
                if (!s.loading && s.results.isEmpty() && s.error == null) item {
                    Text("No places found. Try another spelling, or long-press on the map.", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(20.dp))
                }
                items(s.results, key = { "${it.name}${it.position}" }) { r ->
                    ResultRow(Icons.Filled.Place, r.name, listOf(r.address, r.kind.replace('_', ' ')).filter { it.isNotBlank() }.joinToString(" · "), r.distanceM,
                        onClick = { vm.choose(Destination(r.name, r.address, r.position)) },
                        onStar = { editing = FavoritePlace(label = r.name, icon = guessIcon(r), lat = r.position.lat, lon = r.position.lon, address = r.address) })
                }
            }
            item { Spacer(Modifier.height(40.dp)) }
        }
    }

    editing?.let { f ->
        FavoriteDialog(f, onDismiss = { editing = null }, onSave = { vm.saveFavorite(it); editing = null },
            onDelete = if (f.id != 0L) ({ vm.deleteFavorite(f.id); editing = null }) else null)
    }
}

private fun guessIcon(r: PlaceResult) = when (r.kind) {
    "school", "university", "college", "kindergarten" -> "school"
    "hospital", "clinic", "doctors", "pharmacy" -> "hospital"
    "restaurant", "fast_food", "food_court" -> "food"
    "cafe" -> "cafe"
    "mall", "supermarket", "marketplace", "convenience" -> "shop"
    "place_of_worship" -> "worship"
    "fuel" -> "fuel"
    "park" -> "park"
    "aerodrome" -> "airport"
    else -> "star"
}

@Composable
private fun ResultRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, subtitle: String, distanceM: Double?, onClick: () -> Unit, onStar: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(start = 20.dp, end = 8.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(38.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(14.dp))
        // Long names are cut short; a small arrow appears so the full name/address can be shown, and tapped again to shrink.
        var expanded by remember(title, subtitle) { mutableStateOf(false) }
        var cut by remember(title, subtitle) { mutableStateOf(false) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = if (expanded) 6 else 1, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (it.hasVisualOverflow) cut = true })
            if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (expanded) 8 else 2, overflow = TextOverflow.Ellipsis,
                onTextLayout = { if (it.hasVisualOverflow) cut = true })
        }
        if (cut || expanded) IconButton(onClick = { expanded = !expanded }) {
            Icon(if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore, if (expanded) "Show less" else "Show full name", tint = MaterialTheme.colorScheme.primary)
        }
        if (distanceM != null) Text(distanceLabel(distanceM), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        // Clearly labelled "Save" button so everyone can see they can keep this place.
        Column(Modifier.padding(start = 6.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onStar)
            .background(Color(0xFFFFB300).copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Outlined.StarOutline, "Save place", tint = Color(0xFFFFB300), modifier = Modifier.size(22.dp))
            Text("Save", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFFFB300))
        }
    }
}

@Composable
fun FavoriteDialog(initial: FavoritePlace, onDismiss: () -> Unit, onSave: (FavoritePlace) -> Unit, onDelete: (() -> Unit)?) {
    var label by remember { mutableStateOf(initial.label) }
    var icon by remember { mutableStateOf(initial.icon) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.id == 0L) "Save place" else "Edit place") },
        text = {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlaceBadge(PlaceIcons.of(icon), 48)
                    Spacer(Modifier.width(12.dp))
                    OutlinedTextField(label, { label = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                Text(initial.address, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp, bottom = 10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("home" to "Home", "work" to "Work").forEach { (k, l) ->
                        androidx.compose.material3.FilterChip(selected = icon == k, onClick = { icon = k; label = l }, label = { Text(l) },
                            leadingIcon = { Icon(PlaceIcons.of(k).icon, null, Modifier.size(18.dp)) })
                    }
                }
                Spacer(Modifier.height(8.dp))
                LazyVerticalGrid(GridCells.Fixed(6), modifier = Modifier.height(150.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(PlaceIcons.all, key = { it.key }) { pi ->
                        Box(Modifier.size(40.dp).clip(CircleShape)
                            .background(if (pi.key == icon) pi.color else pi.color.copy(alpha = 0.12f))
                            .clickable { icon = pi.key }, contentAlignment = Alignment.Center) {
                            Icon(pi.icon, pi.label, tint = if (pi.key == icon) Color.White else pi.color, modifier = Modifier.size(22.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = label.isNotBlank(), onClick = { onSave(initial.copy(label = label.trim(), icon = icon)) }) { Text("Save") } },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
