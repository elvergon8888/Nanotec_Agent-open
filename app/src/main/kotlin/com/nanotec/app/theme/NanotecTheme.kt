package com.nanotec.app.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nanotec.app.R

enum class ThemeMode { LIGHT, DARK, SYSTEM }

// ───────── Sistema de diseño "Material 3 Dark Technical" (nanotec_agent_design_system.md) ─────────

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8ED5FF), onPrimary = Color(0xFF00354A),
    primaryContainer = Color(0xFF38BDF8), onPrimaryContainer = Color(0xFF004965),
    secondary = Color(0xFFA4CCE6), onSecondary = Color(0xFF023449),
    secondaryContainer = Color(0xFF214B61), onSecondaryContainer = Color(0xFF92BAD4),
    tertiary = Color(0xFFFFC176), onTertiary = Color(0xFF472A00),
    tertiaryContainer = Color(0xFFF1A02B), onTertiaryContainer = Color(0xFF613B00),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1418), onBackground = Color(0xFFDEE3E8),
    surface = Color(0xFF0F1418), onSurface = Color(0xFFDEE3E8),
    surfaceDim = Color(0xFF0F1418), surfaceBright = Color(0xFF343A3E),
    surfaceContainerLowest = Color(0xFF0A0F12), surfaceContainerLow = Color(0xFF171C20),
    surfaceContainer = Color(0xFF1B2024), surfaceContainerHigh = Color(0xFF252B2E),
    surfaceContainerHighest = Color(0xFF303539),
    surfaceVariant = Color(0xFF3E484F), onSurfaceVariant = Color(0xFFBDC8D1),
    outline = Color(0xFF87929A), outlineVariant = Color(0xFF3E484F),
    inverseSurface = Color(0xFFDEE3E8), inverseOnSurface = Color(0xFF2C3135), inversePrimary = Color(0xFF00668A)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF00668A), onPrimary = Color.White,
    primaryContainer = Color(0xFF38BDF8), onPrimaryContainer = Color(0xFF004965),
    secondary = Color(0xFF3B6379), onSecondary = Color.White,
    secondaryContainer = Color(0xFFBDE5FF), onSecondaryContainer = Color(0xFF40677E),
    tertiary = Color(0xFF855300), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFF1A02B), onTertiaryContainer = Color(0xFF613B00),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF93000A),
    background = Color(0xFFF5FAFF), onBackground = Color(0xFF171C20),
    surface = Color(0xFFF5FAFF), onSurface = Color(0xFF171C20),
    surfaceDim = Color(0xFFD6DBDF), surfaceBright = Color(0xFFF5FAFF),
    surfaceContainerLowest = Color(0xFFFFFFFF), surfaceContainerLow = Color(0xFFEFF4F9),
    surfaceContainer = Color(0xFFEAEEF3), surfaceContainerHigh = Color(0xFFE4E9EE),
    surfaceContainerHighest = Color(0xFFDEE3E8),
    surfaceVariant = Color(0xFFD9E4ED), onSurfaceVariant = Color(0xFF3E484F),
    outline = Color(0xFF6E7980), outlineVariant = Color(0xFFBDC8D1),
    inverseSurface = Color(0xFF2C3135), inverseOnSurface = Color(0xFFEDF1F6), inversePrimary = Color(0xFF7BD0FF)
)

/** Colores semánticos que Material 3 no trae: estados de herramientas, conexión MCP y permisos. */
@Immutable
data class NanotecExtraColors(
    val success: Color, val onSuccess: Color, val successContainer: Color, val onSuccessContainer: Color,
    val warning: Color, val onWarning: Color, val warningContainer: Color, val onWarningContainer: Color
)

private val DarkExtras = NanotecExtraColors(
    Color(0xFF4ADE80), Color(0xFF052E16), Color(0xFF064E3B), Color(0xFFA7F3D0),
    Color(0xFFFBBF24), Color(0xFF451A03), Color(0xFF78350F), Color(0xFFFDE68A)
)
private val LightExtras = NanotecExtraColors(
    Color(0xFF16803C), Color.White, Color(0xFFBBF7D0), Color(0xFF052E16),
    Color(0xFFB45309), Color.White, Color(0xFFFDE68A), Color(0xFF451A03)
)

val LocalNanotecColors = staticCompositionLocalOf { DarkExtras }

object NanotecTheme {
    val extra: NanotecExtraColors
        @Composable @ReadOnlyComposable get() = LocalNanotecColors.current
}

// ───────── Tipografía: Red Hat Text (títulos), Instrument Sans (cuerpo), Red Hat Mono (código/telemetría) ─────────

@OptIn(ExperimentalTextApi::class)
private fun variable(res: Int, weight: Int) =
    Font(res, FontWeight(weight), variationSettings = FontVariation.Settings(FontVariation.weight(weight)))

private val HeadlineFamily = FontFamily(
    variable(R.font.red_hat_text, 500), variable(R.font.red_hat_text, 600), variable(R.font.red_hat_text, 700)
)
private val BodyFamily = FontFamily(
    variable(R.font.instrument_sans, 400), variable(R.font.instrument_sans, 500), variable(R.font.instrument_sans, 600)
)
val NanotecMono: FontFamily = FontFamily(
    variable(R.font.red_hat_mono, 400), variable(R.font.red_hat_mono, 500), variable(R.font.red_hat_mono, 600)
)

/** Telemetría y código con cifras tabulares (tokens, latencias, horas). */
object NanotecText {
    val monoMd = TextStyle(fontFamily = NanotecMono, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal)
    val monoSm = TextStyle(fontFamily = NanotecMono, fontSize = 11.sp, lineHeight = 15.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum")
}

private val NanotecTypography = Typography(
    headlineLarge = TextStyle(fontFamily = HeadlineFamily, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 30.sp, letterSpacing = (-0.25).sp),
    headlineMedium = TextStyle(fontFamily = HeadlineFamily, fontWeight = FontWeight.SemiBold, fontSize = 20.sp, lineHeight = 26.sp, letterSpacing = (-0.15).sp),
    titleLarge = TextStyle(fontFamily = HeadlineFamily, fontWeight = FontWeight.SemiBold, fontSize = 18.sp, lineHeight = 24.sp),
    titleMedium = TextStyle(fontFamily = HeadlineFamily, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    titleSmall = TextStyle(fontFamily = HeadlineFamily, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    bodyLarge = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.Normal, fontSize = 15.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.Normal, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.Normal, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.1.sp),
    labelLarge = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, lineHeight = 18.sp, letterSpacing = 0.15.sp),
    labelMedium = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.2.sp),
    labelSmall = TextStyle(fontFamily = BodyFamily, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 14.sp, letterSpacing = 0.3.sp)
)

private val NanotecShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun NanotecTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    content: @Composable () -> Unit
) {
    val dark = when (themeMode) {
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
    }
    CompositionLocalProvider(LocalNanotecColors provides (if (dark) DarkExtras else LightExtras)) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = NanotecTypography,
            shapes = NanotecShapes,
            content = content
        )
    }
}
