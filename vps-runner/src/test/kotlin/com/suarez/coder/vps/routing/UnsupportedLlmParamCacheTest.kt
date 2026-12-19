package com.suarez.coder.vps.routing

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UnsupportedLlmParamCacheTest {
    private fun payload() = JSONObject().put("model", "m").put("reasoning_effort", "high").put("temperature", 0.2)

    @Test
    fun recordedParamIsStrippedUpfrontForSameEndpointAndModelOnly() {
        val cache = UnsupportedLlmParamCache()
        cache.record("https://api.x.ai/v1/", "Grok-4", listOf("reasoning_effort"))

        val same = payload()
        assertEquals(listOf("reasoning_effort"), cache.stripKnownUnsupported("https://API.x.ai/v1", "grok-4", same))
        assertTrue(!same.has("reasoning_effort") && same.has("temperature"))

        val otherModel = payload()
        cache.stripKnownUnsupported("https://api.x.ai/v1", "grok-5", otherModel)
        assertTrue(otherModel.has("reasoning_effort"))

        val otherEndpoint = payload()
        cache.stripKnownUnsupported("https://other.test/v1", "grok-4", otherEndpoint)
        assertTrue(otherEndpoint.has("reasoning_effort"))
    }

    @Test
    fun concurrentRecordsAreAllKept() {
        val cache = UnsupportedLlmParamCache()
        val threads = (1..8).map { i -> Thread { cache.record("u", "m", listOf("p$i", "reasoning_effort")) } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(9, cache.unsupported("u", "m").size)
    }
}
