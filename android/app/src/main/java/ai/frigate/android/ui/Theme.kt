package ai.frigate.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val colors = darkColorScheme(
    primary = Color(0xFF6EA8FE),
    secondary = Color(0xFF4CD39B),
    background = Color(0xFF0F1420),
    surface = Color(0xFF171E2E),
    onPrimary = Color(0xFF08101F),
    onBackground = Color(0xFFE8ECF5),
    onSurface = Color(0xFFE8ECF5),
)

@Composable
fun FrigateTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = colors, content = content)
}
