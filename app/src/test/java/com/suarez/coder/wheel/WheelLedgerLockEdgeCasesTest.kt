package com.suarez.coder.wheel

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class WheelLedgerLockEdgeCasesTest {

    @Test
    fun tryAcquireFileLocks_normalizesPathsAndPreventsPartialLockAcquisition() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()

        val d1 = ledger.tryAcquireFileLocks("worker-A", listOf("./src/Shared.kt"))
        assertTrue(d1.acquired)
        assertEquals(listOf("src/Shared.kt"), d1.requestedFiles)
        assertEquals(mapOf("src/Shared.kt" to "worker-A"), ledger.fileLocks)

        // Different path spellings pointing to the same file must collide; no partial lock on A.kt or C.kt!
        val d2 = ledger.tryAcquireFileLocks(
            workerId = "worker-B",
            files = listOf("src/A.kt", "src\\Shared.kt", "/src/Shared.kt", "src/C.kt"),
        )
        assertFalse(d2.acquired)
        assertEquals(listOf("src/Shared.kt"), d2.conflictingFiles)
        assertEquals(mapOf("src/Shared.kt" to "worker-A"), d2.holderByFile)
        assertEquals(1, ledger.lockConflictCount)
        assertEquals(
            "Conflicting request must not leave partial locks behind",
            mapOf("src/Shared.kt" to "worker-A"),
            ledger.fileLocks,
        )

        // Same worker re-acquiring its own file plus an additional file succeeds without conflict
        val d3 = ledger.tryAcquireFileLocks("worker-A", listOf("/src/Shared.kt", "src/Extra.kt"))
        assertTrue(d3.acquired)
        assertTrue(d3.conflictingFiles.isEmpty())
        assertEquals(1, ledger.lockConflictCount)
        assertEquals(
            mapOf("src/Extra.kt" to "worker-A", "src/Shared.kt" to "worker-A"),
            ledger.fileLocks,
        )

        // Another worker cannot release worker-A's locks
        ledger.releaseFiles("worker-B", listOf("src/Shared.kt", "src/Extra.kt"))
        assertEquals(2, ledger.fileLocks.size)

        // Partial release by owner frees only the specified file
        ledger.releaseFiles("worker-A", listOf("./src/Shared.kt"))
        assertEquals(mapOf("src/Extra.kt" to "worker-A"), ledger.fileLocks)

        // Now worker-B can acquire src/Shared.kt without affecting worker-A's src/Extra.kt
        val d4 = ledger.tryAcquireFileLocks("worker-B", listOf("src/Shared.kt"))
        assertTrue(d4.acquired)
        assertEquals(
            mapOf("src/Extra.kt" to "worker-A", "src/Shared.kt" to "worker-B"),
            ledger.fileLocks,
        )

        // releaseFileLocks frees only the specified worker
        ledger.releaseFileLocks("worker-A")
        assertEquals(mapOf("src/Shared.kt" to "worker-B"), ledger.fileLocks)
    }

    @Test
    fun tryAcquireFileLocks_handlesEmptyBlankFilesAndBlankWorkerId() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()

        val empty = ledger.tryAcquireFileLocks("worker-1", listOf("", "   ", "/", "./"))
        assertTrue(empty.acquired)
        assertTrue(empty.requestedFiles.isEmpty())
        assertTrue(ledger.fileLocks.isEmpty())

        val blankWorker = ledger.tryAcquireFileLocks("   ", listOf("src/Main.kt"))
        assertTrue(blankWorker.acquired)
        assertEquals("worker", blankWorker.workerId)
        assertEquals(mapOf("src/Main.kt" to "worker"), ledger.fileLocks)
    }

    @Test
    fun withFileLocks_serializesSameFileContentionEvenUnderReversedMultiFileOrderNoDeadlock() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val completed = Collections.synchronizedList(ArrayList<String>())

        // AB-BA order: worker-1 asks [Z, A], worker-2 asks [A, Z], worker-3 asks [./src/A.kt]
        val results = withTimeout(5_000L) {
            listOf(
                async(Dispatchers.Default) {
                    ledger.withFileLocks("worker-1", listOf("src/Z.kt", "src/A.kt")) {
                        val cur = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, cur) }
                        delay(35L)
                        completed += "worker-1"
                        active.decrementAndGet()
                        "w1"
                    }
                },
                async(Dispatchers.Default) {
                    ledger.withFileLocks("worker-2", listOf("src/A.kt", "src/Z.kt")) {
                        val cur = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, cur) }
                        delay(35L)
                        completed += "worker-2"
                        active.decrementAndGet()
                        "w2"
                    }
                },
                async(Dispatchers.Default) {
                    ledger.withFileLocks("worker-3", listOf("./src\\A.kt")) {
                        val cur = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, cur) }
                        delay(20L)
                        completed += "worker-3"
                        active.decrementAndGet()
                        "w3"
                    }
                },
            ).awaitAll()
        }

        assertEquals(listOf("w1", "w2", "w3"), results)
        assertEquals("Overlapping workers must never overlap in critical section", 1, peak.get())
        assertEquals(3, completed.size)
        assertTrue("Expected at least 1 lock conflict across 3 contending workers", ledger.lockConflictCount >= 1)
        assertTrue("All locks must be cleaned up after completion", ledger.fileLocks.isEmpty())
    }

    @Test
    fun withFileLocks_releasesLockOnExceptionAndWakesWaitingWorker() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val holderEntered = CompletableDeferred<Unit>()
        val waiterStarted = CompletableDeferred<Unit>()

        val failingJob = async(Dispatchers.Default) {
            try {
                ledger.withFileLocks("worker-fail", listOf("src/Hot.kt")) {
                    holderEntered.complete(Unit)
                    waiterStarted.await()
                    delay(20L)
                    throw IllegalStateException("patch failed")
                }
                fail("Expected IllegalStateException")
            } catch (e: IllegalStateException) {
                e.message
            }
        }

        val recoveringJob = async(Dispatchers.Default) {
            holderEntered.await()
            waiterStarted.complete(Unit)
            withTimeout(3_000L) {
                ledger.withFileLocks("worker-recover", listOf("src/Hot.kt")) {
                    assertEquals("worker-recover", ledger.fileLocks["src/Hot.kt"])
                    "recovered"
                }
            }
        }

        assertEquals("patch failed", failingJob.await())
        assertEquals("recovered", recoveringJob.await())
        assertTrue(ledger.fileLocks.isEmpty())
    }

    @Test
    fun withFileLocks_cancelledWaiterDoesNotBlockSubsequentWaiters() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val releaseHolder = CompletableDeferred<Unit>()
        val holderLocked = CompletableDeferred<Unit>()

        val holder = launch(Dispatchers.Default) {
            ledger.withFileLocks("worker-hold", listOf("src/Contended.kt")) {
                holderLocked.complete(Unit)
                releaseHolder.await()
            }
        }
        holderLocked.await()

        var waiter1Cancelled = false
        val waiter1 = launch(Dispatchers.Default) {
            try {
                ledger.withFileLocks("worker-wait-1", listOf("src/Contended.kt")) {
                    fail("Cancelled waiter must not acquire lock")
                }
            } catch (ce: CancellationException) {
                waiter1Cancelled = true
                throw ce
            }
        }

        val waiter2 = async(Dispatchers.Default) {
            ledger.withFileLocks("worker-wait-2", listOf("src/Contended.kt")) {
                "waiter-2-ok"
            }
        }

        // Wait until at least one waiter hits contention, then cancel waiter1 and release holder
        withTimeout(2_000L) {
            while (ledger.lockConflictCount < 2) {
                delay(5L)
            }
        }
        waiter1.cancel()
        waiter1.join()
        releaseHolder.complete(Unit)
        holder.join()

        assertTrue(waiter1Cancelled)
        assertEquals("waiter-2-ok", withTimeout(2_000L) { waiter2.await() })
        assertTrue(ledger.fileLocks.isEmpty())
    }

    @Test
    fun withFileLocks_runsDisjointFilesConcurrentlyUsingDeterministicBarrier() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val arrived = AtomicInteger(0)
        val allThreeInCriticalSection = CompletableDeferred<Unit>()

        val filesByWorker = listOf(
            "worker-A" to listOf("src/Alpha.kt"),
            "worker-B" to listOf("src/Beta.kt"),
            "worker-C" to listOf("src/Gamma.kt"),
        )

        val ownersObserved = Collections.synchronizedMap(HashMap<String, String?>())
        val results = withTimeout(3_000L) {
            filesByWorker.map { (wid, files) ->
                async(Dispatchers.Default) {
                    ledger.withFileLocks(wid, files) {
                        ownersObserved[files.single()] = ledger.fileLocks[files.single()]
                        if (arrived.incrementAndGet() == 3) {
                            allThreeInCriticalSection.complete(Unit)
                        }
                        // All 3 workers MUST be inside critical section simultaneously to pass this barrier
                        allThreeInCriticalSection.await()
                        wid
                    }
                }
            }.awaitAll()
        }

        assertEquals(listOf("worker-A", "worker-B", "worker-C"), results)
        assertEquals(0, ledger.lockConflictCount)
        assertEquals("worker-A", ownersObserved["src/Alpha.kt"])
        assertEquals("worker-B", ownersObserved["src/Beta.kt"])
        assertEquals("worker-C", ownersObserved["src/Gamma.kt"])
        assertTrue(ledger.fileLocks.isEmpty())
    }

    @Test
    fun scheduleWaves_splitsOverlappingAndPreHeldLocksWhilePackingDisjointTasksAndClampingMaxParallel() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()

        // Pre-hold src/PreHeld.kt by external worker
        assertTrue(ledger.tryAcquireFileLocks("external-worker", listOf("src/PreHeld.kt")).acquired)

        data class Job(val id: String, val files: List<String>)
        val jobs = listOf(
            Job("T1", listOf("src/PreHeld.kt")),
            Job("T2", listOf("src/A.kt", "src/B.kt")),
            Job("T3", listOf("src/B.kt", "src/C.kt")), // overlaps T2 on B.kt
            Job("T4", listOf("src/D.kt")),
            Job("T5", listOf("src/E.kt")),
            Job("T6", listOf("src/F.kt")),
        )

        // maxParallel = 10 must clamp to 3
        val schedule = ledger.scheduleWaves(
            tasks = jobs,
            workerIdOf = { it.id },
            filesOf = { it.files },
            maxParallel = 10,
        )

        assertTrue("PreHeld conflict must be reported", schedule.serializedConflicts.contains("src/PreHeld.kt"))
        assertTrue("Overlap on B.kt must be reported", schedule.serializedConflicts.contains("src/B.kt"))
        assertTrue("No wave may exceed cap=3", schedule.waves.all { it.size <= 3 })

        // First wave packs up to 3 disjoint unheld tasks: T2, T4, T5
        assertEquals(listOf("T2", "T4", "T5"), schedule.waves[0].map { it.id })
        // Second wave packs T3 and T6 (T1 still conflicts with currentlyHeld)
        assertEquals(listOf("T3", "T6"), schedule.waves[1].map { it.id })
        // Final wave forces remaining pre-held task T1 so scheduler always makes progress
        assertEquals(listOf("T1"), schedule.waves[2].map { it.id })

        // Empty task list returns empty schedule
        val emptySchedule = ledger.scheduleWaves<Job>(emptyList(), { it.id }, { it.files })
        assertTrue(emptySchedule.waves.isEmpty())
        assertTrue(emptySchedule.serializedConflicts.isEmpty())
    }

    @Test
    fun executeLockGuardedTasks_preservesInputOrderAcrossMixedParallelAndSerializedWaves() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val activeOnA = AtomicInteger(0)
        val peakOnA = AtomicInteger(0)
        val wave1BarrierCount = AtomicInteger(0)
        val wave1ParallelReached = CompletableDeferred<Unit>()

        data class Subtask(val id: String, val files: List<String>, val expectParallelInWave1: Boolean)
        val tasks = listOf(
            Subtask("t0-A-first", listOf("src/A.kt"), expectParallelInWave1 = true),
            Subtask("t1-A-second", listOf("./src/A.kt"), expectParallelInWave1 = false),
            Subtask("t2-B", listOf("src/B.kt"), expectParallelInWave1 = true),
            Subtask("t3-C", listOf("src/C.kt"), expectParallelInWave1 = true),
        )

        val outputs = withTimeout(4_000L) {
            ledger.executeLockGuardedTasks(
                tasks = tasks,
                workerIdOf = { it.id },
                filesOf = { it.files },
                maxParallel = 3,
            ) { task ->
                if (task.files.any { it.endsWith("A.kt") }) {
                    val cur = activeOnA.incrementAndGet()
                    peakOnA.updateAndGet { maxOf(it, cur) }
                }
                if (task.expectParallelInWave1) {
                    if (wave1BarrierCount.incrementAndGet() == 3) {
                        wave1ParallelReached.complete(Unit)
                    }
                    wave1ParallelReached.await()
                }
                if (task.files.any { it.endsWith("A.kt") }) {
                    activeOnA.decrementAndGet()
                }
                "done:${task.id}"
            }
        }

        // Output order must match original input order even though t1 ran in wave 2 after t2/t3
        assertEquals(
            listOf("done:t0-A-first", "done:t1-A-second", "done:t2-B", "done:t3-C"),
            outputs,
        )
        assertEquals("Same-file tasks on A.kt must never overlap", 1, peakOnA.get())
        assertTrue("All locks must be released after execution", ledger.fileLocks.isEmpty())
    }

    @Test
    fun executeLockGuardedTasks_maxParallelOneForcesStrictSerialization() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val active = AtomicInteger(0)
        val peak = AtomicInteger(0)

        val disjoint = listOf(
            "w1" to listOf("src/X.kt"),
            "w2" to listOf("src/Y.kt"),
            "w3" to listOf("src/Z.kt"),
        )
        val out = ledger.executeLockGuardedTasks(
            tasks = disjoint,
            workerIdOf = { it.first },
            filesOf = { it.second },
            maxParallel = 1,
        ) { (wid, _) ->
            val cur = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, cur) }
            delay(15L)
            active.decrementAndGet()
            wid
        }

        assertEquals(listOf("w1", "w2", "w3"), out)
        assertEquals(1, peak.get())
        assertTrue(ledger.fileLocks.isEmpty())
        assertEquals(emptyList<String>(), ledger.executeLockGuardedTasks<String, String>(emptyList(), { it }, { emptyList() }) { it })
    }

    @Test
    fun deterministicContractSummary_reflectsActiveLocksOnlyWhenRequested() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        assertTrue(ledger.tryAcquireFileLocks("worker-alpha", listOf("src/Pay.kt")).acquired)

        val withoutLocks = ledger.renderDeterministicContractSummary(includeActiveLocks = false)
        val withLocks = ledger.renderDeterministicContractSummary(includeActiveLocks = true)

        assertFalse(withoutLocks.contains("worker-alpha"))
        assertTrue(withLocks.contains("src/Pay.kt"))
        assertTrue(withLocks.contains("worker-alpha"))
    }
}
