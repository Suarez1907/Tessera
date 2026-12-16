package com.suarez.coder.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuotaExhaustionPolicyTest {
    @Test
    fun nonTransientQuotaSignaturesAreDetectedCaseInsensitively() {
        assertTrue(RetryPolicy.isQuotaExhausted(429, """{"error":{"code":"insufficient_quota"}}"""))
        assertTrue(RetryPolicy.isQuotaExhausted(429, "Quota Has Been Exhausted for this token-plan"))
        assertTrue(RetryPolicy.isQuotaExhausted(429, "Please check your BILLING details"))
    }

    @Test
    fun ordinaryRateLimitsAndOtherStatusesRemainTransient() {
        assertFalse(RetryPolicy.isQuotaExhausted(429, "rate limit reached; try again soon"))
        assertFalse(RetryPolicy.isQuotaExhausted(503, "insufficient_quota"))
        assertFalse(RetryPolicy.isQuotaExhausted(400, "billing address is invalid"))
    }
}
