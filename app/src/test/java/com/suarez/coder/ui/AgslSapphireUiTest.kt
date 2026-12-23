package com.suarez.coder.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.BuildConfig
import com.suarez.coder.R
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.ui.LocalDeveloperTelemetry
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
        compose.onNodeWithTag("settings_page_LOOK").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Arka plan hareketi").assertIsDisplayed()
        compose.onNodeWithText("Kapalı").performClick()
        compose.waitForIdle()
        assertEquals(AgslQualityMode.POWER_SAVE_0FPS, vm.settings.agslQualityMode)

        compose.onNodeWithText("Dengeli").performClick()
        compose.waitForIdle()
        assertEquals(AgslQualityMode.BALANCED_60HZ, vm.settings.agslQualityMode)
    }

    @Test
    fun theBotsScreenStartsWithANewTaskAndNamesTheBotsByWhatTheyDo() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext())
        compose.setContent {
            CoderTheme("dark") {
                BotsScreen(vm = vm, onOpenChatSession = {}, onOpenSettings = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Bir bota iş ver").assertIsDisplayed()
        compose.onAllNodesWithText("Özellik geliştirici").onFirst().assertIsDisplayed()
        // Nothing runs and nothing waits: no slots, no filters, no empty briefing.
        for (idle in listOf("Slot", "Tümü", "özeti", "Feature Builder Bot")) {
            compose.onAllNodesWithText(idle, substring = true).assertCountEquals(0)
        }
    }

    @Test
    fun theCockpitShowsWhatRunsNowAndTheMoneyOnItsOwnTab() {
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
        compose.onNodeWithText("Açık PR'lar").assertIsDisplayed()
        compose.onNodeWithText("Bu ay").assertDoesNotExist()
        compose.onNodeWithText("Otomasyon").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Paralel çalışma (swarm)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Harcama").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Paralel çalışma (swarm)").assertDoesNotExist()
    }

    @Test
    fun theSettingsAreGroupedAndNameTheVersion() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertEquals("Tessera", ctx.getString(R.string.app_name))
        val vm = ChatViewModel(ctx as android.app.Application)
        compose.setContent {
            CoderTheme("oled") {
                SettingsScreen(vm) {}
            }
        }
        compose.waitForIdle()
        for (group in listOf("Yapay zekâ", "Yetenekler")) compose.onNodeWithText(group).assertIsDisplayed()
        compose.onNodeWithText("Tessera ${BuildConfig.VERSION_NAME}").performScrollTo().assertIsDisplayed()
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
