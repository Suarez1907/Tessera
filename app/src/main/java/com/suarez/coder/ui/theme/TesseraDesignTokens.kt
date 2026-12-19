package com.suarez.coder.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Shared corner radii for the chat surfaces (empty state, composer, starter chips, cards).
 *
 * The older Spatial tokens ([TesseraSpatialShapes]) keep their 22dp card corner for the existing screens.
 * New chat surfaces use these values so the composer and empty state share one radius family.
 */
object TesseraRadius {
    /** Inline cards, starter chips, and small tiles. */
    val Medium = 16.dp

    /** Hero tiles, sheets, and tray surfaces around the composer. */
    val Large = 20.dp

    /** Composer pill. Large enough that a single-line field reads as a capsule. */
    val Pill = 28.dp

    val MediumShape: RoundedCornerShape = RoundedCornerShape(Medium)
    val LargeShape: RoundedCornerShape = RoundedCornerShape(Large)
    val PillShape: RoundedCornerShape = RoundedCornerShape(Pill)
}

/**
 * Tonal surface ladder: canvas < card < elevated sheet.
 *
 * Each step is a fill change, not a stroke, so layers separate by tone in both themes.
 * The dark values reuse [SapphirePalette]; the light values reuse [TesseraSpatialPalette].
 */
object TesseraSurfaces {
    fun canvas(isDark: Boolean): Color =
        if (isDark) SapphirePalette.Obsidian else TesseraSpatialPalette.CanvasGrouped

    fun card(isDark: Boolean): Color =
        if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface

    /**
     * Bottom sheets, the composer pill, and floating menus.
     * Dark: one step above the card. Light: pure white, the same as a card. Light sheets rely on shadow for lift,
     * because no tone is lighter than white.
     */
    fun elevated(isDark: Boolean): Color =
        if (isDark) SapphirePalette.Interactive else Color.White

    /** Hairline for cards that need an edge in light mode. Dark mode uses the specular rim instead. */
    fun hairline(isDark: Boolean): Color =
        if (isDark) SapphirePalette.SpecularRim else TesseraSpatialPalette.CardBorder
}
