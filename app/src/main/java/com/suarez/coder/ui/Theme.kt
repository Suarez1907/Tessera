package com.suarez.coder.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/** Semantic colours that Material's scheme has no slot for. */
@Immutable
data class CoderColors(
    val architect: Color,
    val editor: Color,
    val cost: Color,
    val cacheGood: Color,
    val cacheMid: Color,
    val warn: Color,
    val border: Color,
    val muted: Color,
    val codeBg: Color,
    val surfaceRaised: Color,
    val accentCyan: Color,
    val pillBg: Color,
)

private val DarkCoder = CoderColors(
    architect = Color(0xFF7C9CFF),
    editor = Color(0xFFC4CBDE),
    cost = Color(0xFFE2E8F0),
    cacheGood = Color(0xFF10B981),
    cacheMid = Color(0xFFF59E0B),
    warn = Color(0xFFFB7185),
    border = Color(0xFF94A3B8).copy(alpha = 0.14f),
    muted = Color(0xFF8B95A8),
    codeBg = Color(0xFF0A0C12),
    surfaceRaised = Color(0xFF171B26),
    accentCyan = Color(0xFF22D3EE),
    pillBg = Color(0xFF1C2233),
)

private val OledCoder = DarkCoder.copy(
    border = Color(0xFF94A3B8).copy(alpha = 0.14f),
    codeBg = Color(0xFF050608),
    surfaceRaised = Color(0xFF11131A),
    pillBg = Color(0xFF161922),
)

private val LightCoder = CoderColors(
    architect = Color(0xFF2563EB),
    editor = Color(0xFF334155),
    cost = Color(0xFF0F172A),
    cacheGood = Color(0xFF059669),
    cacheMid = Color(0xFFD97706),
    warn = Color(0xFFE11D48),
    border = Color(0xFF0F172A).copy(alpha = 0.09f),
    muted = Color(0xFF64748B),
    codeBg = Color(0xFFF1F5F9),
    surfaceRaised = Color(0xFFF1F5F9),
    accentCyan = Color(0xFF0891B2),
    pillBg = Color(0xFFEEF2FF),
)

val LocalCoderColors = staticCompositionLocalOf { DarkCoder }
val LocalIsDark = staticCompositionLocalOf { true }

/** Shortcut: `coder.architect`, `coder.cost`, … */
val coder: CoderColors @Composable get() = LocalCoderColors.current

/** Monospace styles for costs, percentages, paths, tool names and code. */
object Mono {
    val body = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 19.sp, fontFeatureSettings = "tnum")
    val small = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp, fontFeatureSettings = "tnum")
    val tiny = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum")
    val micro = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 14.sp, fontFeatureSettings = "tnum")
}

private val CoderTypography = Typography(
    titleMedium = TextStyle(fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.2).sp),
    titleSmall = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.1).sp),
    bodyLarge = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.5.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.1.sp),
    labelSmall = TextStyle(fontSize = 11.sp, lineHeight = 14.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.2.sp),
)

private fun ideDark(oled: Boolean): ColorScheme {
    val bg = if (oled) Color(0xFF000000) else Color(0xFF08090D)
    val surface = if (oled) Color(0xFF0A0B10) else Color(0xFF10131C)
    val raised = if (oled) Color(0xFF131620) else Color(0xFF181C28)
    val highest = if (oled) Color(0xFF1A1E2B) else Color(0xFF202636)
    val border = Color(0xFF94A3B8).copy(alpha = 0.14f)
    return darkColorScheme(
        primary = Color(0xFF6E8EFF), onPrimary = Color(0xFF09102A),
        primaryContainer = Color(0xFF1C264A), onPrimaryContainer = Color(0xFFEAF0FF),
        secondary = Color(0xFF22D3EE), onSecondary = Color(0xFF062028),
        secondaryContainer = Color(0xFF162235), onSecondaryContainer = Color(0xFFE0F2FE),
        tertiary = Color(0xFF10B981), onTertiary = Color(0xFF04261B),
        error = Color(0xFFFB7185), onError = Color(0xFF310712),
        background = bg, onBackground = Color(0xFFF1F5F9),
        surface = surface, onSurface = Color(0xFFF1F5F9),
        surfaceVariant = raised, onSurfaceVariant = Color(0xFF9AA5BA),
        surfaceContainerLowest = bg, surfaceContainerLow = surface, surfaceContainer = surface,
        surfaceContainerHigh = raised, surfaceContainerHighest = highest,
        outline = border, outlineVariant = border,
        inverseSurface = Color(0xFFF1F5F9), inverseOnSurface = Color(0xFF0F172A),
    )
}

private val ideLight = lightColorScheme(
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    primaryContainer = Color(0xFFE0E7FF), onPrimaryContainer = Color(0xFF1E1B4B),
    secondary = Color(0xFF0891B2), onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2FE), onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = Color(0xFF059669), onTertiary = Color.White,
    error = Color(0xFFE11D48), onError = Color.White,
    background = Color(0xFFF7F8FC), onBackground = Color(0xFF0F172A),
    surface = Color.White, onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFF1F5F9), onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color(0xFFF7F8FC), surfaceContainerLow = Color.White,
    surfaceContainer = Color.White, surfaceContainerHigh = Color(0xFFF1F5F9),
    surfaceContainerHighest = Color(0xFFE2E8F0),
    outline = Color(0xFF0F172A).copy(alpha = 0.09f), outlineVariant = Color(0xFF0F172A).copy(alpha = 0.08f),
)

/** [mode]: "dark" (default IDE theme), "oled" (pure black), "light" or "system". */
@Composable
fun CoderTheme(mode: String, content: @Composable () -> Unit) {
    val dark = when (mode) {
        "light" -> false
        "system" -> isSystemInDarkTheme()
        else -> true
    }
    val oled = mode == "oled"
    val scheme = if (dark) ideDark(oled) else ideLight
    val colors = when {
        !dark -> LightCoder
        oled -> OledCoder
        else -> DarkCoder
    }
    CompositionLocalProvider(LocalCoderColors provides colors, LocalIsDark provides dark) {
        SystemBarsEffect()
        MaterialTheme(colorScheme = scheme, typography = CoderTypography, content = content)
    }
}

/** Force system bar icon contrast (white on dark, dark on light) for Activity, Dialog and Sheet windows. */
@Composable
fun SystemBarsEffect() {
    val view = LocalView.current
    if (view.isInEditMode) return
    val isDark = LocalIsDark.current
    SideEffect {
        val windows = buildList {
            (view.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window?.let { add(it) }
            view.context.findActivity()?.window?.let { add(it) }
        }.distinct()
        for (window in windows) {
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !isDark
            controller.isAppearanceLightNavigationBars = !isDark
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Short model names for the compact control bar: gemini-4-hydrogen → H4, gemini-3.8-flash → 3.8F. */
fun shortModel(model: String): String {
    val m = model.lowercase().substringAfterLast('/') // OpenRouter ids: vendor/model
    Regex("^gemini-4-([a-z])").find(m)?.let { return it.groupValues[1].uppercase() + "4" }
    Regex("^gemini-(\\d+(?:\\.\\d+)?)-(flash-lite|flash|pro)").find(m)?.let {
        val suffix = when (it.groupValues[2]) { "flash-lite" -> "FL"; "flash" -> "F"; else -> "P" }
        return it.groupValues[1] + suffix
    }
    if (m.startsWith("deepseek")) return "DS-" + m.removePrefix("deepseek-").take(6)
    return model.take(10)
}
