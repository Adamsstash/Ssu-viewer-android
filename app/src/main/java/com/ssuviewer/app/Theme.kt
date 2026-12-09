package com.ssuviewer.app

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import kotlin.math.max
import kotlin.math.min

/*
 * The app's looks: Light, Dark and Newspaper (ink on cream paper, serif type).
 * The PDF report always uses the light plot colours.
 */

/** Colours for the plots (android colour ints). trace: how a trace's own colour is shown on this background. */
class PlotPalette(
    val bg: Int,
    val grid: Int,
    val frame: Int,
    val axisText: Int,
    val valueText: Int,
    val unitText: Int,
    val titleText: Int,
    val labelBg: Int,
    val runFill: Int,
    val runEdge: Int,
    val cursor: Int,
    val pick: Int,
    val rule: Int,
    val serif: Boolean,
    val trace: (Int) -> Int,
)

class Look(
    val id: String,
    val dark: Boolean,
    val scheme: ColorScheme,
    val typography: Typography,
    /** Main text, softer text, labels, faint text. */
    val ink: Color,
    val soft: Color,
    val grey: Color,
    val faint: Color,
    val accent: Color,
    val red: Color,
    val divider: Color,
    val disabled: Color,
    val plot: PlotPalette,
) {
    fun trace(c: Int): Int = plot.trace(c)
}

val LocalLook = staticCompositionLocalOf { Looks.LIGHT }

object Looks {
    const val LIGHT_ID = "light"
    const val DARK_ID = "dark"
    const val PAPER_ID = "paper"
    const val PHONE_ID = "phone"

    private fun c(v: Long) = v.toInt()
    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    /** Brighter, slightly softer colours that read on a dark background. */
    fun brighten(col: Int): Int {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(col, hsv)
        hsv[1] = min(hsv[1], 0.78f) * 0.9f
        hsv[2] = max(hsv[2], 0.93f)
        return android.graphics.Color.HSVToColor(hsv)
    }

    /** Darker, muted colours, like printing ink on paper. */
    fun ink(col: Int): Int {
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(col, hsv)
        hsv[1] = hsv[1] * 0.8f
        hsv[2] = min(hsv[2], 0.6f)
        return android.graphics.Color.HSVToColor(hsv)
    }

    val PLOT_LIGHT = PlotPalette(
        bg = c(0xFFFFFFFF), grid = c(0xFFE6E8EB), frame = c(0xFFC4C9D0), axisText = c(0xFF5F6368), valueText = c(0xFF202124),
        unitText = c(0xFF80868B), titleText = c(0xFF3C4043), labelBg = argb(215, 255, 255, 255), runFill = argb(38, 29, 95, 168),
        runEdge = c(0xFF1D5FA8), cursor = c(0xFF8A8F98), pick = c(0xFF1D5FA8), rule = c(0xFFC5221F), serif = false, trace = { it },
    )

    val PLOT_DARK = PlotPalette(
        bg = c(0xFF16181B), grid = c(0xFF2C3036), frame = c(0xFF464B53), axisText = c(0xFFA4A9B0), valueText = c(0xFFE8EAED),
        unitText = c(0xFF8E939B), titleText = c(0xFFC8CCD2), labelBg = argb(205, 22, 24, 27), runFill = argb(55, 138, 180, 248),
        runEdge = c(0xFF8AB4F8), cursor = c(0xFF9AA0A6), pick = c(0xFF8AB4F8), rule = c(0xFFF28B82), serif = false, trace = ::brighten,
    )

    val PLOT_PAPER = PlotPalette(
        bg = c(0xFFFBF6EA), grid = c(0xFFE7DCC6), frame = c(0xFFB9AA8F), axisText = c(0xFF6B5F51), valueText = c(0xFF2B2520),
        unitText = c(0xFF8A7D6C), titleText = c(0xFF4A4037), labelBg = argb(220, 251, 246, 234), runFill = argb(45, 122, 78, 45),
        runEdge = c(0xFF7A4E2D), cursor = c(0xFF8A7D6C), pick = c(0xFF7A4E2D), rule = c(0xFF9E2A2B), serif = true, trace = ::ink,
    )

    private fun serif(): Typography {
        val t = Typography()
        val f = FontFamily.Serif
        return Typography(
            displayLarge = t.displayLarge.copy(fontFamily = f), displayMedium = t.displayMedium.copy(fontFamily = f),
            displaySmall = t.displaySmall.copy(fontFamily = f), headlineLarge = t.headlineLarge.copy(fontFamily = f),
            headlineMedium = t.headlineMedium.copy(fontFamily = f), headlineSmall = t.headlineSmall.copy(fontFamily = f),
            titleLarge = t.titleLarge.copy(fontFamily = f), titleMedium = t.titleMedium.copy(fontFamily = f),
            titleSmall = t.titleSmall.copy(fontFamily = f), bodyLarge = t.bodyLarge.copy(fontFamily = f),
            bodyMedium = t.bodyMedium.copy(fontFamily = f), bodySmall = t.bodySmall.copy(fontFamily = f),
            labelLarge = t.labelLarge.copy(fontFamily = f), labelMedium = t.labelMedium.copy(fontFamily = f),
            labelSmall = t.labelSmall.copy(fontFamily = f),
        )
    }

