package dev.andreyneto.camerinha

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Shapes
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme

/**
 * Container tones & status tints matched directly to Munnil TV (Elvan TV Home) colors.xml.
 */
object Tones {
    val containerLow = Color(0xFF1C1C1E)      // tvos_tile / tvos_bg_top
    val containerHigh = Color(0xFF2C2C2E)     // tvos_button
    val containerHighest = Color(0xFF3A3A3C)
    val liveGreen = Color(0xFF32D74B)         // tvos_green
    val accentBlue = Color(0xFF0A84FF)        // tvos_blue
    val accentOrange = Color(0xFFFF9F0A)      // tvos_orange
    val stroke = Color(0x1AFFFFFF)            // tvos_material_stroke

    /** Behind text drawn over live video. */
    val videoScrim = Color(0xB8000000)

    /** Cards that float over the grid, where gutters and focus rings would show through a scrim. */
    val floatingCard = Color(0xD91E1E1E)      // tvos_material
    /** Exact Elvan TV Home (Munnil TV) Google TV side panel tokens. */
    val sidePanel = Color(0xFA202124)         // side_panel_bg.xml
    val sideScrim = Color(0x66000000)         // Subtle dim behind the edge-to-edge panel
    val panelText = Color(0xFFE8EAED)         // lightMain
    val panelTextDim = Color(0xFF9AA0A6)      // lightDim
    val panelFocusBg = Color(0xFFE8EAED)      // menu_highlight.xml
    val panelFocusText = Color(0xFF202124)    // darkMain
    val panelFocusDim = Color(0xFF5F6368)     // darkDim
    val panelPillIdle = Color(0x14FFFFFF)     // subtle pill rest fill for standalone buttons
}

/** TV overscan safe area (on a 960x540dp screen): text and controls stay inside it. */
object Safe {
    val horizontal = 48.dp
    val vertical = 27.dp
}

/** One focus rule everywhere: rows grow a little, buttons a bit more; video tiles never scale. */
object FocusScale {
    const val ROW = 1.025f
    const val BUTTON = 1.05f
}

/**
 * Monochrome tvOS 18 dark palette matching Munnil TV (Elvan TV Home):
 * pure black video stage, #1C1C1E / #2C2C2E surfaces, crisp white focus pill (#F2FFFFFF) with black text.
 */
private val CamerinhaColors = darkColorScheme(
    primary = Color(0xF2FFFFFF),              // tvos_button_focused
    onPrimary = Color(0xFF000000),            // tvos_label_on_focus
    primaryContainer = Color(0x33FFFFFF),     // tvos_fill_primary
    onPrimaryContainer = Color(0xFFFFFFFF),   // tvos_label_primary
    secondary = Color(0xFF0A84FF),            // tvos_blue
    onSecondary = Color(0xFFFFFFFF),
    background = Color(0xFF000000),           // tvos_bg_bottom
    onBackground = Color(0xFFFFFFFF),         // tvos_label_primary
    surface = Color(0xFF1C1C1E),              // tvos_bg_top / tvos_tile
    onSurface = Color(0xFFFFFFFF),            // tvos_label_primary
    surfaceVariant = Color(0xFF2C2C2E),       // tvos_button
    onSurfaceVariant = Color(0x80FFFFFF),     // tvos_label_secondary
    border = Color(0x1AFFFFFF),               // tvos_material_stroke
    error = Color(0xFFFF453A),                // tvos_red
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFF4A1815),
    onErrorContainer = Color(0xFFFFD8D4),
)

private val ElvanSans = FontFamily(
    Font(R.font.elvansans_regular, weight = FontWeight.Normal),
    Font(R.font.elvansans_medium, weight = FontWeight.Medium),
    Font(R.font.elvansans_bold, weight = FontWeight.Bold),
)

private fun style(size: Int, line: Int, weight: FontWeight, tracking: Float = 0f) = TextStyle(
    fontFamily = ElvanSans,
    fontWeight = weight,
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = tracking.sp,
)

private val CamerinhaTypography = Typography().let { base ->
    Typography(
        displayLarge = base.displayLarge.copy(fontFamily = ElvanSans, fontWeight = FontWeight.Bold),
        displayMedium = base.displayMedium.copy(fontFamily = ElvanSans, fontWeight = FontWeight.Bold),
        displaySmall = style(32, 38, FontWeight.Bold),
        headlineLarge = base.headlineLarge.copy(fontFamily = ElvanSans, fontWeight = FontWeight.Bold),
        headlineMedium = base.headlineMedium.copy(fontFamily = ElvanSans, fontWeight = FontWeight.Bold),
        headlineSmall = style(22, 28, FontWeight.Bold),
        titleLarge = style(20, 26, FontWeight.Bold),
        titleMedium = style(16, 22, FontWeight.Medium),
        titleSmall = style(15, 20, FontWeight.Medium),
        bodyLarge = style(14, 20, FontWeight.Normal),
        bodyMedium = style(13, 18, FontWeight.Normal),
        bodySmall = style(13, 18, FontWeight.Normal),
        labelLarge = style(15, 19, FontWeight.Medium),
        labelMedium = style(12, 16, FontWeight.Bold, tracking = 1.2f),
        labelSmall = style(12, 16, FontWeight.Bold, tracking = 1.2f),
    )
}

private val CamerinhaShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun CamerinhaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = CamerinhaColors,
        typography = CamerinhaTypography,
        shapes = CamerinhaShapes,
        content = content,
    )
}
