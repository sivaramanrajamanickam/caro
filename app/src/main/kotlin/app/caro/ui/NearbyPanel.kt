package app.caro.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EvStation
import androidx.compose.material.icons.filled.Fastfood
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalConvenienceStore
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.Mosque
import androidx.compose.material.icons.filled.Weekend
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.caro.core.places.PoiCategory
import app.caro.core.places.PoiHit

/** Our own look for each kind of place (not the companies' logos): an icon on a colour. */
object PoiLook {
    fun icon(c: PoiCategory): ImageVector = when (c) {
        PoiCategory.FUEL -> Icons.Filled.LocalGasStation
        PoiCategory.EV -> Icons.Filled.EvStation
        PoiCategory.FOOD -> Icons.Filled.Fastfood
        PoiCategory.COFFEE -> Icons.Filled.LocalCafe
        PoiCategory.MART -> Icons.Filled.LocalConvenienceStore
        PoiCategory.MOSQUE -> Icons.Filled.Mosque
        PoiCategory.REST -> Icons.Filled.Weekend
    }

    fun categoryHex(c: PoiCategory): String = when (c) {
        PoiCategory.FUEL -> "#F57C00"; PoiCategory.EV -> "#00897B"; PoiCategory.FOOD -> "#E53935"
        PoiCategory.COFFEE -> "#6D4C41"; PoiCategory.MART -> "#1E88E5"; PoiCategory.MOSQUE -> "#2E7D32"; PoiCategory.REST -> "#5E35B1"
    }

    /** Shown on the map inside the coloured dot. */
    fun emoji(c: PoiCategory): String = when (c) {
        PoiCategory.FUEL -> "⛽"; PoiCategory.EV -> "⚡"; PoiCategory.FOOD -> "🍔"; PoiCategory.COFFEE -> "☕"
        PoiCategory.MART -> "🛒"; PoiCategory.MOSQUE -> "🕌"; PoiCategory.REST -> "🅿"
    }

    /** Brand id (from the places file) -> name shown and brand colour. */
    private val brands = mapOf(
        "petronas" to ("Petronas" to "#00A19C"), "shell" to ("Shell" to "#DD1D21"), "petron" to ("Petron" to "#0033A0"),
        "caltex" to ("Caltex" to "#E2231A"), "bhp" to ("BHPetrol" to "#0072BC"), "five" to ("Five" to "#F7941D"), "buraq" to ("Buraqoil" to "#1B5E20"),
        "mcd" to ("McDonald's" to "#DA291C"), "kfc" to ("KFC" to "#A3080C"), "subway" to ("Subway" to "#008C15"), "bk" to ("Burger King" to "#D62300"),
        "pizzahut" to ("Pizza Hut" to "#C8102E"), "dominos" to ("Domino's" to "#006491"), "texas" to ("Texas Chicken" to "#E31837"),
        "aw" to ("A&W" to "#F47920"), "marrybrown" to ("Marrybrown" to "#E2231A"), "secretrecipe" to ("Secret Recipe" to "#222222"),
        "nandos" to ("Nando's" to "#D71920"), "sushiking" to ("Sushi King" to "#E60012"), "sukiya" to ("Sukiya" to "#D7000F"),
        "wingstop" to ("Wingstop" to "#00573F"), "4fingers" to ("4Fingers" to "#111111"), "kenny" to ("Kenny Rogers" to "#B5121B"),
        "papparich" to ("PappaRich" to "#7B1F21"),
        "zus" to ("ZUS Coffee" to "#1F3B8C"), "starbucks" to ("Starbucks" to "#00704A"), "tealive" to ("Tealive" to "#5B2C83"),
        "gigi" to ("Gigi Coffee" to "#F06292"), "bask" to ("Bask Bear" to "#8D6E63"), "kenangan" to ("Kopi Kenangan" to "#6B3E26"),
        "coffeebean" to ("Coffee Bean" to "#4E2A84"), "oldtown" to ("OldTown" to "#8B5A2B"), "chagee" to ("Chagee" to "#1D1D1B"),
        "mixue" to ("Mixue" to "#E60012"), "richiamo" to ("Richiamo" to "#3E2723"), "luckin" to ("Luckin" to "#0022AB"),
        "timhortons" to ("Tim Hortons" to "#C8102E"), "chatime" to ("Chatime" to "#6A1B9A"),
        "familymart" to ("FamilyMart" to "#0096D6"), "7eleven" to ("7-Eleven" to "#F37021"), "kkmart" to ("KK Mart" to "#E30613"),
        "99speedmart" to ("99 Speedmart" to "#E4002B"), "mynews" to ("myNEWS" to "#E30613"), "cheers" to ("Cheers" to "#00A651"),
        "mesra" to ("Kedai Mesra" to "#00A19C"),
    )

