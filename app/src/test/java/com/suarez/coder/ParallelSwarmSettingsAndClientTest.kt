package com.suarez.coder

import com.suarez.coder.ui.buildVpsCreateJobRequest
import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.applySwarmEvent
import com.suarez.coder.ui.SwarmPhase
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
class ParallelSwarmSettingsAndClientTest {
    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        return Settings(ctx).apply {
            parallelSwarmEnabled = false
            swarmMaxBranches = 3
        }
    }

    private fun freshVm(): ChatViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(app).apply {
            settings.parallelSwarmEnabled = false
            settings.swarmMaxBranches = 3
            setParallelSwarmEnabled(false)
            setSwarmMaxBranches(3)
        }
    }

    @Test
    fun settingsDefaultsOffAndBranchesClampToTwoThree() {
        val s = freshSettings()
        assertFalse(s.parallelSwarmEnabled)
        assertEquals(3, s.swarmMaxBranches)

        s.swarmMaxBranches = 1
        assertEquals(2, s.swarmMaxBranches)
        s.swarmMaxBranches = 99
        assertEquals(3, s.swarmMaxBranches)
        s.swarmMaxBranches = 2
        assertEquals(2, s.swarmMaxBranches)

        s.parallelSwarmEnabled = true
        assertTrue(s.parallelSwarmEnabled)
        s.parallelSwarmEnabled = false
        assertFalse(s.parallelSwarmEnabled)
    }

    @Test
    fun payloadOmitsSwarmFieldsWhenDisabled() {
        val payload =
            PersistentVpsRunnerClient("https://vps.example", "tok").buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    parallelSwarmEnabled = false,
                    swarmMaxBranches = 2,
                ),
            )
        assertFalse(payload.has("parallelSwarmEnabled"))
        assertFalse(payload.has("swarmMaxBranches"))
    }

    @Test
    fun payloadIncludesSwarmFieldsOnlyWhenEnabledAndClampsBranches() {
        val client = PersistentVpsRunnerClient("https://vps.example", "tok")

        val enabled =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    parallelSwarmEnabled = true,
                    swarmMaxBranches = 2,
                ),
            )
        assertTrue(enabled.optBoolean("parallelSwarmEnabled"))
        assertEquals(2, enabled.optInt("swarmMaxBranches"))

        val clampedHigh =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    parallelSwarmEnabled = true,
                    swarmMaxBranches = 99,
                ),
            )
        assertEquals(3, clampedHigh.optInt("swarmMaxBranches"))

        val clampedLow =
            client.buildCreateJobPayload(
                PersistentVpsRunnerClient.CreateJobRequest(
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                    parallelSwarmEnabled = true,
                    swarmMaxBranches = 1,
                ),
            )
        assertEquals(2, clampedLow.optInt("swarmMaxBranches"))
    }

    @Test
    fun viewModelForwardsSwarmSettingsIntoCreateJobRequest() {
        val vm = freshVm()
        vm.settings.parallelSwarmEnabled = true
        vm.settings.swarmMaxBranches = 2

        val req =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "o/r",
                baseBranch = "main",
                prompt = "x",
            )
        assertTrue(req.parallelSwarmEnabled)
        assertEquals(2, req.swarmMaxBranches)

        vm.settings.parallelSwarmEnabled = false
        val off =
            vm.buildVpsCreateJobRequest(
                a = vm.agent,
                repo = "o/r",
                baseBranch = "main",
                prompt = "x",
            )
        assertFalse(off.parallelSwarmEnabled)
    }

    @Test
    fun viewModelReadOnlyAgentNeverForwardsSwarm() {
        val vm = freshVm()
        vm.settings.parallelSwarmEnabled = true
        vm.settings.swarmMaxBranches = 3
        vm.agent.forcedReadOnly = true
        try {
            val req =
                vm.buildVpsCreateJobRequest(
                    a = vm.agent,
                    repo = "o/r",
                    baseBranch = "main",
                    prompt = "x",
                )
            assertFalse(req.parallelSwarmEnabled)
        } finally {
            vm.agent.forcedReadOnly = false
        }
    }

    @Test
    fun applySwarmEventWalksPlanSubtaskMergeIntegratedAndFallback() {
        val vm = freshVm()
        assertEquals(SwarmPhase.IDLE, vm.swarmStatus.value.phase)
        assertFalse(vm.swarmStatus.value.enabled)

        vm.applySwarmEvent(
            "swarm_plan",
            JSONObject()
                .put("subtasks", 2)
                .put("order", JSONArray(listOf("a", "b")))
                .put("message", "Paralel Swarm DAG hazır"),
        )
        var st = vm.swarmStatus.value
        assertTrue(st.enabled)
        assertEquals(SwarmPhase.PLANNING, st.phase)
        assertEquals(listOf("a", "b"), st.subtasks.map { it.id })
        assertEquals("planned", st.subtasks[0].status)

        vm.applySwarmEvent(
            "swarm_subtask",
            JSONObject()
                .put("subtaskId", "a")
                .put("branch", "feat/x-part-1")
                .put("message", "Swarm alt görevi başladı · a"),
        )
        st = vm.swarmStatus.value
        assertEquals(SwarmPhase.RUNNING, st.phase)
        assertEquals("feat/x-part-1", st.subtasks.first { it.id == "a" }.branch)
        assertEquals("running", st.subtasks.first { it.id == "a" }.status)

        vm.applySwarmEvent(
            "swarm_subtask",
            JSONObject()
                .put("subtaskId", "b")
                .put("branch", "feat/x-part-2"),
        )
        st = vm.swarmStatus.value
        assertEquals(2, st.subtasks.size)
        assertEquals("feat/x-part-2", st.subtasks.first { it.id == "b" }.branch)

        vm.applySwarmEvent(
            "swarm_subtask_done",
            JSONObject()
                .put("subtaskId", "a")
                .put("branch", "feat/x-part-1")
                .put("committed", true),
        )
        st = vm.swarmStatus.value
        assertEquals("done", st.subtasks.first { it.id == "a" }.status)

        vm.applySwarmEvent(
            "swarm_merge",
            JSONObject()
                .put("success", true)
                .put("mergedBranches", JSONArray(listOf("feat/x-part-1", "feat/x-part-2")))
                .put("message", "Swarm merge temiz"),
        )
        st = vm.swarmStatus.value
        assertEquals(SwarmPhase.MERGING, st.phase)
        assertEquals(listOf("feat/x-part-1", "feat/x-part-2"), st.mergedBranches)

        vm.applySwarmEvent(
            "swarm_integrated",
            JSONObject()
                .put("branch", "feat/x")
                .put("mergedBranches", JSONArray(listOf("feat/x-part-1", "feat/x-part-2")))
                .put("message", "Swarm alt dalları entegrasyon dalına birleştirildi"),
        )
        st = vm.swarmStatus.value
        assertEquals(SwarmPhase.INTEGRATED, st.phase)
        assertEquals(2, st.mergedBranches.size)

        vm.applySwarmEvent(
            "swarm_fallback",
            JSONObject()
                .put("fallbackToSingleBranch", true)
                .put("reason", "DAG doğrulaması başarısız; tek-dal akışına geri dönülüyor."),
        )
        st = vm.swarmStatus.value
        assertEquals(SwarmPhase.FALLBACK, st.phase)
        assertTrue(st.summary.contains("tek-dal"))
    }

    @Test
    fun settersPersistAndClampAndDisableResetsPhase() {
        val vm = freshVm()
        vm.setParallelSwarmEnabled(true)
        assertTrue(vm.settings.parallelSwarmEnabled)
        assertTrue(vm.swarmStatus.value.enabled)

        vm.setSwarmMaxBranches(99)
        assertEquals(3, vm.settings.swarmMaxBranches)
        assertEquals(3, vm.swarmStatus.value.maxBranches)
        vm.setSwarmMaxBranches(1)
        assertEquals(2, vm.settings.swarmMaxBranches)
        assertEquals(2, vm.swarmStatus.value.maxBranches)

        vm.applySwarmEvent(
            "swarm_plan",
            JSONObject().put("order", JSONArray(listOf("a"))),
        )
        assertEquals(SwarmPhase.PLANNING, vm.swarmStatus.value.phase)

        vm.setParallelSwarmEnabled(false)
        assertFalse(vm.settings.parallelSwarmEnabled)
        assertEquals(SwarmPhase.IDLE, vm.swarmStatus.value.phase)
        assertTrue(
            vm.swarmStatus.value.subtasks
                .isEmpty(),
        )
        assertTrue(
            vm.swarmStatus.value.summary
                .isBlank(),
        )
    }
}
