package com.suarez.coder.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.suarez.coder.data.AgentRole

/**
 * Tessera Spatial — Özgün Pastel & Cam Mimarisi tasarım token'ları.
 *
 * - Gruplanmış ferah tuval: `#F2F2F7` + nefes alan `#0071E3` (%10) & `#BF5AF2` (%7) aurora
 * - Kartlar: `#FFFFFF`, `22dp` köşe yuvarlaklığı, yumuşak gölge
 * - Koyu safir vurgu kartları: `#0B132B → #1C2541 → #0071E3`
 * - Pastel duotone ikon kutuları (`10dp` köşe)
 * - Özgün `TesseraFacetSwitch` metrikleri (`46dp × 24dp`, `9dp` köşe, `18dp × 16dp` squircle, `4dp` nokta)
 */
object TesseraSpatialPalette {
    val CanvasGrouped: Color = Color(0xFFF2F2F7)
    val CardSurface: Color = Color(0xFFFFFFFF)
    val CardBorder: Color = Color(0x140F172A)
    val RecessedSurface: Color = Color(0xFFE7EAF2)

    val TextPrimary: Color = Color(0xFF0F172A)
    val TextSecondary: Color = Color(0xFF5B6474)

    val AuroraBlue: Color = Color(0xFF0071E3)
    const val AuroraBlueAlpha: Float = 0.10f
    val AuroraViolet: Color = Color(0xFFBF5AF2)
    const val AuroraVioletAlpha: Float = 0.07f

    val PrimaryBlue: Color = Color(0xFF2563EB)
    val AccentAzure: Color = Color(0xFF0071E3)
    val SuccessEmerald: Color = Color(0xFF0F8A5F)
    val WarningAmber: Color = Color(0xFFD97706)
    val AlertCoral: Color = Color(0xFFE11D48)

    val SapphireDeepStart: Color = Color(0xFF0B132B)
    val SapphireDeepMid: Color = Color(0xFF1C2541)
    val SapphireDeepEnd: Color = Color(0xFF0071E3)
    val DarkSapphireGradient: List<Color> = listOf(
        SapphireDeepStart,
        SapphireDeepMid,
        SapphireDeepEnd,
    )

    // Pastel duotone ikon kutusu token'ları (emoji yasak)
    val ChatBg: Color = Color(0xFFE8F0FE)
    val ChatFg: Color = Color(0xFF2563EB)

    val BotsBg: Color = Color(0xFFE6F6EF)
    val BotsFg: Color = Color(0xFF0F8A5F)

    val CockpitBg: Color = Color(0xFFF1EAFF)
    val CockpitFg: Color = Color(0xFF6D28D9)

    val NpuBg: Color = Color(0xFFFFF2E2)
    val NpuFg: Color = Color(0xFFD97706)

    val SettingsBg: Color = Color(0xFFFCE8F1)
    val SettingsFg: Color = Color(0xFFBE185D)

    val VpsBg: Color = Color(0xFFE6F4FF)
    val VpsFg: Color = Color(0xFF0284C7)

    val VideoBg: Color = Color(0xFFFFEAE6)
    val VideoFg: Color = Color(0xFFD9482B)

    // TesseraFacetSwitch renkleri
    val SwitchOffTrackLight: Color = Color(0xFFD5DCE8)
    val SwitchOffTrackDark: Color = Color(0xFF232C3F)
    val SwitchOffDot: Color = Color(0xFF94A3B8)

    // Asistan kartı yavaş akan çok renkli ince kenar ışıması durakları
    val AssistantAuraStops: List<Color> = listOf(
        Color(0xFF2563EB),
        Color(0xFF0071E3),
        Color(0xFFBF5AF2),
        Color(0xFF0F8A5F),
        Color(0xFF2563EB),
    )
}

object TesseraSpatialShapes {
    val CardCorner = 22.dp
    val DockCorner = 22.dp
    val IconBoxCorner = 10.dp
    val SwitchTrackCorner = 9.dp
    val SwitchThumbCorner = 5.dp
    val SegmentCorner = 14.dp

    val CardShape: RoundedCornerShape = RoundedCornerShape(CardCorner)
    val DockShape: RoundedCornerShape = RoundedCornerShape(DockCorner)
    val IconBoxShape: RoundedCornerShape = RoundedCornerShape(IconBoxCorner)
    val SwitchTrackShape: RoundedCornerShape = RoundedCornerShape(SwitchTrackCorner)
    val SwitchThumbShape: RoundedCornerShape = RoundedCornerShape(SwitchThumbCorner)
    val SegmentShape: RoundedCornerShape = RoundedCornerShape(SegmentCorner)
}

object TesseraFacetSwitchMetrics {
    val TrackWidth = 46.dp
    val TrackHeight = 24.dp
    val TrackCorner = 9.dp
    val ThumbWidth = 18.dp
    val ThumbHeight = 16.dp
    val ThumbCorner = 5.dp
    val StatusDotSize = 4.dp
    val HorizontalPadding = 3.dp
}

enum class TesseraTone(
    val bgLight: Color,
    val fg: Color,
) {
    CHAT(TesseraSpatialPalette.ChatBg, TesseraSpatialPalette.ChatFg),
    BOTS(TesseraSpatialPalette.BotsBg, TesseraSpatialPalette.BotsFg),
    COCKPIT(TesseraSpatialPalette.CockpitBg, TesseraSpatialPalette.CockpitFg),
    NPU(TesseraSpatialPalette.NpuBg, TesseraSpatialPalette.NpuFg),
    SETTINGS(TesseraSpatialPalette.SettingsBg, TesseraSpatialPalette.SettingsFg),
    VPS(TesseraSpatialPalette.VpsBg, TesseraSpatialPalette.VpsFg),
    VIDEO(TesseraSpatialPalette.VideoBg, TesseraSpatialPalette.VideoFg);

    fun containerColor(isDark: Boolean): Color = if (isDark) fg.copy(alpha = 0.18f) else bgLight
}

fun roleTone(role: AgentRole): TesseraTone = when (role) {
    AgentRole.ARCHITECT -> TesseraTone.CHAT
    AgentRole.IMPLEMENTER -> TesseraTone.BOTS
    AgentRole.AGENT -> TesseraTone.COCKPIT
    AgentRole.PLANNER -> TesseraTone.VPS
    AgentRole.VERIFIER -> TesseraTone.NPU
    AgentRole.EVOLUTION -> TesseraTone.SETTINGS
}
