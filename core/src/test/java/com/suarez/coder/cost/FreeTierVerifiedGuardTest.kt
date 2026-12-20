package com.suarez.coder.cost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-5: Gemini and Qwen/DashScope endpoints need an explicit verifiedFreeTier, because the name alone can bill a paid key. */
class FreeTierVerifiedGuardTest {
    private fun ep(id: String, provider: String, model: String, verified: Boolean) =
        FreePoolEndpoint(id, id, provider, model, "https://example.test/v1", verifiedFreeTier = verified)

    @Test
    fun gemini_is_dropped_until_the_endpoint_is_verified() {
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier(ep("g", "GEMINI", "gemini-2.5-flash", false)))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier(ep("g", "GEMINI", "gemini-2.5-flash", true)))
    }

    @Test
    fun qwen_and_dashscope_need_verification_too() {
        for (provider in listOf("QWEN", "ALIBABA_QWEN", "DASHSCOPE")) {
            assertFalse(provider, FreeTierPoolRouter.isAllowedInFreeTier(ep("q", provider, "qwen3-coder", false)))
            assertTrue(provider, FreeTierPoolRouter.isAllowedInFreeTier(ep("q", provider, "qwen3-coder", true)))
        }
    }

    @Test
    fun providers_that_are_free_by_construction_are_unchanged() {
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier(ep("n", "NVIDIA_NIM", "m", false)))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier(ep("c", "CUSTOM_FREE", "m", false)))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier(ep("a", "AZURE_AI", "gpt-5.4", true)))
    }

    @Test
    fun the_router_never_selects_an_unverified_gemini_endpoint() {
        val router = FreeTierPoolRouter(listOf(ep("g", "GEMINI", "gemini-2.5-flash", false)), clock = { 0L })
        assertEquals(1, router.rejectedEndpoints().size)
        assertEquals(null, router.select(0L))
    }

    @Test
    fun the_default_is_unverified() {
        assertFalse(FreePoolEndpoint("g", "g", "GEMINI", "m", "https://x").verifiedFreeTier)
    }
}
