package com.suarez.coder.cost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FreeTierPoolRouterTest {
    private var now: Long = 1_000_000L

    private fun endpoint(
        id: String,
        provider: String = "NVIDIA_NIM",
        model: String = "nvidia/nemotron-3-ultra",
        rpm: Int = 15,
        tpm: Int = 60_000,
        priority: Int = 0,
        enabled: Boolean = true,
    ) = FreePoolEndpoint(
        id = id,
        label = "Uç $id",
        provider = provider,
        model = model,
        baseUrl = "https://example.test/$id/v1",
        apiKey = "sk-$id",
        rpmLimit = rpm,
        tpmLimit = tpm,
        priority = priority,
        enabled = enabled,
    )

    private fun router(vararg eps: FreePoolEndpoint) = FreeTierPoolRouter(eps.toList(), clock = { now })

    // ------------------------------------------------------------ sert ücretsiz guard

    @Test
    fun paidProvidersAreHardExcludedByGuard() {
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("AZURE_AI", "gpt-4"))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("AWS_BEDROCK", "amazon.nova-pro"))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("ANTHROPIC", "claude-opus-4.6"))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("DEEPSEEK", "deepseek-chat"))
        // Bilinmeyen sağlayıcı fail-safe reddedilir.
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("OPENAI", "gpt-5.4"))
    }

    @Test
    fun freeProvidersAreAllowed() {
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("NVIDIA_NIM", "meta-llama/llama-4-maverick"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("AMD_TOKENLAB", "DeepSeek-V4.1-Flash"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("amd-tokenlab", "Gemma-4-31B-IT"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("GEMINI", "gemini-2.5-flash"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("QWEN", "qwen3-coder"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("CUSTOM_FREE", "llama-3.1-70b"))
    }

    @Test
    fun openRouterOnlyAllowedForFreeModels() {
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("OPENROUTER", "deepseek/deepseek-chat:free"))
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier("openrouter", "QWEN/QWEN3:Free"))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("OPENROUTER", "anthropic/claude-sonnet-4.6"))
        assertFalse(FreeTierPoolRouter.isAllowedInFreeTier("OPENROUTER", "deepseek/deepseek-chat"))
    }

    @Test
    fun paidEndpointInPoolIsExcludedFromRotation() {
        val r =
            router(
                endpoint("paid", provider = "AZURE_AI", model = "gpt-4"),
                endpoint("free1"),
            )
        assertEquals(listOf("free1"), r.rotationOrder().map { it.id })
        assertEquals(listOf("paid"), r.rejectedEndpoints().map { it.id })
        assertEquals("free1", r.select()!!.endpoint.id)
    }

    @Test
    fun disabledEndpointIsExcluded() {
        val r = router(endpoint("a", enabled = false), endpoint("b"))
        assertEquals(listOf("b"), r.rotationOrder().map { it.id })
        assertEquals("b", r.select()!!.endpoint.id)
    }

    // ------------------------------------------------------------ yapışkan seçim

    @Test
    fun initialSelectionPicksHighestPriorityAndIsSticky() {
        val r = router(endpoint("low", priority = 5), endpoint("high", priority = 1))
        val first = r.select()!!
        assertEquals("high", first.endpoint.id)
        assertEquals("initial", first.switchReason)
        assertNull(first.switchedFromId)

        val second = r.select()!!
        assertEquals("high", second.endpoint.id)
        assertNull(second.switchedFromId)
        assertNull(second.switchReason)
        assertEquals(1, r.status().rotationCount)
    }

    // ------------------------------------------------------------ cooldown rotasyonu

    @Test
    fun rateLimitResponseTriggersCooldownRotation() {
        val r = router(endpoint("a"), endpoint("b"), endpoint("c"))
        assertEquals("a", r.select()!!.endpoint.id)

        r.recordResponse("a", httpStatus = 429, now = now)
        val next = r.select()!!
        assertEquals("b", next.endpoint.id)
        assertEquals("a", next.switchedFromId)
        assertEquals("cooldown", next.switchReason)
    }

    @Test
    fun serverErrorAlsoRotates() {
        val r = router(endpoint("a"), endpoint("b"))
        r.select()
        r.recordResponse("a", httpStatus = 503, now = now)
        val next = r.select()!!
        assertEquals("b", next.endpoint.id)
        assertEquals("cooldown", next.switchReason)
    }

    @Test
    fun rotationWrapsBackToFirstInOrder() {
        val r = router(endpoint("a"), endpoint("b"), endpoint("c"))
        assertEquals("a", r.select()!!.endpoint.id)

        // a ve b kısa cooldown, c uzun cooldown → c'den sonra a'ya döneriz (1 → 2 → 3 → 1).
        r.recordResponse("a", 429, RateLimitSnapshot(retryAfterSeconds = 10L), now = now)
        assertEquals("b", r.select()!!.endpoint.id)
        r.recordResponse("b", 429, RateLimitSnapshot(retryAfterSeconds = 10L), now = now)
        assertEquals("c", r.select()!!.endpoint.id)
        r.recordResponse("c", 429, RateLimitSnapshot(retryAfterSeconds = 30L), now = now)

        // Hepsi cooldown: uygun uç yok.
        assertNull(r.select())

        // a ve b'nin cooldown'u bitti, c hâlâ dolu → c'den a'ya sarma.
        now += 11_000L
        val wrapped = r.select()!!
        assertEquals("a", wrapped.endpoint.id)
        assertEquals("c", wrapped.switchedFromId)
        assertEquals("cooldown", wrapped.switchReason)
    }

    @Test
    fun cooldownExpiresAndEndpointBecomesAvailableAgain() {
        val r = router(endpoint("a"))
        r.select()
        r.recordResponse("a", 429, RateLimitSnapshot(retryAfterSeconds = 5L), now = now)
        assertNull(r.select())
        now += 6_000L
        val again = r.select()!!
        assertEquals("a", again.endpoint.id)
    }

    // ------------------------------------------------------------ proaktif rotasyon

    @Test
    fun proactiveRotationNearRpmLimitCyclesThroughPool() {
        // rpmLimit=3, headroom=1 → 2 istekte proaktif olarak döner.
        val r =
            router(
                endpoint("a", rpm = 3),
                endpoint("b", rpm = 3),
                endpoint("c", rpm = 3),
            )
        assertEquals("a", r.select()!!.endpoint.id)
        r.recordResponse("a", 200, now = now)
        r.recordResponse("a", 200, now = now)

        val b = r.select()!!
        assertEquals("b", b.endpoint.id)
        assertEquals("a", b.switchedFromId)
        assertEquals("proactive_rpm", b.switchReason)

        r.recordResponse("b", 200, now = now)
        r.recordResponse("b", 200, now = now)
        val c = r.select()!!
        assertEquals("c", c.endpoint.id)
        assertEquals("proactive_rpm", c.switchReason)

        r.recordResponse("c", 200, now = now)
        r.recordResponse("c", 200, now = now)
        // a'nın penceresi doldu ama zaman ilerlemedi; hepsi proaktif eşikte → sırayla a'ya döner.
        val wrapped = r.select()!!
        assertNotNull(wrapped.endpoint)
        assertEquals("a", wrapped.endpoint.id)
    }

    @Test
    fun proactiveDoesNotRotateWhenSingleEndpoint() {
        val r = router(endpoint("only", rpm = 3))
        assertEquals("only", r.select()!!.endpoint.id)
        r.recordResponse("only", 200, now = now)
        r.recordResponse("only", 200, now = now)
        // Alternatif yok: tek uçta kal (yapışkan), hard limit dolmadıkça.
        assertEquals("only", r.select()!!.endpoint.id)
    }

    // ------------------------------------------------------------ limitler

    @Test
    fun hardRpmLimitMakesEndpointUnavailable() {
        val r = router(endpoint("a", rpm = 2))
        r.select()
        r.recordResponse("a", 200, now = now)
        r.recordResponse("a", 200, now = now)
        assertNull(r.select())
    }

    @Test
    fun tpmLimitExhaustsEndpoint() {
        val r = router(endpoint("a", rpm = 100, tpm = 1_000))
        r.select()
        r.recordResponse("a", 200, tokensUsed = 1_000L, now = now)
        assertNull(r.select())
    }

    @Test
    fun slidingWindowFreesRpmCapacityAfterSixtySeconds() {
        val r = router(endpoint("a", rpm = 2))
        r.select()
        r.recordResponse("a", 200, now = now)
        r.recordResponse("a", 200, now = now)
        assertNull(r.select())
        now += FreeTierPoolRouter.RATE_WINDOW_MS + 1L
        assertEquals("a", r.select()!!.endpoint.id)
    }

    // ------------------------------------------------------------ fail-fast & bekleme

    @Test
    fun noCandidatesSelectOrThrowFailsFastWithFreeMessage() {
        val r = router(endpoint("paid", provider = "ANTHROPIC", model = "claude"))
        val ex = assertThrows(FreeTierPoolException::class.java) { r.selectOrThrow() }
        assertTrue(ex.message!!.contains("ücretsiz"))
        assertTrue(ex.message!!.contains("ücretli") || ex.message!!.contains("yapılandırın"))
    }

    @Test
    fun allCooldownWaitMsIsPositive() {
        val r = router(endpoint("a"), endpoint("b"))
        r.select()
        r.recordResponse("a", 429, RateLimitSnapshot(retryAfterSeconds = 60L), now = now)
        r.select() // b
        r.recordResponse("b", 429, RateLimitSnapshot(retryAfterSeconds = 30L), now = now)
        val wait = r.waitMsUntilNextAvailable()!!
        assertTrue(wait > 0L)
        assertTrue(wait <= 30_000L)
    }

    // ------------------------------------------------------------ durum & sırlar

    @Test
    fun statusReportsActiveAndCooldownStates() {
        val r = router(endpoint("a"), endpoint("b"))
        r.select()
        val activeStatus = r.status()
        assertEquals("a", activeStatus.activeEndpointId)
        assertEquals("Uç a", activeStatus.activeEndpointLabel)
        assertEquals(EndpointState.ACTIVE, activeStatus.endpoints.first { it.id == "a" }.state)
        assertEquals(EndpointState.READY, activeStatus.endpoints.first { it.id == "b" }.state)

        r.recordResponse("a", 429, RateLimitSnapshot(retryAfterSeconds = 45L), now = now)
        val cooled = r.status()
        val aStatus = cooled.endpoints.first { it.id == "a" }
        assertEquals(EndpointState.COOLDOWN, aStatus.state)
        assertTrue(aStatus.cooldownRemainingSec in 44..45)
        assertTrue(cooled.renderSummary().contains("COOLDOWN"))
    }

    @Test
    fun wipeSecretsClearsAllEndpointKeys() {
        val a = endpoint("a")
        val b = endpoint("b")
        val r = router(a, b)
        r.select()
        r.wipeSecrets()
        assertEquals("", a.apiKey)
        assertEquals("", b.apiKey)
    }

    @Test
    fun duplicateIdsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            FreeTierPoolRouter(listOf(endpoint("dup"), endpoint("dup")))
        }
    }

    @Test
    fun zeroRemainingHeaderExpiresAfterRateWindow() {
        val r = router(endpoint("a"))
        r.selectOrThrow()
        r.recordResponse("a", 200, RateLimitSnapshot(remainingRequests = 0, remainingTokens = 0), now = now)
        assertNull(r.select(now))
        assertEquals(60_000L, r.waitMsUntilNextAvailable(now))
        now += 60_000L
        assertNotNull(r.select(now))
        assertNull(r.status(now).endpoints.single().remainingRequests)
    }

    @Test
    fun quotaExhaustedPaymentRequiredCoolsOnlyThatEndpoint() {
        val r = router(endpoint("a"), endpoint("b", priority = 1))
        assertEquals("a", r.selectOrThrow().endpoint.id)
        r.recordResponse("a", 402, now = now)
        val next = r.selectOrThrow(now)
        assertEquals("b", next.endpoint.id)
        assertEquals(60_000L, r.status(now).endpoints.first { it.id == "a" }.cooldownRemainingSec * 1_000L)
    }
}
