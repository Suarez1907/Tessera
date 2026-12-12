package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.PendingRunQueueStore
import com.suarez.coder.data.PendingRunRecord
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatViewModelSendingQueueTest {
    private fun app(): Application = ApplicationProvider.getApplicationContext()

    private fun pump(
        app: Application,
        maxTicks: Int = 400,
        stopWhen: () -> Boolean,
    ) {
        var ticks = 0
        while (!stopWhen() && ticks++ < maxTicks) {
            Thread.sleep(10)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun baseVm(app: Application): ChatViewModel =
        ChatViewModel(app).apply {
            settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            settings.sandboxUrl = ""
            settings.provider = Provider.DEEPSEEK
            settings.deepseekKey = "test-local-key"
            settings.githubToken = ""
            settings.defaultRepo = "owner/repo-a"
            settings.contextRepo = "owner/repo-a"
            messages.clear()
            pendingRunStore.snapshot().forEach { pendingRunStore.cancel(it.queueId) }
            refreshSettings()
        }

    /** runs oturum anahtarlıdır: kapasiteyi doldurmak için her görev ayrı sohbenden başlar. */
    private fun launchIn(
        vm: ChatViewModel,
        sid: String,
        gate: CompletableDeferred<Unit>,
    ): kotlinx.coroutines.Job? {
        if (vm.currentSessionId != sid) vm.openSession(sid)
        return vm.launchRunForTest { _, _ -> gate.await() }
    }

    @Test
    fun capacityFullTaskQueuesAndStartsWhenOneFinishes() {
        val app = app()
        val vm = baseVm(app)
        val gates = List(3) { CompletableDeferred<Unit>() }
        val jobs =
            gates.mapIndexed { i, gate ->
                launchIn(vm, "queue-session-$i", gate).also { assertNotNull(it) }
            }
        assertEquals(3, vm.runs.size)

        val started = CompletableDeferred<Unit>()
        val queuedJob = vm.launchRunForTest { _, _ -> started.complete(Unit) }
        assertEquals("Sınır doluyken görev reddedilmemeli, sıraya girmeli", null, queuedJob)
        assertEquals(1, vm.pendingRunStore.snapshot().size)
        assertTrue(vm.messages.any { it is ChatMessage.Notice && it.text.contains("Sırada (1. sıra)") })
        assertFalse(started.isCompleted)

        gates[0].complete(Unit)
        pump(app) { started.isCompleted }
        assertTrue("Bir görev bitince sıradaki başlamalı", started.isCompleted)
        assertEquals(0, vm.pendingRunStore.snapshot().size)
        jobs.forEach { it?.cancel() }
    }

    @Test
    fun queuedTaskRunsInItsOwnSessionEvenIfActiveSessionChanges() {
        val app = app()
        val vm = baseVm(app)
        val originSid = vm.currentSessionId
        val originRepo = "owner/repo-a"
        val gates = List(3) { CompletableDeferred<Unit>() }
        val jobs = gates.mapIndexed { i, gate -> launchIn(vm, "origin-session-$i", gate) }
        vm.openSession(originSid)
        vm.setSessionTarget(originSid, ChatSessionTarget(originRepo, "", ""), persist = false)
        val seen = CopyOnWriteArrayList<Pair<String, String>>()
        vm.launchRun { target, _, _ -> seen += (originSid to target.repo) }
        assertEquals(1, vm.pendingRunStore.snapshot().size)
        assertEquals(originSid, vm.pendingRunStore.snapshot()[0].sessionId)
        assertEquals(originRepo, vm.pendingRunStore.snapshot()[0].repoId)

        // Aktif sohbet/repo değişir.
        vm.openSession("other-session-xyz")
        vm.settings.contextRepo = "owner/repo-b"
        vm.settings.defaultRepo = "owner/repo-b"

        gates[0].complete(Unit)
        pump(app) { seen.isNotEmpty() }
        assertEquals(listOf(originSid to originRepo), seen.toList())
        jobs.forEach { it?.cancel() }
    }

    @Test
    fun cancelledQueuedTaskNeverStarts() {
        val app = app()
        val vm = baseVm(app)
        val gates = List(3) { CompletableDeferred<Unit>() }
        val jobs = gates.mapIndexed { i, gate -> launchIn(vm, "cancel-session-$i", gate) }

        var started = false
        vm.launchRunForTest { _, _ -> started = true }
        val record = vm.pendingRunStore.snapshot().single()
        vm.cancelPendingRun(record.queueId)
        assertEquals(0, vm.pendingRunStore.snapshot().size)

        gates.forEach { it.complete(Unit) }
        pump(app, maxTicks = 60) { jobs.all { it?.isCompleted == true } }
        pump(app, maxTicks = 40) { false }
        assertFalse("İptal edilen görev başlamamalı", started)
        jobs.forEach { it?.cancel() }
    }

    @Test
    fun queuePersistsAcrossStoreRecreation() {
        val dir = File(app().cacheDir, "pending-queue-test").apply { mkdirs() }
        val file = File(dir, "pending_runs.json")
        file.delete()
        val store = PendingRunQueueStore(file)
        store.enqueue(PendingRunRecord(sessionId = "s1", repoId = "owner/repo-a", prompt = "görev", createdAtEpochMs = 1L))
        val restored = PendingRunQueueStore(file)
        assertEquals(1, restored.snapshot().size)
        assertEquals("s1", restored.snapshot()[0].sessionId)
        assertEquals("owner/repo-a", restored.snapshot()[0].repoId)
        assertEquals(1, restored.positionOf(restored.snapshot()[0].queueId))
        assertTrue(restored.cancel(restored.snapshot()[0].queueId))
        assertEquals(0, PendingRunQueueStore(file).snapshot().size)
    }
}
