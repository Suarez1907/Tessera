package com.suarez.coder.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraFonts
import com.suarez.coder.ui.theme.TesseraMaterialTypography
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTypographyTokens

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

private val OledCoder = CoderColors(
    architect = Color(0xFF7C9CFF),
    editor = Color(0xFFC4CBDE),
    cost = Color(0xFFE2E8F0),
    cacheGood = SapphirePalette.EmeraldLive,
    cacheMid = Color(0xFFF59E0B),
    warn = Color(0xFFFB7185),
    border = Color.White.copy(alpha = 0.06f),
    muted = Color(0xFFF2F5FA).copy(alpha = TesseraTypographyTokens.SECONDARY_ALPHA),
    codeBg = Color(0xFF0B0F19),
    surfaceRaised = SapphirePalette.Panel,
    accentCyan = SapphirePalette.SapphireAccent,
    pillBg = SapphirePalette.Interactive,
)

private val DarkCoder = OledCoder.copy(
    codeBg = Color(0xFF0D121E),
    surfaceRaised = Color(0xFF121826),
    pillBg = Color(0xFF1A2234),
)

private val LightCoder = CoderColors(
    architect = TesseraSpatialPalette.PrimaryBlue,
    editor = Color(0xFF334155),
    cost = TesseraSpatialPalette.TextPrimary,
    cacheGood = TesseraSpatialPalette.SuccessEmerald,
    cacheMid = TesseraSpatialPalette.WarningAmber,
    warn = TesseraSpatialPalette.AlertCoral,
    border = TesseraSpatialPalette.CardBorder,
    muted = TesseraSpatialPalette.TextSecondary,
    codeBg = Color(0xFFEEF1F7),
    surfaceRaised = Color(0xFFE9EDF5),
    accentCyan = TesseraSpatialPalette.AccentAzure,
    pillBg = TesseraSpatialPalette.ChatBg,
)

val LocalCoderColors = staticCompositionLocalOf { OledCoder }
val LocalIsDark = staticCompositionLocalOf { true }

/** Shortcut: `coder.architect`, `coder.cost`, … */
val coder: CoderColors @Composable get() = LocalCoderColors.current

