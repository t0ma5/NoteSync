package tomato.notes.sync.ui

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
import tomato.notes.sync.R

// The same colors as extension/style.css. Everything is flat: one background, thin lines, no rounded corners.
private val Dark = darkColorScheme(
    primary = Color(0xFFE6E6E6),
    onPrimary = Color(0xFF111111),
    background = Color(0xFF111111),
    onBackground = Color(0xFFE6E6E6),
    surface = Color(0xFF111111),
    onSurface = Color(0xFFE6E6E6),
    onSurfaceVariant = Color(0xFF8C8C8C),
    surfaceContainer = Color(0xFF1C1C1C),
    surfaceContainerHigh = Color(0xFF1C1C1C),
    outline = Color(0xFF8C8C8C),
    outlineVariant = Color(0xFF2C2C2C),
    error = Color(0xFFE08080),
    inverseSurface = Color(0xFFE6E6E6),
    inverseOnSurface = Color(0xFF111111),
    inversePrimary = Color(0xFF111111),
)

private val Light = lightColorScheme(
    primary = Color(0xFF1A1A1A),
    onPrimary = Color(0xFFFAFAFA),
    background = Color(0xFFFAFAFA),
    onBackground = Color(0xFF1A1A1A),
    surface = Color(0xFFFAFAFA),
    onSurface = Color(0xFF1A1A1A),
    onSurfaceVariant = Color(0xFF6B6B6B),
    surfaceContainer = Color(0xFFEFEFEF),
    surfaceContainerHigh = Color(0xFFEFEFEF),
    outline = Color(0xFF6B6B6B),
    outlineVariant = Color(0xFFDCDCDC),
    error = Color(0xFFB03030),
    inverseSurface = Color(0xFF1A1A1A),
    inverseOnSurface = Color(0xFFFAFAFA),
    inversePrimary = Color(0xFFFAFAFA),
)

// SIL Open Font License, see extension/fonts/OFL.txt
private val Montserrat = FontFamily(
    Font(R.font.montserrat_regular, FontWeight.Normal),
    Font(R.font.montserrat_medium, FontWeight.Medium),
    Font(R.font.montserrat_semibold, FontWeight.SemiBold),
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, spacing: Float = 0f) =
    TextStyle(fontFamily = Montserrat, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.em)

private val Type = Typography(
    headlineSmall = style(22, 30, FontWeight.Medium),
    titleLarge = style(18, 26, FontWeight.Medium),
    titleMedium = style(16, 24, FontWeight.Medium),
    bodyLarge = style(16, 24),
    bodyMedium = style(14, 21),
    bodySmall = style(13, 19),
    // For small labels in capitals
    labelLarge = style(14, 20, FontWeight.SemiBold, 0.15f),
    labelMedium = style(12, 16, FontWeight.Medium, 0.12f),
    labelSmall = style(11, 16, FontWeight.Medium, 0.1f),
)

private val Square = RoundedCornerShape(0.dp)

@Composable
fun NotesTheme(light: Boolean, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (light) Light else Dark,
        typography = Type,
        shapes = Shapes(extraSmall = Square, small = Square, medium = Square, large = Square, extraLarge = Square),
        content = content,
    )
}
