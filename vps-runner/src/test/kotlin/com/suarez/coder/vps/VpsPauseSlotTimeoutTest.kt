package com.suarez.coder.vps

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class VpsPauseSlotTimeoutTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val scheduler = VpsJobScheduler(maxConcurrent = 1, scope = scope)
    private val store by lazy { VpsJobStore(tmp.newFolder()) }
    private val registry by lazy { VpsJobRegistry(store = store) }
    private val entered = CompletableDeferred<Unit>()
    private val proceed = CompletableDeferred<Unit>()
    private val continued = AtomicInteger()

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun awaitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(condition())
    }

    private fun startPausedJob(expired: Boolean): VpsJobRegistry.Job {
        val spec = VpsJobSpec(repo = "o/r", baseBranch = "main", newBranch = "feat/a", prompt = "p")
        val job = registry.create(spec, "paused")
        job.scheduler = scheduler
        job.coroutine = scheduler.submit(job.id) {
            job.markStarted()
            val state = 42
            entered.complete(Unit)
            proceed.await()
            VpsJobContext(job, registry).checkpoint()
            continued.set(state)
        }
        awaitUntil { entered.isCompleted }
        registry.control(job, "pause")
        if (expired) job.pauseStartedNanos = System.nanoTime() - 30L * 60 * 1_000_000_000
        proceed.complete(Unit)
        return job
    }

    @Test
    fun `timeout releases slot and resume waits for capacity without losing state`() {
        val job = startPausedJob(expired = true)
        val otherStarted = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        scheduler.submit("other") {
            otherStarted.complete(Unit)
            otherGate.await()
        }

        awaitUntil { otherStarted.isCompleted && store.get(job.id)?.status == "queued" }
        assertEquals(1, scheduler.activeCount())
        assertEquals("queued", job.status)
        assertEquals("queued", store.get(job.id)?.status)
        assertTrue(job.paused.get())
        assertTrue(job.eventsAfter(0).any { it.type == "slot_released" })
        assertEquals(0, continued.get())

        assertEquals("queued", registry.control(job, "resume").status)
        awaitUntil { scheduler.isQueued(job.id) }
        assertEquals(0, continued.get())
        otherGate.complete(Unit)
        awaitUntil { continued.get() == 42 }
        awaitUntil { scheduler.activeCount() == 0 }
        assertFalse(job.paused.get())
    }

    @Test
    fun `resume before timeout keeps slot and does not emit release`() {
        val job = startPausedJob(expired = false)
        assertEquals(1, scheduler.activeCount())
        assertEquals("running", registry.control(job, "resume").status)
        awaitUntil { continued.get() == 42 }
        assertFalse(job.eventsAfter(0).any { it.type == "slot_released" })
    }

    @Test
    fun `slot is held before thirty minutes and released at timeout`() {
        val job = startPausedJob(expired = false)
        job.pauseStartedNanos = System.nanoTime() - 29L * 60 * 1_000_000_000
        Thread.sleep(150)
        assertEquals(1, scheduler.activeCount())
        assertFalse(job.eventsAfter(0).any { it.type == "slot_released" })
        job.pauseStartedNanos = System.nanoTime() - 30L * 60 * 1_000_000_000
        awaitUntil { scheduler.activeCount() == 0 }
        awaitUntil { job.eventsAfter(0).any { it.type == "slot_released" } }
    }

    @Test
    fun `releasing a slot updates remaining queue positions`() {
        val job = startPausedJob(expired = false)
        val otherStarted = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        val position = AtomicInteger()
        scheduler.submit("other") {
            otherStarted.complete(Unit)
            otherGate.await()
        }
        scheduler.submit("next", onPositionChanged = { position.set(it) }) {}
        job.pauseStartedNanos = System.nanoTime() - 30L * 60 * 1_000_000_000
        awaitUntil { otherStarted.isCompleted && position.get() == 1 }
        otherGate.complete(Unit)
    }

    private fun cancelReleasedJob(resumeBeforeCancel: Boolean) {
        val job = startPausedJob(expired = true)
        val otherStarted = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        scheduler.submit("other") {
            otherStarted.complete(Unit)
            otherGate.await()
        }
        awaitUntil { otherStarted.isCompleted }
        if (resumeBeforeCancel) {
            registry.control(job, "resume")
            awaitUntil { scheduler.isQueued(job.id) }
        }
        registry.control(job, "cancel")
        otherGate.complete(Unit)
        awaitUntil { scheduler.activeCount() == 0 }
        assertEquals(0, continued.get())
        assertFalse(scheduler.isQueued(job.id))
    }

    @Test
    fun `cancelling a released job never consumes a slot`() {
        cancelReleasedJob(false)
    }

    @Test
    fun `cancelling while waiting for a slot never consumes a slot`() {
        cancelReleasedJob(true)
    }

    @Test
    fun `repause while waiting does not block other jobs or take a slot`() {
        val job = startPausedJob(expired = true)
        val otherStarted = CompletableDeferred<Unit>()
        val otherGate = CompletableDeferred<Unit>()
        scheduler.submit("other") {
            otherStarted.complete(Unit)
            otherGate.await()
        }
        awaitUntil { otherStarted.isCompleted }
        registry.control(job, "resume")
        awaitUntil { scheduler.isQueued(job.id) }
        registry.control(job, "pause")
        otherGate.complete(Unit)
        awaitUntil { scheduler.activeCount() == 0 }
        val thirdStarted = CompletableDeferred<Unit>()
        scheduler.submit("third") { thirdStarted.complete(Unit) }
        awaitUntil { thirdStarted.isCompleted }
        assertEquals(0, continued.get())
        registry.control(job, "resume")
        awaitUntil { continued.get() == 42 }
    }
}