/** JetBrains Mono styles strictly for code blocks, diffs, paths, and tabular (`tnum`) numeric metrics. */
object Mono {
    val body = TextStyle(fontFamily = TesseraFonts.Mono, fontSize = 13.sp, lineHeight = 19.sp, fontFeatureSettings = "tnum")
    val small = TextStyle(fontFamily = TesseraFonts.Mono, fontSize = 12.sp, lineHeight = 17.sp, fontFeatureSettings = "tnum")
    val tiny = TextStyle(fontFamily = TesseraFonts.Mono, fontSize = 11.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum")
    val micro = TextStyle(fontFamily = TesseraFonts.Mono, fontSize = 10.sp, lineHeight = 14.sp, fontFeatureSettings = "tnum")
}

/** The same small sizes in the app's normal typeface, for words and numbers people read. [Mono] is for code, paths and ids. */
object Plain {
    val small = TextStyle(fontFamily = TesseraFonts.Body, fontSize = 13.sp, lineHeight = 18.sp, fontFeatureSettings = "tnum")
    val tiny = TextStyle(fontFamily = TesseraFonts.Body, fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum")
    val micro = TextStyle(fontFamily = TesseraFonts.Body, fontSize = 11.sp, lineHeight = 15.sp, fontFeatureSettings = "tnum")
}

private fun ideDark(oled: Boolean): ColorScheme {
    val bg = if (oled) SapphirePalette.Obsidian else Color(0xFF090C14)
    val surface = if (oled) SapphirePalette.Panel else Color(0xFF111724)
    val raised = if (oled) SapphirePalette.Interactive else Color(0xFF192133)
    val highest = if (oled) SapphirePalette.UserBubble else Color(0xFF202A40)
    val border = Color.White.copy(alpha = 0.06f)
    return darkColorScheme(
        primary = SapphirePalette.SapphireAccent, onPrimary = SapphirePalette.Obsidian,
        primaryContainer = SapphirePalette.UserBubble, onPrimaryContainer = Color(0xFFEAF0FF),
        secondary = SapphirePalette.SapphireIris, onSecondary = Color(0xFF061028),
        secondaryContainer = SapphirePalette.Interactive, onSecondaryContainer = Color(0xFFE0F2FE),
        tertiary = SapphirePalette.EmeraldLive, onTertiary = Color(0xFF04261B),
        error = Color(0xFFFB7185), onError = Color(0xFF310712),
        background = bg, onBackground = SapphirePalette.TextPrimary,
        surface = surface, onSurface = SapphirePalette.TextPrimary,
        surfaceVariant = raised, onSurfaceVariant = Color(0xFFF2F5FA).copy(alpha = TesseraTypographyTokens.SECONDARY_ALPHA),
        surfaceContainerLowest = bg, surfaceContainerLow = surface, surfaceContainer = surface,
        surfaceContainerHigh = raised, surfaceContainerHighest = highest,
        outline = border, outlineVariant = border,
        inverseSurface = SapphirePalette.TextPrimary, inverseOnSurface = SapphirePalette.Obsidian,
    )
}

private val ideLight = lightColorScheme(
    primary = TesseraSpatialPalette.PrimaryBlue, onPrimary = Color.White,
    primaryContainer = TesseraSpatialPalette.ChatBg, onPrimaryContainer = Color(0xFF1E3A8A),
    secondary = TesseraSpatialPalette.AccentAzure, onSecondary = Color.White,
    secondaryContainer = TesseraSpatialPalette.VpsBg, onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = TesseraSpatialPalette.SuccessEmerald, onTertiary = Color.White,
    error = TesseraSpatialPalette.AlertCoral, onError = Color.White,
    background = TesseraSpatialPalette.CanvasGrouped, onBackground = TesseraSpatialPalette.TextPrimary,
    surface = TesseraSpatialPalette.CardSurface, onSurface = TesseraSpatialPalette.TextPrimary,
    surfaceVariant = TesseraSpatialPalette.RecessedSurface, onSurfaceVariant = TesseraSpatialPalette.TextSecondary,
    surfaceContainerLowest = TesseraSpatialPalette.CanvasGrouped, surfaceContainerLow = TesseraSpatialPalette.CardSurface,
    surfaceContainer = TesseraSpatialPalette.CardSurface, surfaceContainerHigh = TesseraSpatialPalette.RecessedSurface,
    surfaceContainerHighest = Color(0xFFDCE2EE),
    outline = TesseraSpatialPalette.CardBorder, outlineVariant = Color(0xFF0F172A).copy(alpha = 0.06f),
)

/** [mode]: "spatial" (Tessera Spatial Pastel varsayılan), "oled", "dark", "light" veya "system". */
@Composable
fun CoderTheme(mode: String, content: @Composable () -> Unit) {
    val dark = when (mode) {
        "spatial", "light" -> false
        "system" -> isSystemInDarkTheme()
        else -> true
    }
    val oled = mode == "oled" || (mode != "dark" && dark)
    val scheme = if (dark) ideDark(oled) else ideLight
    val colors = when {
        !dark -> LightCoder
        oled -> OledCoder
        else -> DarkCoder
    }
    CompositionLocalProvider(LocalCoderColors provides colors, LocalIsDark provides dark) {
        SystemBarsEffect()
        MaterialTheme(colorScheme = scheme, typography = TesseraMaterialTypography, content = content)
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

private const val SHORT_MODEL_CHARS = 22

/** Bedrock ids name the region, the vendor and a revision around the model: us.amazon.nova-2-lite-v1:0. */
private val BEDROCK_PREFIX = Regex("^((us|eu|apac|global)\\.)?[a-z]+\\.(?=[a-z])")
private val REVISION = Regex("(-\\d{8})?(-v\\d+(:\\d+)?)?(:free)?$")
private val SPLIT_VERSION = Regex("(?<=[a-z]-)(\\d)-(\\d{1,2})(?=-|$)")
private val PARTS = Regex("[a-z]\\d+[a-z]?")
private val IN_CAPITALS = setOf("gpt", "glm", "vl", "oss")
private val SPELLED = mapOf("deepseek" to "DeepSeek", "openai" to "OpenAI", "minimax" to "MiniMax")

/** What people call a model: us.amazon.ergo-1.0 -> Ergo 1.0, claude-opus-5-6 -> Opus 5.6, gemini-3.8-flash -> Gemini 3.8 Flash. */
fun shortModel(model: String): String {
    // OpenRouter ids: vendor/model
    val bare = model.lowercase().substringAfterLast('/').replace(BEDROCK_PREFIX, "").replace(REVISION, "").removePrefix("claude-")
    val words =
        bare.replace(SPLIT_VERSION, "$1.$2").split('-').filter { it.isNotEmpty() }.map { word ->
            when {
                word in IN_CAPITALS || word.first().isDigit() || PARTS.matches(word) -> word.uppercase()
                else -> SPELLED[word] ?: word.replaceFirstChar(Char::uppercase)
            }
        }
    val name = words.joinToString(" ").replace(Regex("^GPT "), "GPT-")
    if (name.length <= SHORT_MODEL_CHARS) return name
    return name.take(SHORT_MODEL_CHARS + 1).substringBeforeLast(' ').take(SHORT_MODEL_CHARS)
}
