package com.suarez.coder.ui

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.wheel.ThinkingEffort
import com.suarez.coder.data.AgentRole
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraFrostedFloatingDock
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraFacetSwitchMetrics
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSpatialShapes
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.ui.theme.roleTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class TesseraSpatialUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun repoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return generateSequence(cwd) { it.parentFile }
            .firstOrNull { File(it, "DESIGN.md").isFile && File(it, "app/build.gradle.kts").isFile }
            ?: cwd
    }

    @Test
    fun tesseraSpatialPaletteAndShapeTokensMatchDesignSpec() {
        assertEquals(Color(0xFFF2F2F7), TesseraSpatialPalette.CanvasGrouped)
        assertEquals(Color(0xFFFFFFFF), TesseraSpatialPalette.CardSurface)
        assertEquals(Color(0xFF0071E3), TesseraSpatialPalette.AuroraBlue)
        assertEquals(0.10f, TesseraSpatialPalette.AuroraBlueAlpha, 0.0001f)
        assertEquals(Color(0xFFBF5AF2), TesseraSpatialPalette.AuroraViolet)
        assertEquals(0.07f, TesseraSpatialPalette.AuroraVioletAlpha, 0.0001f)
        assertEquals(Color(0xFF2563EB), TesseraSpatialPalette.PrimaryBlue)
        assertEquals(Color(0xFF0071E3), TesseraSpatialPalette.AccentAzure)
        assertEquals(Color(0xFF0F8A5F), TesseraSpatialPalette.SuccessEmerald)
        assertEquals(
            listOf(Color(0xFF0B132B), Color(0xFF1C2541), Color(0xFF0071E3)),
            TesseraSpatialPalette.DarkSapphireGradient,
        )

        // All 6 pastel duotone tone tokens
        assertEquals(Color(0xFFE8F0FE), TesseraTone.CHAT.bgLight)
        assertEquals(Color(0xFF2563EB), TesseraTone.CHAT.fg)
        assertEquals(Color(0xFFE6F6EF), TesseraTone.BOTS.bgLight)
        assertEquals(Color(0xFF0F8A5F), TesseraTone.BOTS.fg)
        assertEquals(Color(0xFFF1EAFF), TesseraTone.COCKPIT.bgLight)
        assertEquals(Color(0xFF6D28D9), TesseraTone.COCKPIT.fg)
        assertEquals(Color(0xFFFFF2E2), TesseraTone.NPU.bgLight)
        assertEquals(Color(0xFFD97706), TesseraTone.NPU.fg)
        assertEquals(Color(0xFFFCE8F1), TesseraTone.SETTINGS.bgLight)
        assertEquals(Color(0xFFBE185D), TesseraTone.SETTINGS.fg)
        assertEquals(Color(0xFFE6F4FF), TesseraTone.VPS.bgLight)
        assertEquals(Color(0xFF0284C7), TesseraTone.VPS.fg)

        // Shapes & TesseraFacetSwitch metrics
        assertEquals(22.dp, TesseraSpatialShapes.CardCorner)
        assertEquals(22.dp, TesseraSpatialShapes.DockCorner)
        assertEquals(10.dp, TesseraSpatialShapes.IconBoxCorner)
        assertEquals(9.dp, TesseraSpatialShapes.SwitchTrackCorner)
        assertEquals(5.dp, TesseraSpatialShapes.SwitchThumbCorner)

        assertEquals(46.dp, TesseraFacetSwitchMetrics.TrackWidth)
        assertEquals(24.dp, TesseraFacetSwitchMetrics.TrackHeight)
        assertEquals(18.dp, TesseraFacetSwitchMetrics.ThumbWidth)
        assertEquals(16.dp, TesseraFacetSwitchMetrics.ThumbHeight)
        assertEquals(4.dp, TesseraFacetSwitchMetrics.StatusDotSize)

        // Every AgentRole maps cleanly and Obsidian remains untouched
        AgentRole.entries.forEach { role -> assertNotNull(roleTone(role)) }
        assertEquals(Color(0xFF06080D), SapphirePalette.Obsidian)

        var resolvedBackground: Color? = null
        var resolvedIsDark: Boolean? = null
        compose.setContent {
            CoderTheme("spatial") {
                resolvedBackground = MaterialTheme.colorScheme.background
                resolvedIsDark = LocalIsDark.current
            }
        }
        compose.waitForIdle()
        assertEquals(TesseraSpatialPalette.CanvasGrouped, resolvedBackground)
        assertEquals(false, resolvedIsDark)
    }

    @Test
    fun tesseraFacetSwitchRendersExactDimensionsAndTogglesState() {
        compose.setContent {
            CoderTheme("spatial") {
                var checked by remember { mutableStateOf(false) }
                Column {
                    TesseraFacetSwitch(
                        checked = checked,
                        onCheckedChange = { checked = it },
                        contentDescription = "TestAnahtari",
                    )
                    TesseraFacetSwitch(
                        checked = false,
                        onCheckedChange = { checked = true },
                        enabled = false,
                        contentDescription = "KilitliAnahtar",
                    )
                }
            }
        }
        compose.waitForIdle()

        val activeSwitch = compose.onNodeWithContentDescription("TestAnahtari")
        activeSwitch.assertIsDisplayed()
        activeSwitch.assertWidthIsEqualTo(46.dp)
        activeSwitch.assertHeightIsEqualTo(24.dp)
        activeSwitch.assertIsOff()

        activeSwitch.performClick()
        compose.waitForIdle()
        activeSwitch.assertIsOn()

        activeSwitch.performClick()
        compose.waitForIdle()
        activeSwitch.assertIsOff()

        val disabledSwitch = compose.onNodeWithContentDescription("KilitliAnahtar")
        disabledSwitch.assertIsOff()
        disabledSwitch.performClick()
        compose.waitForIdle()
        disabledSwitch.assertIsOff()
    }

    @Test
    fun frostedFloatingDockShowsAllFiveTabsAndSwitchesSelection() {
        val selectedLog = mutableListOf<Int>()
        compose.setContent {
            CoderTheme("spatial") {
                var selected by remember { mutableStateOf(0) }
                TesseraFrostedFloatingDock(
                    selectedTab = selected,
                    isDark = false,
                    onSelect = {
                        selected = it
                        selectedLog += it
                    },
                )
            }
        }
        compose.waitForIdle()

        listOf("Sohbet", "Botlar", "Kokpit", "NPU", "Ayarlar").forEach { tab ->
            compose.onNodeWithText(tab).assertIsDisplayed()
        }

        compose.onNodeWithText("NPU").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Ayarlar").performClick()
        compose.waitForIdle()

        assertEquals(listOf(3, 4), selectedLog)
    }

    @Test
    fun onDeviceNpuScreenDisplaysLiveMetricsAndTheThreeModelsToChooseFrom() {
        val vm = ChatViewModel(ApplicationProvider.getApplicationContext<Application>())
        vm.settings.themeMode = "spatial"
        vm.settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS

        compose.setContent {
            CoderTheme("spatial") {
                OnDeviceNpuScreen(vm = vm, onOpenSettings = {})
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Cihaz-İçi NPU").assertIsDisplayed()
        compose.onNodeWithText("Gecikme").assertIsDisplayed()
        compose.onNodeWithText("Benzerlik").assertIsDisplayed()
        compose.onNodeWithText("Canlı Test (ms)").assertIsDisplayed()

        val npuList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(npuList).performScrollToNode(hasText("all-MiniLM-L6-v2"))
        compose.waitForIdle()
        compose.onNodeWithText("all-MiniLM-L6-v2").assertIsDisplayed()

        compose.onNode(npuList).performScrollToNode(hasText("multilingual-e5-small"))
        compose.waitForIdle()
        compose.onNodeWithText("multilingual-e5-small").assertIsDisplayed()

        compose.onNode(npuList).performScrollToNode(hasText("EmbeddingGemma 2"))
        compose.waitForIdle()
        compose.onNodeWithText("EmbeddingGemma 2").assertIsDisplayed()
    }

    @Test
    fun segmentedControlsAndChatNeuralFlowRenderCleanly() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val vm = ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
        }
        val stage = mutableIntStateOf(0)

        compose.setContent {
            CoderTheme("spatial") {
                when (stage.intValue) {
                    0 -> BotsScreen(vm = vm, onOpenChatSession = {}, onOpenSettings = {})
                    1 -> CockpitScreen(vm = vm, onOpenSettings = {})
                    else -> ChatScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. BotsScreen tek katmanlı 4'lü sekme çubuğu (Botlar / Görevler / Raporlar / Evrim)
        compose.onAllNodesWithText("Botlar")[0].assertIsDisplayed()
        compose.onNodeWithText("Görevler").assertIsDisplayed()
        compose.onNodeWithText("Raporlar").assertIsDisplayed()
        compose.onNodeWithText("Evrim").assertIsDisplayed()
        compose.onNodeWithText("Evrim").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Evrim Adayları (Pareto & HyperAgent V3)").assertIsDisplayed()

        // 2. CockpitScreen 2-way Segmented Control + 7-day chart
        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("Kredi Havuzu").assertIsDisplayed()
        compose.onNodeWithText("Maliyet & CI").assertIsDisplayed()
        compose.onNodeWithText("Maliyet & CI").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("7 Günlük Maliyet & Önbellek").performScrollTo().assertIsDisplayed()

        // 3. ChatScreen Otonom Sinir Ağı Akışı + Live Status Pill, once the wheel has something to tell
        vm.agent.wheelController.recordEffort(ThinkingEffort.LOW)
        vm.agent.notifyWheelTelemetry()
        compose.runOnIdle { stage.intValue = 2 }
        compose.waitForIdle()
        compose.onNodeWithText("Otonom Sinir Ağı Akışı").assertIsDisplayed()
        compose.onNodeWithText("PR ✓").assertIsDisplayed()
    }

    @Test
    fun designDocAndRedLineGuardrailsHold() {
        val root = repoRoot()
        val designDoc = File(root, "DESIGN.md")
        assertTrue("DESIGN.md repo kökünde olmalı", designDoc.isFile)
        val designText = designDoc.readText()
        assertTrue(designText.contains("TesseraFacetSwitch"))
        assertTrue(designText.contains("#f2f2f7", ignoreCase = true))

        val uiDir = File(root, "app/src/main/java/com/suarez/coder/ui")
        val switchCallRegex = Regex("""\bSwitch\s*\(""")
        val offendingSwitches = uiDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { switchCallRegex.containsMatchIn(it.readText()) }
            .map { it.relativeTo(root).path }
            .toList()
        assertEquals("Materyal Switch() çağrısı kalmamalı", emptyList<String>(), offendingSwitches)

        val buildGradle = File(root, "app/build.gradle.kts").readText()
        assertTrue(buildGradle.contains("applicationId = \"com.suarez.coder\""))
        assertFalse(buildGradle.contains("filament", ignoreCase = true))
        assertFalse(buildGradle.contains("externalNativeBuild"))
    }
}
