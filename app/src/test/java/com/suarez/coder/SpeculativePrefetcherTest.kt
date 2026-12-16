package com.suarez.coder

import com.suarez.coder.prefetch.SpeculativePrefetcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeculativePrefetcherTest {
    @Test
    fun debouncesDraftSkipsWarmOnMeteredAndExpiresAfterTtl() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        var clock = 1_000L
        val prefetcher = SpeculativePrefetcher(debounceMs = 50L, minChars = 18, ttlMs = 90_000L, nowProvider = { clock })
        var resolveCalls = 0
        var warmCalls = 0
        val envMetered = SpeculativePrefetcher.EnvironmentState(enabled = true, isMetered = true, isPowerSaveMode = false)

        prefetcher.onDraftChanged(scope, "OpenAiCompatClient streaming bug", envMetered, { resolveCalls++; listOf("OpenAiCompatClient.kt") }, { warmCalls++; true })
        prefetcher.onDraftChanged(scope, "OpenAiCompatClient streaming bug fix", envMetered, { resolveCalls++; listOf("OpenAiCompatClient.kt") }, { warmCalls++; true })
        advanceTimeBy(120L)
        runCurrent()

        assertEquals(1, resolveCalls)
        assertEquals(0, warmCalls)
        val snap = prefetcher.consumeIfFresh()
        assertNotNull(snap)
        assertFalse(snap!!.cloudLlmCalled)
        assertFalse(snap.warmedSandbox)

        clock += 95_000L
        assertNull(prefetcher.consumeIfFresh())
        assertTrue(snap.statusLine().contains("0 ms"))
    }
}
