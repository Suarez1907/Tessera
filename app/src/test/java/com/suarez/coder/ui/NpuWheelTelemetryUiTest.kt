package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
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

    /** The read-outs of the old loop and the made-up model scores are gone; what a user can switch is still there. */
    @Test
    fun theScreensShowWhatWorksAndNoneOfTheOldReadOuts() {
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

        compose.onNodeWithText("Cihaz-İçi NPU").assertIsDisplayed()
        val list = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        for (kept in listOf("Cihazdaki arama modeli", "Yürütme Modu", "Arama modeli seç", "Cihaz-İçi ONNX Modeli", "Cihaz-İçi Kalkanlar")) {
            compose.onNode(list).performScrollToNode(hasText(kept))
            compose.onNodeWithText(kept).assertIsDisplayed()
            for (gone in listOf("Dual-Hub", "Kalite", "%97", "NPU ne kazandırdı")) {
                compose.onAllNodesWithText(gone, substring = true).assertCountEquals(0)
            }
        }

        compose.runOnIdle { stage.intValue = 1 }
        compose.waitForIdle()
        compose.onNodeWithText("Otomasyon").performScrollTo().performClick()
        compose.waitForIdle()
        for (kept in listOf("Paralel çalışma (swarm)", "CI yeşilse otomatik birleştir", "Kuyruk bitince sürüm yayımla")) {
            compose.onNodeWithText(kept).performScrollTo().assertIsDisplayed()
        }
        for (gone in listOf("Harness v5", "Mutation", "AGSL Sapphire", "Benchmark", "Gelişmiş Telemetri", "Öz-Gelişim Hızı")) {
            compose.onAllNodesWithText(gone, substring = true).assertCountEquals(0)
        }
    }

    @Test
    fun theNpuScreenSaysWhetherItsModelTakesPartInTheWork() {
        assertTrue(npuRoleLine(ExecutionMode.VPS_PERSISTENT, guidesServer = true).contains("işe katılmaz"))
        assertTrue(npuRoleLine(ExecutionMode.HYBRID_PHONE_VPS, guidesServer = true).contains("ipucu"))
        assertTrue(npuRoleLine(ExecutionMode.ZERO_VPS_ACTIONS, guidesServer = false).contains("Telefonda yürüyen"))
    }

    @Test
    fun theWheelOfThePhonesOwnLoopReportsGearRingWorkersAndPrefixCache() {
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

    }
}
