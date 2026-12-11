package com.suarez.coder.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryPolicyTest {
    @Test
    fun secondsAndFractionsAndCap() {
        assertEquals(3_000L, RetryPolicy.retryAfterMs("3", 60_000))
        assertEquals(1_500L, RetryPolicy.retryAfterMs(" 1.5 ", 60_000))
        assertEquals(60_000L, RetryPolicy.retryAfterMs("3600", 60_000))
        assertNull(RetryPolicy.retryAfterMs("-1", 60_000))
        assertNull(RetryPolicy.retryAfterMs("soon", 60_000))
        assertNull(RetryPolicy.retryAfterMs(null, 60_000))
    }

    @Test
    fun httpDateIsRelativeToNow() {
        val now = java.time.ZonedDateTime.parse("Wed, 21 Oct 2026 07:28:00 GMT", java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        assertEquals(10_000L, RetryPolicy.retryAfterMs("Wed, 21 Oct 2026 07:28:10 GMT", 60_000, now))
        assertEquals(0L, RetryPolicy.retryAfterMs("Wed, 21 Oct 2026 07:27:00 GMT", 60_000, now))
    }

    @Test
    fun exponentialAndTransient() {
        assertEquals(1_500L, RetryPolicy.exponentialMs(1, 1_500, 30_000))
        assertEquals(6_000L, RetryPolicy.exponentialMs(3, 1_500, 30_000))
        assertEquals(30_000L, RetryPolicy.exponentialMs(40, 1_500, 30_000))
        assertTrue(RetryPolicy.isTransientStatus(529))
        assertTrue(RetryPolicy.isTransientStatus(503))
        assertFalse(RetryPolicy.isTransientStatus(400))
    }
}
