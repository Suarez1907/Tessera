package com.suarez.coder.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TesseraDesignTokensTest {

    @Test
    fun chatRadiiAreSixteenTwentyAndPillTwentyEight() {
        assertEquals(16.dp, TesseraRadius.Medium)
        assertEquals(20.dp, TesseraRadius.Large)
        assertEquals(28.dp, TesseraRadius.Pill)
    }

    @Test
    fun legacyCardCornerStaysAtTwentyTwoForExistingScreens() {
        assertEquals(22.dp, TesseraSpatialShapes.CardCorner)
    }

    @Test
    fun darkLadderSeparatesCanvasCardAndSheetByTone() {
        val canvas = TesseraSurfaces.canvas(isDark = true)
        val card = TesseraSurfaces.card(isDark = true)
        val elevated = TesseraSurfaces.elevated(isDark = true)
        assertNotEquals("canvas and card must differ", canvas, card)
        assertNotEquals("card and sheet must differ", card, elevated)
        assertNotEquals("canvas and sheet must differ", canvas, elevated)
    }

    @Test
    fun lightLadderSeparatesCardFromCanvasAndSheetUsesShadowNotTone() {
        // White is the top of the light tone range, so a light sheet cannot be lighter than a white card.
        // Light sheets are told apart from cards by shadow, and the composer pill adds a hairline.
        val canvas = TesseraSurfaces.canvas(isDark = false)
        val card = TesseraSurfaces.card(isDark = false)
        val elevated = TesseraSurfaces.elevated(isDark = false)
        assertNotEquals("canvas and card must differ", canvas, card)
        assertEquals("light sheet is the same white as a card", card, elevated)
    }

    @Test
    fun darkAndLightLadderTokensMatchPaletteSources() {
        assertEquals(SapphirePalette.Obsidian, TesseraSurfaces.canvas(isDark = true))
        assertEquals(TesseraSpatialPalette.CanvasGrouped, TesseraSurfaces.canvas(isDark = false))
        assertEquals(Color.White, TesseraSurfaces.elevated(isDark = false))
    }
}
