package com.suarez.coder.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.R
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.ui.shader.AgslQualityMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import androidx.compose.runtime.CompositionLocalProvider
import com.suarez.coder.ui.LocalDeveloperTelemetry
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
            CompositionLocalProvider(LocalDeveloperTelemetry provides true) {
                CoderTheme("oled") {
                    CockpitScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Kokpit").assertIsDisplayed()
        compose.onNode(hasText("0 FPS · IDLE", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Canlı VPS & LSP Kokpiti").assertIsDisplayed()
        compose.onNodeWithText("Canlı API Bakiyeleri & Anahtar Havuzu").assertIsDisplayed()
        compose.onNodeWithText("Gelişmiş Telemetri").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("AGSL Sapphire Studio Motoru").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun tesseraBrandingAndProviderDotsAreVisibleInSettings() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("Tessera", ctx.getString(R.string.app_name))
        val vm = ChatViewModel(ctx as android.app.Application)
        compose.setContent {
            CoderTheme("oled") {
                SettingsScreen(vm) {}
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Tessera").assertIsDisplayed()
        listOf("Gemini", "DeepSeek", "OpenRouter", "Claude", "Qwen", "NVIDIA", "GitHub").forEach { provider ->
            compose.onNodeWithText(provider).assertIsDisplayed()
        }
    }

    @Test
    fun chatScreenCollapsesIntermediateDebugStepsIntoSingleCapsule() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext())
        vm.settings.defaultRepo = "Suarez1907/coder"
        vm.messages.clear()
        val tc = ToolCall("c1", "github_read_file", JSONObject().put("path", "Main.kt"))
        vm.messages.addAll(
            listOf(
                ChatMessage.User("Ana dosyayı incele"),
                ChatMessage.RouteInfo("Decision 1 → Mimar Modu • 1000 ms", "detay", "COMPLEX_ARCHITECT", false),
                ChatMessage.ContextBlock("TURN-0 context", "TURN-0"),
                ChatMessage.Notice("🗺 Repo haritası: 40 dosya", "detay"),
                ChatMessage.Assistant("", listOf(tc)),
                ChatMessage.ToolResult("c1", tc.name, "ok"),
                ChatMessage.Assistant("Ana dosya temiz."),
            ),
        )
        compose.setContent {
            CoderTheme("oled") {
                ChatScreen(vm = vm, onOpenSettings = {})
            }
        }
        compose.waitForIdle()
        compose.onNode(hasText("coder", substring = true)).assertIsDisplayed()
        compose.onNode(hasText("✦ 4 adımda çözüldü", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Ana dosya temiz.").assertIsDisplayed()
        compose.onNode(hasText("✦ 4 adımda çözüldü", substring = true)).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("github_read_file").assertIsDisplayed()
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
