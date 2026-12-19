package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P22b: yerel doğrulama + PR açıldıktan sonra tur bütçesi tüketimi yeşil bir işi ERROR yapmamalı,
 * ama kırmızı / bilinmeyen CI ve değerlendirme / salt-okunur işler eski davranışını korumalı.
 */
class PostPrCompletionPolicyTest {
    private val url = "https://github.com/Suarez1907/Tessera/pull/77"

    // ----------------------------------------------------------- canCompleteWithExistingPr

    @Test
    fun greenBackgroundAndSkippedCiCompleteWithExistingPr() {
        for (status in listOf("GREEN", "BACKGROUND", "SKIPPED")) {
            assertTrue(status, PostPrCompletionPolicy.canCompleteWithExistingPr(url, status, readOnly = false, evalOnly = false))
        }
    }

    @Test
    fun statusComparisonIgnoresCaseAndWhitespace() {
        assertTrue(PostPrCompletionPolicy.canCompleteWithExistingPr(url, " green ", readOnly = false, evalOnly = false))
    }

    @Test
    fun failedTimeoutPendingAndBlankCiNeverCompleteSilently() {
        // Kırmızı veya bilinmeyen CI hata sayılmaya devam eder (ERROR davranışı korunur).
        for (status in listOf("FAILED", "TIMEOUT", "PENDING", "", "UNKNOWN")) {
            assertFalse(status, PostPrCompletionPolicy.canCompleteWithExistingPr(url, status, readOnly = false, evalOnly = false))
        }
    }

    @Test
    fun withoutPrUrlNothingCanBeCompleted() {
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr(null, "GREEN", readOnly = false, evalOnly = false))
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr("", "GREEN", readOnly = false, evalOnly = false))
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr("   ", "GREEN", readOnly = false, evalOnly = false))
    }

    @Test
    fun readOnlyAndEvalOnlyJobsNeverUsePrCompletionPath() {
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr(url, "GREEN", readOnly = true, evalOnly = false))
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr(url, "GREEN", readOnly = false, evalOnly = true))
    }

    // ----------------------------------------------------------- stopReason

    @Test
    fun noStopWhileWithinLimits() {
        assertNull(PostPrCompletionPolicy.stopReason(postPrWorkerTurns = 1, noToolStreak = 0))
        assertNull(PostPrCompletionPolicy.stopReason(postPrWorkerTurns = 1, noToolStreak = 1))
        assertNull(PostPrCompletionPolicy.stopReason(postPrWorkerTurns = PostPrCompletionPolicy.POST_PR_TURN_CAP, noToolStreak = 0))
    }

    @Test
    fun noToolStreakStopsAtLimit() {
        assertEquals(
            PostPrCompletionPolicy.REASON_NO_TOOL_STALL,
            PostPrCompletionPolicy.stopReason(postPrWorkerTurns = 2, noToolStreak = PostPrCompletionPolicy.NO_TOOL_STALL_LIMIT),
        )
    }

    @Test
    fun turnCapStopsRedundantPostPrToolCalls() {
        assertEquals(
            PostPrCompletionPolicy.REASON_TURN_CAP,
            PostPrCompletionPolicy.stopReason(postPrWorkerTurns = PostPrCompletionPolicy.POST_PR_TURN_CAP + 1, noToolStreak = 0),
        )
    }

    @Test
    fun stallReasonTakesPrecedenceOverTurnCap() {
        assertEquals(
            PostPrCompletionPolicy.REASON_NO_TOOL_STALL,
            PostPrCompletionPolicy.stopReason(postPrWorkerTurns = 50, noToolStreak = 3),
        )
    }

    @Test
    fun describeGivesAReasonSpecificMessage() {
        val reasons =
            listOf(
                PostPrCompletionPolicy.REASON_TURN_BUDGET,
                PostPrCompletionPolicy.REASON_TURN_CAP,
                PostPrCompletionPolicy.REASON_NO_TOOL_STALL,
            )
        val messages = reasons.map { PostPrCompletionPolicy.describe(it) }
        assertEquals(3, messages.toSet().size)
        assertTrue(messages.all { it.contains("açık PR") })
    }

    @Test
    fun constantsKeepTheDocumentedLimits() {
        assertEquals(2, PostPrCompletionPolicy.NO_TOOL_STALL_LIMIT)
        assertEquals(10, PostPrCompletionPolicy.POST_PR_TURN_CAP)
        assertFalse(PostPrCompletionPolicy.canCompleteWithExistingPr(url, "FAILED", readOnly = false, evalOnly = false))
    }
}
