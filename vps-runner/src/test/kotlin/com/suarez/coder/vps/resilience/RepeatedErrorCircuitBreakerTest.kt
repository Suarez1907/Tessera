package com.suarez.coder.vps.resilience

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RepeatedErrorCircuitBreakerTest {
    private class FakeClock(
        var now: Long = 1_000L,
    ) {
        fun advance(ms: Long) {
            now += ms
        }
    }

    private fun breaker(clock: FakeClock) = RepeatedErrorCircuitBreaker(nowMs = { clock.now })

    private val sig =
        ErrorSignature.normalize("openai", "gpt-5.4", 429, "Rate limit exceeded, retry after 30s")

    @Test
    fun `first error continues`() {
        val breaker = breaker(FakeClock())
        val outcome = breaker.record("job-1", sig)
        assertEquals(CircuitDecision.CONTINUE, outcome.decision)
        assertNull(outcome.lesson)
        assertNull(outcome.alertSummary)
    }

    @Test
    fun `second consecutive identical error aborts job with harness_error lesson`() {
        val clock = FakeClock()
        val breaker = breaker(clock)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        val outcome = breaker.record("job-1", sig)
        assertEquals(CircuitDecision.ABORT_JOB, outcome.decision)
        val lesson = outcome.lesson
        assertNotNull(lesson)
        assertEquals("harness_error", lesson!!.getString("type"))
        assertEquals("job-1", lesson.getString("jobId"))
        assertEquals("openai", lesson.getString("provider"))
        assertEquals("gpt-5.4", lesson.getString("model"))
        assertEquals(429, lesson.getInt("httpCode"))
        assertEquals("hard_stop", lesson.getString("status"))
        assertTrue(lesson.getString("lessonId").startsWith("harness-"))
        assertEquals(clock.now, lesson.getLong("recordedAtMs"))
    }

    @Test
    fun `non-consecutive different error resets counter`() {
        val breaker = breaker(FakeClock())
        val other = ErrorSignature.normalize("openai", "gpt-5.4", 500, "Internal server error")
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", other).decision)
        // sig seen once, then other once, then sig again: never two in a row.
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", other).decision)
        // Now two in a row abort.
        assertEquals(CircuitDecision.ABORT_JOB, breaker.record("job-1", other).decision)
    }

    @Test
    fun `same error in different jobs does not abort the job`() {
        val breaker = breaker(FakeClock())
        // Only 2 distinct jobs here, below the quarantine threshold of 3.
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-2", sig).decision)
    }

    @Test
    fun `three distinct jobs within one hour trigger quarantine`() {
        val clock = FakeClock()
        val breaker = breaker(clock)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-2", sig).decision)
        clock.advance(10 * 60_000L)
        val outcome = breaker.record("job-3", sig)
        assertEquals(CircuitDecision.QUARANTINE_PROVIDER, outcome.decision)
        assertNotNull(outcome.alertSummary)
        assertTrue(outcome.alertSummary!!.contains("openai/gpt-5.4"))
        assertTrue(outcome.alertSummary!!.contains("429"))
        assertEquals(clock.now + RepeatedErrorCircuitBreaker.DEFAULT_COOLDOWN_MS, outcome.quarantineUntilMs)
        assertTrue(breaker.isQuarantined("openai", "gpt-5.4"))
    }

    @Test
    fun `quarantine window expiry does not count old jobs`() {
        val clock = FakeClock()
        val breaker = breaker(clock)
        breaker.record("job-1", sig)
        clock.advance(61 * 60_000L) // job-1 falls out of the 60-minute window
        breaker.record("job-2", sig)
        val outcome = breaker.record("job-3", sig)
        // Only two jobs inside the window now: no quarantine.
        assertEquals(CircuitDecision.CONTINUE, outcome.decision)
        assertFalse(breaker.isQuarantined("openai", "gpt-5.4"))
    }

    @Test
    fun `cooldown expiry lifts quarantine`() {
        val clock = FakeClock()
        val breaker = breaker(clock)
        breaker.record("job-1", sig)
        breaker.record("job-2", sig)
        breaker.record("job-3", sig)
        assertTrue(breaker.isQuarantined("openai", "gpt-5.4"))
        clock.advance(RepeatedErrorCircuitBreaker.DEFAULT_COOLDOWN_MS + RepeatedErrorCircuitBreaker.DEFAULT_WINDOW_MS + 1)
        assertFalse(breaker.isQuarantined("openai", "gpt-5.4"))
        // After the cooldown the pair is usable again: a fresh job's first error continues.
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-4", sig).decision)
    }

    @Test
    fun `error during active quarantine returns quarantine decision without new lesson`() {
        val clock = FakeClock()
        val breaker = breaker(clock)
        breaker.record("job-1", sig)
        breaker.record("job-2", sig)
        breaker.record("job-3", sig)
        val outcome = breaker.record("job-4", sig)
        assertEquals(CircuitDecision.QUARANTINE_PROVIDER, outcome.decision)
        assertNull(outcome.lesson)
        assertEquals(outcome.quarantineUntilMs, clock.now + RepeatedErrorCircuitBreaker.DEFAULT_COOLDOWN_MS)
    }

    @Test
    fun `clearQuarantine lifts quarantine early`() {
        val breaker = breaker(FakeClock())
        breaker.record("job-1", sig)
        breaker.record("job-2", sig)
        breaker.record("job-3", sig)
        assertTrue(breaker.isQuarantined("openai", "gpt-5.4"))
        breaker.clearQuarantine("openai", "gpt-5.4")
        assertFalse(breaker.isQuarantined("openai", "gpt-5.4"))
    }

    @Test
    fun `forgetJob resets per-job consecutive counter`() {
        val breaker = breaker(FakeClock())
        breaker.record("job-1", sig)
        breaker.forgetJob("job-1")
        // Counter was dropped, so this is a fresh first error, not an abort.
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
    }

    @Test
    fun `normalization collapses volatile tokens`() {
        val a = ErrorSignature.normalize("OpenAI", "GPT-5.4", 429, "req_abc123 failed at 2024-05-01T12:00:00Z id 9f8e7d6c5b4a")
        val b = ErrorSignature.normalize("openai", "gpt-5.4", 429, "REQ_ABC123 failed at 2024-06-02T13:05:00Z id 1a2b3c4d5e6f")
        assertEquals(a, b)
        assertEquals("openai", a.provider)
        assertEquals("gpt-5.4", a.model)
    }

    @Test
    fun `different http codes are different signatures`() {
        val a = ErrorSignature.normalize("openai", "gpt-5.4", 429, "rate limit")
        val b = ErrorSignature.normalize("openai", "gpt-5.4", 500, "rate limit")
        assertFalse(a == b)
    }

    @Test
    fun `custom thresholds are honored`() {
        val breaker =
            RepeatedErrorCircuitBreaker(
                nowMs = { 0L },
                consecutiveAbortThreshold = 3,
                quarantineJobThreshold = 2,
            )
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.CONTINUE, breaker.record("job-1", sig).decision)
        assertEquals(CircuitDecision.ABORT_JOB, breaker.record("job-1", sig).decision)
        // A second job with the same signature hits the threshold of 2 distinct jobs.
        assertEquals(CircuitDecision.QUARANTINE_PROVIDER, breaker.record("job-2", sig).decision)
    }
}
