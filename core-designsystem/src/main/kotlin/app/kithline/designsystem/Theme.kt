package app.kithline.designsystem

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Plum = Color(0xFF43337F)
private val Amber = Color(0xFFF2A541)

private val Light = lightColorScheme(
    primary = Plum,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE6DEFF),
    onPrimaryContainer = Color(0xFF170A4D),
    secondary = Color(0xFF7D5700),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFFFDEA6),
    onSecondaryContainer = Color(0xFF271900),
    tertiary = Color(0xFF00696E),
    background = Color(0xFFFDF8FF),
    surface = Color(0xFFFDF8FF),
    surfaceVariant = Color(0xFFE6E0EC),
    surfaceContainer = Color(0xFFF2ECF5),
    surfaceContainerHigh = Color(0xFFECE6F0),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFCABEFF),
    onPrimary = Color(0xFF2B1A67),
    primaryContainer = Color(0xFF423280),
    onPrimaryContainer = Color(0xFFE6DEFF),
    secondary = Amber,
    onSecondary = Color(0xFF422C00),
    secondaryContainer = Color(0xFF5F4100),
    onSecondaryContainer = Color(0xFFFFDEA6),
    tertiary = Color(0xFF4CD9E0),
    background = Color(0xFF121017),
    surface = Color(0xFF121017),
    surfaceVariant = Color(0xFF47454F),
    surfaceContainer = Color(0xFF1F1C25),
    surfaceContainerHigh = Color(0xFF29262F),
)

/** Colour of the recording indicator; the same in both themes so that it always reads as "recording". */
val RecordingRed = Color(0xFFD32F2F)

@Composable
fun KithlineTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

internal val supportsEdgeToEdge get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
