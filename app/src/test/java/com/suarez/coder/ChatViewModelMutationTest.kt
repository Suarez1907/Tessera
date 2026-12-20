package com.suarez.coder

import com.suarez.coder.ui.buildVpsCreateJobRequest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.applyMutationEvent
import com.suarez.coder.ui.setMutationMaxMutants
import com.suarez.coder.ui.MutationPhase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatViewModelMutationTest {
    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            mutationGateEnabled = false
            mutationMaxMutants = 6
        }
    }

    private fun freshVm(): ChatViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(app).apply {
            settings.mutationGateEnabled = false
            settings.mutationMaxMutants = 6
            setMutationGateEnabled(false)
            setMutationMaxMutants(6)
        }
    }

    @Test
    fun settingsDefaultsOffAndMutantsClampToOneTwelve() {
        val s = freshSettings()
        assertFalse(s.mutationGateEnabled)
        assertEquals(6, s.mutationMaxMutants)

        s.mutationMaxMutants = 0
        assertEquals(1, s.mutationMaxMutants)
        s.mutationMaxMutants = 99
        assertEquals(12, s.mutationMaxMutants)
        s.mutationMaxMutants = 3
        assertEquals(3, s.mutationMaxMutants)

        s.mutationGateEnabled = true
        assertTrue(s.mutationGateEnabled)
        s.mutationGateEnabled = false
        assertFalse(s.mutationGateEnabled)
    }

    @Test
    fun payloadOmitsMutationFieldsWhenDisabled() {
        val payload =
            PersistentVpsRunnerClient("https://vps.example", "tok").buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    mutationGateEnabled = false,
                    mutationMaxMutants = 3,
                ),
            )
        assertFalse(payload.has("mutationGateEnabled"))
        assertFalse(payload.has("mutationMaxMutants"))
    }

    @Test
    fun payloadIncludesMutationFieldsOnlyWhenEnabledAndClampsMutants() {
        val client = PersistentVpsRunnerClient("https://vps.example", "tok")

        val enabled =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    mutationGateEnabled = true,
                    mutationMaxMutants = 4,
                ),
            )
        assertTrue(enabled.optBoolean("mutationGateEnabled"))
        assertEquals(4, enabled.optInt("mutationMaxMutants"))

        val clampedHigh =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    mutationGateEnabled = true,
                    mutationMaxMutants = 99,
                ),
            )
        assertEquals(12, clampedHigh.optInt("mutationMaxMutants"))

        val clampedLow =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    mutationGateEnabled = true,
                    mutationMaxMutants = 0,
                ),
            )
        assertEquals(1, clampedLow.optInt("mutationMaxMutants"))
    }

    @Test
    fun viewModelForwardsMutationSettingsIntoCreateJobRequest() {
        val vm = freshVm()
        vm.settings.mutationGateEnabled = true
        vm.settings.mutationMaxMutants = 8

        val req =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "o/r",
                baseBranch = "main",
                prompt = "x",
            )
        assertTrue(req.mutationGateEnabled)
        assertEquals(8, req.mutationMaxMutants)

        vm.settings.mutationGateEnabled = false
        val off =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "o/r",
                baseBranch = "main",
                prompt = "x",
            )
        assertFalse(off.mutationGateEnabled)
    }

    @Test
    fun viewModelReadOnlyAgentNeverForwardsMutationGate() {
        val vm = freshVm()
        vm.settings.mutationGateEnabled = true
        vm.settings.mutationMaxMutants = 6
        vm.agent.forcedReadOnly = true
        try {
            val req =
                vm.buildVpsCreateJobRequest(
                    a = vm.agent,
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                )
            assertFalse(req.mutationGateEnabled)
        } finally {
            vm.agent.forcedReadOnly = false
        }
    }

    @Test
    fun applyMutationEventParsesKillScoreAndSurvivedLocations() {
        val vm = freshVm()
        assertEquals(MutationPhase.IDLE, vm.mutationStatus.value.phase)
        assertFalse(vm.mutationStatus.value.enabled)

        vm.applyMutationEvent(
            "mutation_kill_score",
            JSONObject()
                .put("killScorePercent", 50)
                .put("killed", 1)
                .put("survived", 1)
                .put("compileErrors", 0)
                .put("timeouts", 0)
                .put(
                    "outcomes",
                    JSONArray(
                        listOf(
                            JSONObject()
                                .put("id", "M1")
                                .put("status", "KILLED")
                                .put("filePath", "core/src/main/java/com/suarez/coder/F.kt")
                                .put("lineNumber", 3),
                            JSONObject()
                                .put("id", "M2")
                                .put("status", "SURVIVED")
                                .put("filePath", "core/src/main/java/com/suarez/coder/G.kt")
                                .put("lineNumber", 9),
                        ),
                    ),
                ).put("message", "Mutation Kill Score: %50 (1/2)"),
        )
        val st = vm.mutationStatus.value
        assertTrue(st.enabled)
        assertEquals(MutationPhase.DONE, st.phase)
        assertEquals(50, st.killScorePercent)
        assertEquals(1, st.killed)
        assertEquals(1, st.survived)
        assertEquals(listOf("core/src/main/java/com/suarez/coder/G.kt:9"), st.survivedLocations)
    }

    @Test
    fun settersPersistAndClampAndDisableResetsPhase() {
        val vm = freshVm()
        vm.setMutationGateEnabled(true)
        assertTrue(vm.settings.mutationGateEnabled)
        assertTrue(vm.mutationStatus.value.enabled)

        vm.setMutationMaxMutants(99)
        assertEquals(12, vm.settings.mutationMaxMutants)
        assertEquals(12, vm.mutationStatus.value.maxMutants)
        vm.setMutationMaxMutants(0)
        assertEquals(1, vm.settings.mutationMaxMutants)
        assertEquals(1, vm.mutationStatus.value.maxMutants)

        vm.applyMutationEvent(
            "mutation_kill_score",
            JSONObject().put("killScorePercent", 75).put("killed", 3).put("survived", 1),
        )
        assertEquals(MutationPhase.DONE, vm.mutationStatus.value.phase)

        vm.setMutationGateEnabled(false)
        assertFalse(vm.settings.mutationGateEnabled)
        assertEquals(MutationPhase.IDLE, vm.mutationStatus.value.phase)
        assertEquals(100, vm.mutationStatus.value.killScorePercent)
        assertTrue(
            vm.mutationStatus.value.survivedLocations
                .isEmpty(),
        )
        assertTrue(
            vm.mutationStatus.value.summary
                .isBlank(),
        )
    }
}
