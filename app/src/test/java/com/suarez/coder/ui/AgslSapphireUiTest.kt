package com.suarez.coder.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.ui.shader.AgslQualityMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class AgslSapphireUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun settingsScreenReadsAndUpdatesAgslQualityMode() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext())
        vm.settings.agslQualityMode = AgslQualityMode.FULL_120HZ
        compose.setContent {
            CoderTheme("dark") {
                SettingsScreen(vm) {}
            }
        }
        compose.onNodeWithText("AGSL Görsel Motor Kalitesi").assertIsDisplayed()
        compose.onNodeWithText("Pil Tasarrufu 0 FPS").performClick()
        compose.waitForIdle()
        assertEquals(AgslQualityMode.POWER_SAVE_0FPS, vm.settings.agslQualityMode)

        compose.onNodeWithText("Dengeli 60Hz").performClick()
        compose.waitForIdle()
        assertEquals(AgslQualityMode.BALANCED_60HZ, vm.settings.agslQualityMode)
    }

    @Test
    fun botsScreenShowsParallelSlotsTelemetryAndFilters() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext())
        compose.setContent {
            CoderTheme("dark") {
                BotsScreen(vm = vm, onOpenChatSession = {}, onOpenSettings = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("5 Paralel Bot Telemetrisi").assertIsDisplayed()
        compose.onNode(hasText("Tümü", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("Aktif", substring = true)).assertIsDisplayed()
    }

    @Test
    fun cockpitScreenDisplaysVpsAndBalanceSapphireCards() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext())
        compose.setContent {
            CoderTheme("dark") {
                CockpitScreen(vm = vm, onOpenSettings = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Kokpit").assertIsDisplayed()
        compose.onNodeWithText("Canlı VPS & LSP Kokpiti").assertIsDisplayed()
        compose.onNodeWithText("Canlı API Bakiyeleri & Anahtar Havuzu").assertIsDisplayed()
        compose.onNodeWithText("AGSL Sapphire Studio Motoru").assertIsDisplayed()
    }

    @Test
    fun diffViewerSupportsReplaceLinesAndCollapsibleFileHeaders() {
        val files = diffFilesFor(
            "replace_lines",
            JSONObject()
                .put("path", "app/src/Main.kt")
                .put("start_line", 10)
                .put("end_line", 11)
                .put("new_lines", "val studio = \"Sapphire\"\nprintln(studio)"),
        )
        assertNotNull(files)
        compose.setContent {
            CoderTheme("dark") {
                DiffViewer(files = files!!, onDismiss = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Diff").assertIsDisplayed()
        compose.onNodeWithText("app/src/Main.kt").assertIsDisplayed()
        compose.onNodeWithText("+ val studio = \"Sapphire\"").assertIsDisplayed()

        // Collapse file block
        compose.onNodeWithText("app/src/Main.kt").performClick()
        compose.waitForIdle()
    }
}
