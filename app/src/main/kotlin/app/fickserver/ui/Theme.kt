package app.fickserver.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.fickserver.R

val Ink = Color(0xFF12201C)

private val Familjen = FontFamily(
    Font(R.font.familjen_regular, FontWeight.Normal),
    Font(R.font.familjen_medium, FontWeight.Medium),
    Font(R.font.familjen_semibold, FontWeight.SemiBold),
    Font(R.font.familjen_bold, FontWeight.Bold),
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, spacing: Float = 0f) =
    TextStyle(fontFamily = Familjen, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = spacing.em)

private val type = Typography(
    displaySmall = style(40, 42, FontWeight.Bold, -0.03f),
    headlineLarge = style(34, 38, FontWeight.Bold, -0.025f),
    headlineMedium = style(28, 32, FontWeight.Bold, -0.02f),
    headlineSmall = style(24, 28, FontWeight.Bold, -0.015f),
    titleLarge = style(20, 24, FontWeight.Bold, -0.01f),
    titleMedium = style(18, 24, FontWeight.SemiBold),
    titleSmall = style(16, 22, FontWeight.SemiBold),
    bodyLarge = style(17, 25),
    bodyMedium = style(16, 22),
    bodySmall = style(14, 19),
    labelLarge = style(16, 20, FontWeight.SemiBold),
    labelMedium = style(14, 18, FontWeight.Medium),
    labelSmall = style(13, 16, FontWeight.Medium),
)

// Appens egna ytor är neutrala. Starka färger betyder alltid att en server är igång.
private val light = lightColorScheme(
    primary = Ink, onPrimary = Color.White,
    primaryContainer = Color(0xFFD5DEDA), onPrimaryContainer = Ink,
    secondary = Color(0xFF52645D), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDDE5E1), onSecondaryContainer = Ink,
    background = Color(0xFFEFF3F1), onBackground = Ink,
    surface = Color(0xFFEFF3F1), onSurface = Ink, onSurfaceVariant = Color(0xFF52645D),
    surfaceVariant = Color(0xFFDDE5E1),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White, surfaceContainer = Color.White,
    surfaceContainerHigh = Color.White, surfaceContainerHighest = Color(0xFFDDE5E1),
    outline = Color(0xFF75877F), outlineVariant = Color(0xFFD5DEDA),
    error = Color(0xFFB3261E), onError = Color.White,
)
private val dark = darkColorScheme(
    primary = Color(0xFFE6EFEB), onPrimary = Ink,
    primaryContainer = Color(0xFF2A3833), onPrimaryContainer = Color(0xFFE6EFEB),
    secondary = Color(0xFF9DB0A8), onSecondary = Ink,
    secondaryContainer = Color(0xFF2A3833), onSecondaryContainer = Color(0xFFE6EFEB),
    background = Color(0xFF0D1412), onBackground = Color(0xFFE6EFEB),
    surface = Color(0xFF0D1412), onSurface = Color(0xFFE6EFEB), onSurfaceVariant = Color(0xFF9DB0A8),
    surfaceVariant = Color(0xFF2A3833),
    surfaceContainerLowest = Color(0xFF0D1412), surfaceContainerLow = Color(0xFF18221F), surfaceContainer = Color(0xFF18221F),
    surfaceContainerHigh = Color(0xFF1E2A26), surfaceContainerHighest = Color(0xFF2A3833),
    outline = Color(0xFF75877F), outlineVariant = Color(0xFF2A3833),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
)

@Composable
fun FickserverTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = if (isSystemInDarkTheme()) dark else light,
    typography = type,
    shapes = Shapes(large = RoundedCornerShape(24.dp), extraLarge = RoundedCornerShape(28.dp)),
    content = content,
)
