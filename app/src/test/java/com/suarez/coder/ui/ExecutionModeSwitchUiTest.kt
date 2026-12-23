package com.suarez.coder.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import com.suarez.coder.ui.LocalDeveloperTelemetry
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.ui.shader.AgslQualityMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ExecutionModeSwitchUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun isolatedVm(): ChatViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            settings.executionMode = ExecutionMode.HYBRID_PHONE_VPS
            settings.sandboxUrl = ""
            settings.githubToken = ""
            refreshSettings()
        }
    }

    @Test
    fun switchingBetweenZeroVpsHybridAndVpsPersistentUpdatesBadgesAcrossScreens() {
        val vm = isolatedVm()
        val stage = mutableIntStateOf(0)

        compose.setContent {
            CompositionLocalProvider(LocalDeveloperTelemetry provides true) {
                CoderTheme("spatial") {
                    when (stage.intValue) {
                        0 -> OnDeviceNpuScreen(vm = vm, onOpenSettings = {})
                        1 -> ChatScreen(vm = vm, onOpenSettings = {})
                        else -> SettingsScreen(vm = vm, onBack = {})
                    }
                }
            }
        }
        compose.waitForIdle()

        // 1. Switch across all 3 modes in OnDeviceNpuScreen ExecutionModeSelectorCard
        val npuList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(npuList).performScrollToNode(hasTestTag("exec_mode_option_ZERO_VPS_ACTIONS"))
        compose.waitForIdle()

        val expectedModes = listOf(
            ExecutionMode.ZERO_VPS_ACTIONS to "Telefon",
            ExecutionMode.HYBRID_PHONE_VPS to "Hibrit",
            ExecutionMode.VPS_PERSISTENT to "Sunucu",
        )

        for ((mode, label) in expectedModes) {
            compose.onNodeWithTag("exec_mode_option_${mode.name}").performClick()
            compose.waitForIdle()

            assertEquals(mode, vm.settings.executionMode)
            assertEquals(mode, vm.effectiveExecutionMode)
            compose.onNodeWithTag("exec_mode_active_label").assertTextEquals("Aktif: $label")
            compose.onNodeWithTag("live_status_exec_mode_badge", useUnmergedTree = true)
                .assertTextEquals(label)
        }

        // 2. Verify ChatScreen top status pill displays active mode badge consistently
        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        compose.onNodeWithTag("live_status_exec_mode_badge", useUnmergedTree = true)
            .assertTextEquals("Sunucu")

        // 3. Switch via SettingsScreen ExecutionPage segmented selector across all 3 modes
        compose.runOnIdle { stage.intValue = 2 }
        compose.waitForIdle()
        compose.onNodeWithTag("settings_page_SERVER").performScrollTo().performClick()
        compose.waitForIdle()

        for ((mode, label) in expectedModes) {
            // The page itself is called "Sunucu" too; the choice is the one that can be clicked.
            compose.onNode(hasText(label) and hasClickAction()).performScrollTo().performClick()
            compose.waitForIdle()

            assertEquals(mode, vm.settings.executionMode)
            assertEquals(mode, vm.effectiveExecutionMode)
            compose.onNodeWithTag("live_status_exec_mode_badge", useUnmergedTree = true)
                .assertTextEquals(label)
        }

        // 4. Confirm ChatScreen top status pill updates consistently across all 3 modes
        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        for ((mode, label) in expectedModes) {
            compose.runOnIdle { vm.setExecutionMode(mode) }
            compose.waitForIdle()
            compose.onNodeWithTag("live_status_exec_mode_badge", useUnmergedTree = true)
                .assertIsDisplayed()
                .assertTextEquals(label)
        }
    }
}