    fun brandName(id: String): String? = brands[id]?.first
    /** Known brands have their colour; chains found by the monthly job get a steady colour from their name. */
    fun hex(c: PoiCategory, brand: String): String = brands[brand]?.second
        ?: if (brand.startsWith("x")) AUTO[Math.floorMod(brand.hashCode(), AUTO.size)] else categoryHex(c)
    private val AUTO = listOf("#C62828", "#AD1457", "#6A1B9A", "#283593", "#00695C", "#2E7D32", "#EF6C00", "#4E342E", "#37474F", "#D84315")
    fun color(c: PoiCategory, brand: String) = Color(android.graphics.Color.parseColor(hex(c, brand)))

    /** The map's icon for a category: the emoji, drawn into a bitmap (the coloured dot under it is a map layer). */
    fun bitmap(c: PoiCategory, density: Float): Bitmap {
        val size = (18 * density).toInt().coerceAtLeast(16)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size * 0.72f; textAlign = Paint.Align.CENTER }
        val y = size / 2f - (p.descent() + p.ascent()) / 2f
        Canvas(bmp).drawText(emoji(c), size / 2f, y, p)
        return bmp
    }
}

@Composable
fun PoiBadge(c: PoiCategory, brand: String, sizeDp: Int = 40) {
    Box(Modifier.size(sizeDp.dp).clip(CircleShape).background(PoiLook.color(c, brand)), contentAlignment = Alignment.Center) {
        Icon(PoiLook.icon(c), null, tint = Color.White, modifier = Modifier.size((sizeDp * 0.58f).dp))
    }
}

/**
 * The "Nearby" panel. First: a tile per kind of place. Then: the nearest ones (on a route: the next ones ahead, in the
 * order you'll reach them, with the extra time), nearest first. Tap one to go there (while driving: added as a stop).
 * Closes by itself if nothing is picked.
 */
@Composable
fun NearbyPanel(
    category: PoiCategory?, hits: List<PoiHit>, loading: Boolean, onRoute: Boolean, hasData: Boolean,
    onCategory: (PoiCategory) -> Unit, onPick: (PoiHit) -> Unit, onBack: () -> Unit, onOther: (() -> Unit)?, onClose: () -> Unit,
) {
    LaunchedEffect(category, hits) { kotlinx.coroutines.delay(if (category == null) 12_000 else 25_000); onClose() }
    Surface(shape = RoundedCornerShape(24.dp), shadowElevation = 12.dp, modifier = Modifier.fillMaxWidth().padding(10.dp)) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (category != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to kinds of place") }
                Text(if (category == null) (if (onRoute) "Find along the way" else "Find nearby") else category.label + (if (onRoute) " ahead" else " nearby"),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close") }
            }
            if (category == null) {
                if (!hasData) Text("Place list is downloading (needs internet once).", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 6.dp))
                val tiles: List<Pair<PoiCategory?, String>> = PoiCategory.entries.map { it to it.label } + (if (onOther != null) listOf(null to "Other") else emptyList())
                tiles.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { (c, label) ->
                            val col = c?.let { Color(android.graphics.Color.parseColor(PoiLook.categoryHex(it))) } ?: MaterialTheme.colorScheme.primary
                            Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).background(col.copy(alpha = 0.12f))
                                .clickable { if (c != null) onCategory(c) else onOther?.invoke() }.padding(vertical = 10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(Modifier.size(44.dp).clip(CircleShape).background(col), contentAlignment = Alignment.Center) {
                                    Icon(c?.let { PoiLook.icon(it) } ?: Icons.Filled.AddLocationAlt, null, tint = Color.White, modifier = Modifier.size(26.dp))
                                }
                                Spacer(Modifier.height(5.dp))
                                Text(label, style = MaterialTheme.typography.labelMedium, textAlign = TextAlign.Center, maxLines = 1)
                            }
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            } else when {
                loading -> Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                hits.isEmpty() -> Text(if (onRoute) "None found within 1.5 km of your route in the next 80 km." else "None found within 30 km.",
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 14.dp))
                else -> Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    hits.forEachIndexed { i, h ->
                        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).clickable { onPick(h) }
                            .background(if (i == 0) PoiLook.color(h.poi.category, h.poi.brand).copy(alpha = 0.10f) else Color.Transparent)
                            .padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${i + 1}", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, modifier = Modifier.width(18.dp))
                            PoiBadge(h.poi.category, h.poi.brand, 38)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                val brand = PoiLook.brandName(h.poi.brand) ?: h.poi.brandName.ifBlank { null }
                                Text(brand ?: h.poi.name.ifBlank { h.poi.category.label }, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (brand != null && h.poi.name.isNotBlank() && h.poi.name != brand)
                                    Text(h.poi.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(km(h.aheadM ?: h.distanceM) + if (h.aheadM != null) " ahead" else "", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                Text(if (h.aheadM != null) "+${(h.detourS / 60).toInt().coerceAtLeast(1)} min · ${km(h.offsetM)} off" else "${(h.detourS / 60).toInt().coerceAtLeast(1)} min",
                                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun km(m: Double) = if (m < 1000) "${(m / 10).toInt() * 10} m" else "%.1f km".format(m / 1000)
