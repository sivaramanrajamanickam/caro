package app.caro.ui

import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FamilyRestroom
import androidx.compose.material.icons.filled.FitnessCenter
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.LocalHospital
import androidx.compose.material.icons.filled.Park
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Restaurant
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Work
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

val Brand = Color(0xFF1565F0)
val BrandDark = Color(0xFF0B3FA8)
val Good = Color(0xFF1E9E5A)
val Warn = Color(0xFFF28705)
val Bad = Color(0xFFE5462E)

private val Light = lightColorScheme(
    primary = Brand, onPrimary = Color.White, primaryContainer = Color(0xFFDCE7FF), onPrimaryContainer = BrandDark,
    secondary = Color(0xFF00897B), secondaryContainer = Color(0xFFCDEFEA), tertiary = Color(0xFFFFB300),
    background = Color(0xFFF6F8FC), surface = Color.White, surfaceVariant = Color(0xFFEEF2F8), onSurfaceVariant = Color(0xFF4A5568),
    outline = Color(0xFFCBD5E1),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF8AB4FF), onPrimary = Color(0xFF002D6E), primaryContainer = Color(0xFF0B3FA8), onPrimaryContainer = Color(0xFFDCE7FF),
    secondary = Color(0xFF6FD6C6), background = Color(0xFF0F1420), surface = Color(0xFF161C2A), surfaceVariant = Color(0xFF232B3D),
)

@Composable
fun CaroTheme(theme: String = "auto", content: @Composable () -> Unit) {
    val dark = when (theme) { "day" -> false; "night" -> true; else -> isSystemInDarkTheme() }
    // Big screens (tablets, foldables, large phones in landscape): scale everything up a little so buttons and
    // text aren't tiny, and let screens cap panel widths with [panelWidth].
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val scale = when { cfg.smallestScreenWidthDp >= 840 -> 1.25f; cfg.smallestScreenWidthDp >= 600 -> 1.15f; else -> 1f }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
        androidx.compose.ui.unit.Density(density.density * scale, density.fontScale)) {
        MaterialTheme(colorScheme = if (dark) Dark else Light) {
            // A Surface sets the right text colour for everything inside (fixes black text on a dark background).
            androidx.compose.material3.Surface(color = MaterialTheme.colorScheme.background, modifier = androidx.compose.ui.Modifier.fillMaxSize(), content = content)
        }
    }
}

/** Icons people can pick for a saved place. */
data class PlaceIcon(val key: String, val label: String, val icon: ImageVector, val color: Color)

object PlaceIcons {
    val all = listOf(
        PlaceIcon("home", "Home", Icons.Filled.Home, Color(0xFF1565F0)),
        PlaceIcon("work", "Work", Icons.Filled.Work, Color(0xFF6D4C41)),
        PlaceIcon("school", "School", Icons.Filled.School, Color(0xFF7B1FA2)),
        PlaceIcon("family", "Family", Icons.Filled.FamilyRestroom, Color(0xFFD81B60)),
        PlaceIcon("food", "Food", Icons.Filled.Restaurant, Color(0xFFEF6C00)),
        PlaceIcon("cafe", "Cafe", Icons.Filled.LocalCafe, Color(0xFF8D6E63)),
        PlaceIcon("shop", "Shopping", Icons.Filled.ShoppingCart, Color(0xFF00897B)),
        PlaceIcon("gym", "Gym", Icons.Filled.FitnessCenter, Color(0xFF455A64)),
        PlaceIcon("hospital", "Clinic", Icons.Filled.LocalHospital, Color(0xFFE53935)),
        PlaceIcon("worship", "Worship", Icons.Filled.AccountBalance, Color(0xFF2E7D32)),
        PlaceIcon("park", "Park", Icons.Filled.Park, Color(0xFF43A047)),
        PlaceIcon("fuel", "Fuel", Icons.Filled.LocalGasStation, Color(0xFFF9A825)),
        PlaceIcon("airport", "Airport", Icons.Filled.Flight, Color(0xFF0277BD)),
        PlaceIcon("sport", "Sport", Icons.Filled.SportsSoccer, Color(0xFF558B2F)),
        PlaceIcon("pets", "Pets", Icons.Filled.Pets, Color(0xFF795548)),
        PlaceIcon("heart", "Loved", Icons.Filled.Favorite, Color(0xFFC2185B)),
        PlaceIcon("star", "Star", Icons.Filled.Star, Color(0xFFFFB300)),
        PlaceIcon("pin", "Place", Icons.Filled.Place, Color(0xFF546E7A)),
    )
    fun of(key: String) = all.firstOrNull { it.key == key } ?: all.last()
}

/** On wide screens, panels (route list, search bar, trip bar) stay a comfortable width instead of stretching edge to edge. */
@Composable
fun androidx.compose.ui.Modifier.panelWidth(): androidx.compose.ui.Modifier {
    val w = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp
    val dens = androidx.compose.ui.platform.LocalDensity.current.density /
        androidx.compose.ui.platform.LocalContext.current.resources.displayMetrics.density
    val widthDp = w / dens   // screen width in our (possibly scaled) dp
    return if (widthDp >= 600) this.then(androidx.compose.ui.Modifier.width(minOf(widthDp * 0.55f, 560f).dp)) else this.then(androidx.compose.ui.Modifier.fillMaxWidth())
}
