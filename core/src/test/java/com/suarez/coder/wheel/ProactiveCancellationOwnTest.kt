package com.suarez.coder.wheel

import com.suarez.coder.mesh.FailureRootCauseExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProactiveCancellationOwnTest {
    @Test fun bypassRethrowsCancellation() = runBlocking {
        val bus = SemanticWheelBus()
        try {
            bus.executeNodeWithBypass<String>(WheelNode.PLANNER, currentGear = WheelGear.values().last()) {
                throw CancellationException("kullanici-durdurdu")
            }
            fail("bypass edilmemeli")
        } catch (ce: CancellationException) {
            assertEquals("kullanici-durdurdu", ce.message)
        }
    }

    @Test fun bypassGenericThrowable() = runBlocking {
        val bus = SemanticWheelBus()
        val result = bus.executeNodeWithBypass<String>(WheelNode.PLANNER, currentGear = WheelGear.values().last()) {
            throw IllegalStateException("boom")
        }
        assertTrue(result.bypassed)
        assertNull(result.value)
    }

    @Test fun cancelledWaiter() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        assertTrue(ledger.tryAcquireFileLocks("holder", listOf("src/X.kt")).acquired)
        val waiter = async(start = CoroutineStart.UNDISPATCHED) {
            ledger.withFileLocks("w1", listOf("src/X.kt")) { 1 }
        }
        yield()
        waiter.cancel(CancellationException("kullanici-durdurdu"))
        try { waiter.await(); fail() } catch (ce: CancellationException) { }
        ledger.releaseFileLocks("holder")
        val r = ledger.withFileLocks("w2", listOf("src/X.kt")) { 42 }
        assertEquals(42, r)
        assertFalse(ledger.fileLocks.containsKey("src/X.kt"))
    }

    @Test fun redeclaration() {
        val log = "e: file:///home/u/coder/app/src/main/java/a/Foo.kt:3:7 Redeclaration: class Foo\n" +
            "e: file:///home/u/coder/app/src/main/java/a/Bar.kt:5:12 Redeclaration: enum class Mode\n" +
            (1..20).joinToString("\n") { "e: file:///x/F$it.kt:$it:1 Unresolved reference: q$it" }
        val digest = FailureRootCauseExtractor.extractStructured(log)
        val formatted = digest.format()
        assertEquals("Redeclaration", digest.errorType)
        assertTrue(formatted, formatted.contains(FailureRootCauseExtractor.REDECLARATION_HINT))
        assertTrue(formatted.contains("Aynı pakette zaten tanımlı sınıf/enum adını yeniden tanımlama; mevcut tipi kullan veya benzersiz ad ver."))
        assertTrue(digest.summaryLines.size <= FailureRootCauseExtractor.MAX_LINES)
        val normal = FailureRootCauseExtractor.extractStructured("e: file:///x/A.kt:1:1 Unresolved reference: foo")
        assertFalse(normal.format().contains(FailureRootCauseExtractor.REDECLARATION_HINT))
        assertEquals("KotlinCompileError", normal.errorType)
    }
}
