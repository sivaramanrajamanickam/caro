package app.caro.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Navigation
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.ViewInAr
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Round map button with an icon and a small word under it; readable in day and night themes. */
@Composable
fun MapButton(icon: ImageVector, label: String, description: String, onClick: () -> Unit, tint: Color = MaterialTheme.colorScheme.primary,
              container: Color = MaterialTheme.colorScheme.surface) {
    Surface(shape = RoundedCornerShape(18.dp), color = container, shadowElevation = 6.dp,
        modifier = Modifier.size(56.dp).semantics { contentDescription = description }.clickable(onClick = onClick)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(icon, null, tint = tint, modifier = Modifier.size(24.dp))
            Text(label, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        }
    }
}

fun ViewMode.icon(): ImageVector = when (this) {
    ViewMode.DRIVE_3D -> Icons.Filled.ViewInAr
    ViewMode.HEADING_UP -> Icons.Filled.Navigation
    ViewMode.NORTH_UP -> Icons.Filled.Explore
}

fun ViewMode.word(): String = when (this) {
    ViewMode.DRIVE_3D -> "3D"
    ViewMode.HEADING_UP -> "2D"
    ViewMode.NORTH_UP -> "North"
}

val FreeMapIcon: ImageVector get() = Icons.Filled.PanTool
