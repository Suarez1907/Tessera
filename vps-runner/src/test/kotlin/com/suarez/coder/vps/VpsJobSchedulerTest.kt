package com.suarez.coder.vps

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class VpsJobSchedulerTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun awaitUntil(
        timeoutMs: Long = 5_000L,
        cond: () -> Boolean,
    ): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < timeoutMs) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    @Test
    fun `sinirdan fazla is queued kalir ve biri bitince baslar`() {
        val scheduler = VpsJobScheduler(maxConcurrent = 2, scope = scope)
        val started = CopyOnWriteArrayList<String>()
        val queuedPositions = ConcurrentHashMap<String, Int>()
        val gate = java.util.concurrent.CountDownLatch(1)

        fun submit(id: String) {
            scheduler.submit(
                id = id,
                onQueued = { pos -> queuedPositions[id] = pos },
            ) {
                started += id
                gate.await()
            }
        }

        submit("job-1")
        submit("job-2")
        submit("job-3")
        submit("job-4")

        assertTrue(awaitUntil { started.size == 2 })
        assertEquals(setOf("job-1", "job-2"), started.toSet())
        assertTrue(scheduler.isQueued("job-3"))
        assertTrue(scheduler.isQueued("job-4"))
        assertEquals(1, queuedPositions["job-3"])
        assertEquals(2, queuedPositions["job-4"])
        assertEquals(2, scheduler.activeCount())

        gate.countDown()

        assertTrue(awaitUntil { started.size == 4 })
        assertTrue(awaitUntil { scheduler.activeCount() == 0 })
    }

    @Test
    fun aChatMessageStartsAtOnceAndWaitsOnlyBeforeItWorks() {
        val scheduler = VpsJobScheduler(maxConcurrent = 1, scope = scope)
        val steps = CopyOnWriteArrayList<String>()
        val build = CompletableDeferred<Unit>()
        val talk = CompletableDeferred<Unit>()
        scheduler.submit("build") { build.await() }
        assertTrue(awaitUntil { scheduler.isRunning("build") })

        scheduler.submit("talk", needsSlot = false) { talk.await() }
        val waits = CopyOnWriteArrayList<Int>()
        scheduler.submit("work", onPositionChanged = { waits += it }, needsSlot = false) {
            steps += "reads"
            steps += "free slot: ${scheduler.takeFreeSlot("work")}"
            scheduler.takeSlot("work")
            steps += "changes"
        }

        assertTrue(awaitUntil { steps.size == 2 && scheduler.isQueued("work") })
        assertEquals(listOf("reads", "free slot: false"), steps.toList())
        assertEquals("talk takes no room from the others", 1, scheduler.activeCount())
        build.complete(Unit)
        assertTrue(awaitUntil { steps.size == 3 })
        assertEquals(listOf(1), waits.toList())
        assertTrue(awaitUntil { scheduler.activeCount() == 0 })

        assertTrue("a job that only talked can take a free slot", scheduler.takeFreeSlot("talk"))
        assertEquals(1, scheduler.activeCount())
        talk.complete(Unit)
        assertTrue(awaitUntil { scheduler.activeCount() == 0 })
        assertFalse("a finished job gets none", scheduler.takeFreeSlot("talk"))
    }

    @Test
    fun aChatMessageCanBeStoppedWhileItWaits() {
        val scheduler = VpsJobScheduler(maxConcurrent = 1, scope = scope)
        val build = CompletableDeferred<Unit>()
        scheduler.submit("build") { build.await() }
        val worked = AtomicInteger()
        scheduler.submit("work", needsSlot = false) {
            scheduler.takeSlot("work")
            worked.incrementAndGet()
        }
        assertTrue(awaitUntil { scheduler.isQueued("work") })
        assertTrue(scheduler.cancel("work"))
        build.complete(Unit)
        assertTrue(awaitUntil { scheduler.activeCount() == 0 && !scheduler.isQueued("work") })
        Thread.sleep(50)
        assertEquals(0, worked.get())
        assertEquals(0, scheduler.activeCount())
    }

    @Test
    fun `kuyruktayken iptal edilen is hic baslamaz`() {
        val scheduler = VpsJobScheduler(maxConcurrent = 1, scope = scope)
        val started = CopyOnWriteArrayList<String>()
        val gate = java.util.concurrent.CountDownLatch(1)

        scheduler.submit("job-1") {
            started += "job-1"
            gate.await()
        }
        scheduler.submit("job-2") { started += "job-2" }
        scheduler.submit("job-3") { started += "job-3" }

        assertTrue(awaitUntil { started == listOf("job-1") })
        assertTrue(scheduler.cancelQueued("job-2"))
        assertFalse(scheduler.isQueued("job-2"))
        assertEquals(1, scheduler.queuePosition("job-3"))

        gate.countDown()
        assertTrue(awaitUntil { started.contains("job-3") })
        Thread.sleep(100)
        assertFalse(started.contains("job-2"))
    }

    @Test
    fun `varsayilan sinir uc ve gecersiz deger varsayilana doner`() {
        assertEquals(3, VpsJobScheduler.DEFAULT_MAX_CONCURRENT_JOBS)
        assertEquals(3, VpsJobScheduler.resolveMaxConcurrentJobs { null })
        assertEquals(3, VpsJobScheduler.resolveMaxConcurrentJobs { "0" })
        assertEquals(3, VpsJobScheduler.resolveMaxConcurrentJobs { "-2" })
        assertEquals(3, VpsJobScheduler.resolveMaxConcurrentJobs { "abc" })
        assertEquals(5, VpsJobScheduler.resolveMaxConcurrentJobs { "5" })
    }

    @Test
    fun `tek islik akis dogrudan baslar queued olmaz`() {
        val scheduler = VpsJobScheduler(maxConcurrent = 3, scope = scope)
        val ran = AtomicInteger(0)
        val queued = AtomicInteger(0)
        scheduler.submit("job-1", onQueued = { queued.incrementAndGet() }) {
            ran.incrementAndGet()
        }
        assertTrue(awaitUntil { ran.get() == 1 })
        assertEquals(0, queued.get())
    }
}
