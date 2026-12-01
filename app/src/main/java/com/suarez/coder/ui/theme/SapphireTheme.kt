package com.suarez.coder.ui.theme

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Tessera Obsidian & Sapphire Studio — "Sıfır Çerçeve Gürültüsü" OLED odaklı tasarım sistemi.
 *
 * Derinliği çizgiyle değil ton farkı (#06080D -> #0F1420 -> #171E2E) + yumuşak ortam ışığı +
 * bol nefes alanıyla sağlar.
 */
object SapphirePalette {
    // Tessera Obsidian OLED yüzeyleri
    val Obsidian: Color = Color(0xFF06080D)
    val Panel: Color = Color(0xFF0F1420)
    val Glass: Color = Color(0xFF0F1420)
    val Interactive: Color = Color(0xFF171E2E)
    val UserBubble: Color = Color(0xFF1A2438)
    val SpecularRim: Color = Color(0x0FFFFFFF) // #FFFFFF @ 6%
    val TextPrimary: Color = Color(0xFFF2F5FA)
    val TextSecondary: Color = Color(0x8CF2F5FA) // 55% sakin ikincil hiyerarşi

    // Safir & Zümrüt & Şampanya aksanları
    val SapphireAccent: Color = Color(0xFF38BDF8)
    val SapphireIris: Color = Color(0xFF818CF8)
    val SapphireGlow: Color = Color(0xFFA5E1FF)
    val EmeraldLive: Color = Color(0xFF10B981)
    val ChampagneGold: Color = Color(0xFFFBBF24)
}

/** Eşmerkezli (concentric) köşe seti: 24 / 16 / 10 dp. */
object SapphireShapes {
    val LargeCorner = 24.dp
    val MediumCorner = 16.dp
    val SmallCorner = 10.dp

    val LargeShape: RoundedCornerShape = RoundedCornerShape(LargeCorner)
    val MediumShape: RoundedCornerShape = RoundedCornerShape(MediumCorner)
    val SmallShape: RoundedCornerShape = RoundedCornerShape(SmallCorner)

    val RowShape: RoundedCornerShape = LargeShape
    val CardShape: RoundedCornerShape = MediumShape
    val ChipShape: RoundedCornerShape = SmallShape
}

/** JetBrains Mono tabanlı sayısal/kod tipografisi; tabular figures (`tnum`). */
object SapphireType {
    val base: TextStyle = TextStyle(
        fontFamily = TesseraFonts.Mono,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = SapphirePalette.TextPrimary,
    )

    val numericStyle: TextStyle = base.copy(fontFeatureSettings = "tnum")

    val label: TextStyle = TextStyle(
        fontFamily = TesseraFonts.Body,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = SapphirePalette.TextSecondary,
    )

    val title: TextStyle = TextStyle(
        fontFamily = TesseraFonts.Display,
        fontSize = 18.sp,
        lineHeight = 24.sp,
        color = SapphirePalette.TextPrimary,
    )
}

/** Hareket sabitleri: snappy (0.82 / 420) ve soft (0.90 / 260). */
object SapphireMotion {
    val snappy: SpringSpec<Float> = spring(dampingRatio = 0.82f, stiffness = 420f)
    val soft: SpringSpec<Float> = spring(dampingRatio = 0.90f, stiffness = 260f)
}

/** Minimal, derlenebilir Tessera Obsidian renk şeması. */
@Composable
fun SapphireColorScheme(): ColorScheme = darkColorScheme(
    primary = SapphirePalette.SapphireAccent,
    onPrimary = SapphirePalette.Obsidian,
    secondary = SapphirePalette.SapphireIris,
    onSecondary = SapphirePalette.Obsidian,
    tertiary = SapphirePalette.SapphireGlow,
    onTertiary = SapphirePalette.Obsidian,
    background = SapphirePalette.Obsidian,
    onBackground = SapphirePalette.TextPrimary,
    surface = SapphirePalette.Panel,
    onSurface = SapphirePalette.TextPrimary,
    surfaceVariant = SapphirePalette.Interactive,
    onSurfaceVariant = SapphirePalette.TextSecondary,
    outline = SapphirePalette.SpecularRim,
)
