package com.suarez.coder.ui.theme

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Sapphire Studio — OLED odaklı tasarım sistemi.
 *
 * Bu dosya mevcut [Theme] / Theme.kt akışını değiştirmez; yalnızca
 * Sapphire Studio yüzeyleri için bağımsız sabitler sağlar.
 */
object SapphirePalette {
    // OLED yüzeyleri
    val Obsidian: Color = Color(0xFF07090E)
    val Panel: Color = Color(0xFF0D111B)
    val Glass: Color = Color(0xFF0F1522)
    val TextPrimary: Color = Color(0xFFF2F5FA)
    val TextSecondary: Color = Color(0xFF94A3B8)

    // Safir aksanları
    val SapphireAccent: Color = Color(0xFF38BDF8)
    val SapphireIris: Color = Color(0xFF818CF8)
    val SapphireGlow: Color = Color(0xFFA5E1FF)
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

/** Monospace tabanlı tipografi; sayısal hizalama için tabular figures. */
object SapphireType {
    val base: TextStyle = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = SapphirePalette.TextPrimary,
    )

    val numericStyle: TextStyle = base.copy(fontFeatureSettings = "tnum")

    val label: TextStyle = base.copy(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        color = SapphirePalette.TextSecondary,
    )

    val title: TextStyle = base.copy(
        fontSize = 18.sp,
        lineHeight = 24.sp,
    )
}

/** Hareket sabitleri: snappy (0.82 / 420) ve soft (0.90 / 260). */
object SapphireMotion {
    val snappy: SpringSpec<Float> = spring(dampingRatio = 0.82f, stiffness = 420f)
    val soft: SpringSpec<Float> = spring(dampingRatio = 0.90f, stiffness = 260f)
}

/** Minimal, derlenebilir Sapphire Studio renk şeması. */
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
    surfaceVariant = SapphirePalette.Glass,
    onSurfaceVariant = SapphirePalette.TextSecondary,
    outline = SapphirePalette.TextSecondary,
)