    val LIGHT = Look(
        id = LIGHT_ID, dark = false,
        scheme = lightColorScheme(
            primary = Color(0xFF1D5FA8), onPrimary = Color.White, secondary = Color(0xFF0E7C66),
            primaryContainer = Color(0xFFD6E3F6), onPrimaryContainer = Color(0xFF0B2D52),
            secondaryContainer = Color(0xFFDCE7F5), onSecondaryContainer = Color(0xFF0B2D52),
            surface = Color.White, background = Color.White,
        ),
        typography = Typography(),
        ink = Color(0xFF202124), soft = Color(0xFF3C4043), grey = Color(0xFF5F6368), faint = Color(0xFF80868B),
        accent = Color(0xFF1D5FA8), red = Color(0xFFC5221F), divider = Color(0xFFEEF0F2), disabled = Color(0xFFB0B4BA),
        plot = PLOT_LIGHT,
    )

    val DARK = Look(
        id = DARK_ID, dark = true,
        scheme = darkColorScheme(
            primary = Color(0xFF8AB4F8), onPrimary = Color(0xFF0B2D52), secondary = Color(0xFF7FD1BC),
            primaryContainer = Color(0xFF1F3A5C), onPrimaryContainer = Color(0xFFD6E3F6),
            secondaryContainer = Color(0xFF2A3644), onSecondaryContainer = Color(0xFFDCE7F5),
            background = Color(0xFF121417), onBackground = Color(0xFFE8EAED),
            surface = Color(0xFF121417), onSurface = Color(0xFFE8EAED),
            surfaceVariant = Color(0xFF2F3337), onSurfaceVariant = Color(0xFFC4C7CC),
            outline = Color(0xFF8E9196), outlineVariant = Color(0xFF44474B),
            surfaceContainerLowest = Color(0xFF0E1013), surfaceContainerLow = Color(0xFF1A1C1F),
            surfaceContainer = Color(0xFF1E2023), surfaceContainerHigh = Color(0xFF282A2D),
            surfaceContainerHighest = Color(0xFF333538), inverseSurface = Color(0xFFE8EAED), inverseOnSurface = Color(0xFF202124),
        ),
        typography = Typography(),
        ink = Color(0xFFE8EAED), soft = Color(0xFFC8CCD2), grey = Color(0xFF9AA0A6), faint = Color(0xFF80868B),
        accent = Color(0xFF8AB4F8), red = Color(0xFFF28B82), divider = Color(0xFF2C3036), disabled = Color(0xFF5F6368),
        plot = PLOT_DARK,
    )

    val PAPER = Look(
        id = PAPER_ID, dark = false,
        scheme = lightColorScheme(
            primary = Color(0xFF7A4E2D), onPrimary = Color(0xFFFFF8EC), secondary = Color(0xFF55624C),
            primaryContainer = Color(0xFFEADBC2), onPrimaryContainer = Color(0xFF3B2414),
            secondaryContainer = Color(0xFFE5DCC8), onSecondaryContainer = Color(0xFF2E2A22),
            background = Color(0xFFF6EFDF), onBackground = Color(0xFF2B2520),
            surface = Color(0xFFF6EFDF), onSurface = Color(0xFF2B2520),
            surfaceVariant = Color(0xFFE9DFCB), onSurfaceVariant = Color(0xFF51473B),
            outline = Color(0xFF8A7D6C), outlineVariant = Color(0xFFD5C8B0),
            surfaceContainerLowest = Color(0xFFFBF7EE), surfaceContainerLow = Color(0xFFF3EBDA),
            surfaceContainer = Color(0xFFEFE6D3), surfaceContainerHigh = Color(0xFFEAE0CB),
            surfaceContainerHighest = Color(0xFFE4D9C2),
        ),
        typography = serif(),
        ink = Color(0xFF2B2520), soft = Color(0xFF4A4037), grey = Color(0xFF6B5F51), faint = Color(0xFF8A7D6C),
        accent = Color(0xFF7A4E2D), red = Color(0xFF9E2A2B), divider = Color(0xFFE3D8C3), disabled = Color(0xFFB5A994),
        plot = PLOT_PAPER,
    )

    /** The look to use: "phone" follows the phone's dark-mode setting. */
    fun of(id: String, phoneDark: Boolean): Look = when (id) {
        DARK_ID -> DARK
        PAPER_ID -> PAPER
        PHONE_ID -> if (phoneDark) DARK else LIGHT
        else -> LIGHT
    }
}
