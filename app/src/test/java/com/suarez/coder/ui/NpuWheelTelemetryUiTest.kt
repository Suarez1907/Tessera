package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelGearAndThinkingController
import com.suarez.coder.wheel.WheelRing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class NpuWheelTelemetryUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun isolatedVm(): ChatViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            settings.sandboxUrl = ""
            settings.githubToken = ""
            refreshSettings()
        }
    }

    @Test
    fun emptyTelemetryState_rendersNpuAndCockpitScreensCleanlyWithBaselineCounters() {
        val vm = isolatedVm()
        val stage = mutableIntStateOf(0)

        compose.setContent {
            CoderTheme("spatial") {
                when (stage.intValue) {
                    0 -> OnDeviceNpuScreen(vm = vm, onOpenSettings = {})
                    else -> CockpitScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. OnDeviceNpuScreen with empty telemetry
        compose.onNodeWithText("Cihaz-İçi NPU").assertIsDisplayed()
        val npuList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(npuList).performScrollToNode(hasText("NPU Wheel v2 · Dual-Hub & Hiperçark"))
        compose.waitForIdle()
        compose.onNodeWithText("NPU Wheel v2 · Dual-Hub & Hiperçark").assertIsDisplayed()
        compose.onNodeWithText("Tek Hat · Vites 1 · Paralel İşçi: 1 · FailureChord: 0").assertIsDisplayed()
        compose.onNodeWithText("L1 Kilit: 0 dosya (çakışma: 0) · Önek Hash: — · Cache Tekrar: %0")
            .assertIsDisplayed()

        // 2. CockpitScreen with empty telemetry
        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("Kokpit").assertIsDisplayed()
        compose.onNodeWithText("Gelişmiş Telemetri").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Harness v5 — Atomik Mesh Telemetrisi").performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("Toplam Görev: 0 · İlk Seferde Yeşil: %0", substring = true))
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Wheel v2: Tek Hat (Vites 1) · İşçi: 1 · FailureChord: 0 · Önek Cache: %0")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun populatedWheelV2Telemetry_rendersActiveGearRingWorkersFailureChordsAndPrefixCacheInNpuAndCockpit() {
        val vm = isolatedVm()

        runBlocking {
            val gear = vm.agent.wheelController.selectGear(
                WheelGearAndThinkingController.GearSelectionInput(
                    estimatedFileCount = 8,
                    orchestratorMode = OrchestratorMode.CONTRACT_DAG,
                ),
            )
            assertEquals(WheelGear.GEAR_3_ARCHITECT, gear)

            val ringPlan = vm.agent.wheelController.planConcentricExecution(
                subtaskFileGroups = listOf(listOf("A.kt"), listOf("B.kt"), listOf("C.kt")),
                requestedMaxParallel = 3,
            )
            assertEquals(WheelRing.OUTER_PARALLEL_WORKERS, ringPlan.ring)
            assertEquals(3, ringPlan.parallelWorkerLanes)

            vm.agent.memoryMmu.ledger.recordModifiedFiles(listOf("Api.kt", "Core.kt"))
            vm.agent.memoryMmu.ledger.registerContract("fetchUser", "fun fetchUser(id: String): User", "Api.kt")

            // Acquire L1 lock for w1 and provoke a lock conflict from w2 so L1 metrics are > 0
            vm.agent.memoryMmu.ledger.tryAcquireFileLocks("w1", listOf("Api.kt"))
            vm.agent.memoryMmu.ledger.tryAcquireFileLocks("w2", listOf("Api.kt"))

            // Trigger FailureChord (architectural defect path)
            vm.agent.wheelBus.routeVerifierFailure(
                findings = listOf("Api.kt:12 Contract signature mismatch for fetchUser"),
                affectedFiles = listOf("Api.kt", "Core.kt"),
                fullErrorOrStacktrace = "Contract signature mismatch across module boundary",
                consecutiveLocalFailures = 2,
                round = 1,
                queryForIntent = "fetchUser signature contract",
            )

            // Broadcast & reuse Hyper-Wheel prefix snapshot
            vm.agent.wheelBus.broadcastContextSnapshot(
                staticAgentPrefix = vm.agent.staticWheelPromptPrefix(),
                mmu = vm.agent.memoryMmu,
                query = "fetchUser Api.kt",
            )
            vm.agent.wheelBus.consumeBroadcastSnapshot("worker-1")
            vm.agent.wheelBus.consumeBroadcastSnapshot("worker-2")
            vm.agent.notifyWheelTelemetry()
        }

        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val wt = vm.wheelTelemetry
        assertEquals(WheelGear.GEAR_3_ARCHITECT, wt.activeGear)
        assertEquals(WheelRing.OUTER_PARALLEL_WORKERS, wt.activeRing)
        assertEquals(3, wt.parallelWorkerCount)
        assertTrue("Expected at least 1 FailureChord", wt.failureChordCount >= 1)
        assertEquals(1, wt.l1LockedFilesCount)
        assertEquals(1, wt.l1LockConflictCount)
        assertEquals(100, wt.prefixCacheReusePercent)
        assertTrue(wt.activePrefixHash.isNotBlank())

        val stage = mutableIntStateOf(0)
        compose.setContent {
            CoderTheme("spatial") {
                when (stage.intValue) {
                    0 -> OnDeviceNpuScreen(vm = vm, onOpenSettings = {})
                    else -> CockpitScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. NPU Screen Wheel v2 telemetry card
        val npuList = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        compose.onNode(npuList).performScrollToNode(hasText("NPU Wheel v2 · Dual-Hub & Hiperçark"))
        compose.waitForIdle()
        compose.onNodeWithText("NPU Wheel v2 · Dual-Hub & Hiperçark").assertIsDisplayed()
        compose.onNodeWithText(
            "Dış Halka · Vites 3 · Paralel İşçi: 3 · FailureChord: ${wt.failureChordCount}",
        ).assertIsDisplayed()
        compose.onNodeWithText(
            "L1 Kilit: 1 dosya (çakışma: 1) · Önek Hash: #${wt.activePrefixHash.take(8)} · Cache Tekrar: %100",
        ).assertIsDisplayed()

        // 2. Cockpit Screen Harness v5 + Wheel v2 summary line
        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("Gelişmiş Telemetri").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Harness v5 — Atomik Mesh Telemetrisi").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(
            "Wheel v2: Dış Halka (Vites 3) · İşçi: 3 · FailureChord: ${wt.failureChordCount} · Önek Cache: %100 (#${wt.activePrefixHash.take(8)})",
        ).performScrollTo().assertIsDisplayed()
    }
}
