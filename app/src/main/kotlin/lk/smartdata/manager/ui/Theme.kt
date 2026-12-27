package lk.smartdata.manager.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import lk.smartdata.core.ConnectionId

/** Colours that carry data. Each connection keeps its hue everywhere; status hues are never reused. */
@Immutable
data class DataColors(
    val router1: Color, val router2: Color, val mobile: Color,
    val good: Color, val warning: Color, val critical: Color,
    val grid: Color, val axis: Color, val track: Color,
) {
    fun of(id: ConnectionId) = when (id) {
        ConnectionId.ROUTER_1 -> router1
        ConnectionId.ROUTER_2 -> router2
        ConnectionId.MOBILE -> mobile
    }
}

private val lightData = DataColors(
    router1 = Color(0xFF257DE0), router2 = Color(0xFFF47230), mobile = Color(0xFF00B894),
    good = Color(0xFF0AAC23), warning = Color(0xFFFBB315), critical = Color(0xFFDC3C3D),
    grid = Color(0xFFE7E7E7), axis = Color(0xFFC2C2C2), track = Color(0xFFEDEFF2),
)
private val darkData = lightData.copy(
    router1 = Color(0xFF338CED), router2 = Color(0xFFE76624), mobile = Color(0xFF00A888),
    grid = Color(0xFF303030), axis = Color(0xFF474747), track = Color(0xFF2C2E31),
)

val LocalDataColors = staticCompositionLocalOf { lightData }

private val lightScheme = lightColorScheme(
    primary = Color(0xFF1757AC), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE9FB), onPrimaryContainer = Color(0xFF0B2F63),
    secondaryContainer = Color(0xFFDCE9FB), onSecondaryContainer = Color(0xFF0B2F63),
    background = Color(0xFFF6F7F9), onBackground = Color(0xFF191919),
    surface = Color(0xFFF6F7F9), onSurface = Color(0xFF191919), onSurfaceVariant = Color(0xFF5C5F64),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFEFF1F4), surfaceContainerHighest = Color(0xFFE7E9ED),
    outline = Color(0xFF85888D), outlineVariant = Color(0xFFDADCE0),
)
private val darkScheme = darkColorScheme(
    primary = Color(0xFF84B9F3), onPrimary = Color(0xFF08264F),
    primaryContainer = Color(0xFF12335F), onPrimaryContainer = Color(0xFFCCE3FD),
    secondaryContainer = Color(0xFF12335F), onSecondaryContainer = Color(0xFFCCE3FD),
    background = Color(0xFF0E0F11), onBackground = Color(0xFFEFEFEF),
    surface = Color(0xFF0E0F11), onSurface = Color(0xFFEFEFEF), onSurfaceVariant = Color(0xFFA5A8AD),
    surfaceContainerLowest = Color(0xFF191919), surfaceContainerLow = Color(0xFF191919), surfaceContainer = Color(0xFF191919),
    surfaceContainerHigh = Color(0xFF232527), surfaceContainerHighest = Color(0xFF2C2E31),
    outline = Color(0xFF8A8D92), outlineVariant = Color(0xFF36393D),
)

@Composable
fun SmartDataTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalDataColors provides if (dark) darkData else lightData) {
        MaterialTheme(colorScheme = if (dark) darkScheme else lightScheme, content = content)
    }
}
