package com.suarez.coder.wheel

import com.suarez.coder.mesh.FailureRootCauseExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Proaktif kök-neden sağlamlaştırma (fix/proactive-landmine-hardening):
 * 1) `CancellationException` hiçbir `catch (t: Throwable)` bloğunda yutulmaz (SemanticWheelBus / NpuVirtualMemoryMmu).
 * 2) `Redeclaration` derleme hatalarında kök-neden özetine kesin düzeltme ipucu eklenir.
 */
class ProactiveCancellationCoreTest {

    @Test
    fun executeNodeWithBypass_rethrowsCancellationExceptionInsteadOfBypassing() = runBlocking {
        val bus = SemanticWheelBus()
        try {
            bus.executeNodeWithBypass(
                node = WheelNode.PLANNER,
                timeoutMs = 2_000L,
                currentGear = WheelGear.GEAR_2_BALANCED,
            ) {
                throw CancellationException("kullanici-durdurdu")
            }
            fail("CancellationException yutulup kısa devre yapılmamalı; yeniden fırlatılmalı")
        } catch (ce: CancellationException) {
            assertEquals("kullanici-durdurdu", ce.message)
        }
    }

    @Test
    fun executeNodeWithBypass_genericThrowableStillBypasses() = runBlocking {
        val bus = SemanticWheelBus()
        val result = bus.executeNodeWithBypass(
            node = WheelNode.PLANNER,
            timeoutMs = 2_000L,
            currentGear = WheelGear.GEAR_2_BALANCED,
        ) {
            throw IllegalStateException("LLM HTTP 400")
        }
        assertTrue(result.bypassed)
        org.junit.Assert.assertNull(result.value)
    }

    @Test
    fun withFileLocks_cancelledWaiterRethrowsCancellationAndDoesNotBlockNextWorker() = runBlocking {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        assertTrue(ledger.tryAcquireFileLocks("holder", listOf("src/X.kt")).acquired)
        try {
            withTimeout(150L) {
                ledger.withFileLocks("waiter", listOf("src/X.kt")) { "ok" }
            }
            fail("Kilit bekleyen işçi iptal edilince CancellationException yeniden fırlatılmalı")
        } catch (tce: TimeoutCancellationException) {
            // Beklenen: iptal (timeout) waiter.await() üzerinden CE olarak yayılır ve yutulmaz.
        }
        ledger.releaseFiles("holder", listOf("src/X.kt"))
        val r = withTimeout(2_000L) { ledger.withFileLocks("next", listOf("src/X.kt")) { 42 } }
        assertEquals(42, r)
        assertFalse(ledger.fileLocks.containsKey("src/X.kt"))
    }

    @Test
    fun failureRootCause_redeclarationAddsExactFixHint() {
        val log = """
            e: file:///opt/workspaces/coder/app/src/main/java/com/suarez/coder/Foo.kt:12:5 Redeclaration: class Foo
            FAILURE: Build failed with an exception.
        """.trimIndent()
        val digest = FailureRootCauseExtractor.extractStructured(log)
        assertEquals("Redeclaration", digest.errorType)
        val formatted = digest.format()
        assertTrue(formatted.contains(FailureRootCauseExtractor.REDECLARATION_HINT))
        assertTrue(
            formatted.contains(
                "Aynı pakette zaten tanımlı sınıf/enum adını yeniden tanımlama; mevcut tipi kullan veya benzersiz ad ver.",
            ),
        )
        assertTrue(digest.summaryLines.size <= FailureRootCauseExtractor.MAX_LINES)
    }

    @Test
    fun failureRootCause_normalKotlinErrorHasNoRedeclarationHint() {
        val log = "e: file:///opt/workspaces/coder/app/src/main/java/com/suarez/coder/Bar.kt:3:9 Unresolved reference: world"
        val formatted = FailureRootCauseExtractor.extract(log)
        assertFalse(formatted.contains(FailureRootCauseExtractor.REDECLARATION_HINT))
    }
}
