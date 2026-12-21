package com.suarez.coder.mesh

import com.suarez.coder.wheel.NpuVirtualMemoryMmu
import com.suarez.coder.wheel.SemanticWheelBus
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RedeclarationHintTest {

    @Test
    fun redeclarationAddsHint() {
        val log = "e: file:///w/coder/app/src/main/java/A.kt:12:1 Redeclaration: class Foo\n" +
            "e: file:///w/coder/app/src/main/java/B.kt:3:1 Redeclaration: class Foo"
        val out = FailureRootCauseExtractor.extract(log)
        assertTrue(out, out.contains(FailureRootCauseExtractor.REDECLARATION_HINT))
        assertTrue(out.lines().size <= FailureRootCauseExtractor.MAX_LINES)
    }

    @Test
    fun normalErrorHasNoHint() {
        val out = FailureRootCauseExtractor.extract("e: file:///w/A.kt:12:5 Unresolved reference: foo")
        assertFalse(out.contains(FailureRootCauseExtractor.REDECLARATION_HINT))
    }

    @Test
    fun bypassRethrowsCancellation() = runBlocking {
        val bus = SemanticWheelBus()
        try {
            bus.executeNodeWithBypass<String>(WheelNode.PLANNER, currentGear = WheelGear.values().last()) {
                throw CancellationException("user stop")
            }
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        val r = bus.executeNodeWithBypass<String>(WheelNode.PLANNER, currentGear = WheelGear.values().last()) {
            throw IllegalStateException("boom")
        }
        assertTrue(r.bypassed)
    }

    @Test
    fun cancelledWaiterDoesNotBlock() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        val release = CompletableDeferred<Unit>()
        val locked = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            ledger.withFileLocks("h", listOf("a.kt")) { locked.complete(Unit); release.await() }
        }
        locked.await()
        var ran = false
        val w1 = launch(Dispatchers.Default) { ledger.withFileLocks("w1", listOf("a.kt")) { ran = true } }
        val w2 = async(Dispatchers.Default) { ledger.withFileLocks("w2", listOf("a.kt")) { "ok" } }
        withTimeout(2_000) { while (ledger.lockConflictCount < 2) yield() }
        w1.cancel(); w1.join()
        release.complete(Unit); holder.join()
        assertFalse(ran)
        assertEquals("ok", withTimeout(2_000) { w2.await() })
        assertTrue(ledger.fileLocks.isEmpty())
    }
}
