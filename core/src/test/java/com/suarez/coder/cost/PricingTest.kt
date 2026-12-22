package com.suarez.coder.cost

import com.suarez.coder.llm.Usage
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PricingTest {
    private var tempDir: File? = null

    @Before
    fun setUp() {
        Pricing.clearDynamicPrices()
        PricingCatalogSync.resetForTest()
        tempDir = Files.createTempDirectory("pricing-sync-test").toFile()
    }

    @After
    fun tearDown() {
        Pricing.clearDynamicPrices()
        PricingCatalogSync.resetForTest()
        tempDir?.deleteRecursively()
        tempDir = null
    }

    @Test
    fun usageCostTakesPriorityOverTableEstimateWhenPositive() {
        val reported =
            Usage(
                input = 100_000L,
                output = 10_000L,
                cached = 0L,
                thoughts = 0L,
                actualUsd = 0.04215,
            )
        val tablePrice = Price(input = 15.0, output = 60.0, cachedInput = 3.75)
        assertEquals(0.04215, Pricing.cost(reported, tablePrice), 1e-12)

        // Zero or negative reported cost falls back to the table calculation.
        val zeroReported = reported.copy(actualUsd = 0.0)
        assertEquals(1.5 + 0.6, Pricing.cost(zeroReported, tablePrice), 1e-9)

        val negativeReported = reported.copy(actualUsd = -1.0)
        assertEquals(1.5 + 0.6, Pricing.cost(negativeReported, tablePrice), 1e-9)
    }

    @Test
    fun usageParseCostUsdSupportsCostAndTotalCost() {
        val withCost = JSONObject().put("prompt_tokens", 10).put("cost", 0.00314)
        assertEquals(0.00314, Usage.parseCostUsd(withCost)!!, 1e-12)

        val withTotalCost = JSONObject().put("prompt_tokens", 10).put("total_cost", 0.0195)
        assertEquals(0.0195, Usage.parseCostUsd(withTotalCost)!!, 1e-12)

        val zeroCost = JSONObject().put("cost", 0.0)
        assertEquals(null, Usage.parseCostUsd(zeroCost))

        val negativeCost = JSONObject().put("total_cost", -0.5)
        assertEquals(null, Usage.parseCostUsd(negativeCost))

        val summed = Usage(input = 10, actualUsd = 0.01) + Usage(output = 20, actualUsd = 0.025)
        assertEquals(0.035, summed.actualUsd!!, 1e-12)
    }

    @Test
    fun parsesOpenRouterCatalogJsonAndConvertsPerTokenToPerMillion() {
        val body =
            JSONObject()
                .put(
                    "data",
                    JSONArray()
                        .put(
                            JSONObject()
                                .put("id", "anthropic/claude-sonnet-4.6")
                                .put(
                                    "pricing",
                                    JSONObject()
                                        .put("prompt", "0.000003")
                                        .put("completion", "0.000015")
                                        .put("input_cache_read", "0.0000003"),
                                ),
                        ).put(
                            JSONObject()
                                .put("id", "custom/no-cache-price")
                                .put(
                                    "pricing",
                                    JSONObject()
                                        .put("prompt", 0.000002)
                                        .put("completion", 0.000008),
                                ),
                        ).put(
                            JSONObject()
                                .put("id", "openrouter/auto")
                                .put(
                                    "pricing",
                                    JSONObject()
                                        .put("prompt", "-1")
                                        .put("completion", "-1"),
                                ),
                        ).put(
                            JSONObject()
                                .put("id", "meta-llama/llama-4-maverick:free")
                                .put(
                                    "pricing",
                                    JSONObject()
                                        .put("prompt", "0")
                                        .put("completion", "0"),
                                ),
                        ),
                ).toString()

        val parsed = PricingCatalogSync.parseOpenRouterModelsJson(body)

        assertEquals(3, parsed.size)
        val claude = parsed.getValue("anthropic/claude-sonnet-4.6")
        assertEquals(3.0, claude.input, 1e-9)
        assertEquals(15.0, claude.output, 1e-9)
        assertEquals(0.30, claude.cachedInput, 1e-9)

        val noCache = parsed.getValue("custom/no-cache-price")
        assertEquals(2.0, noCache.input, 1e-9)
        assertEquals(8.0, noCache.output, 1e-9)
        assertEquals(2.0, noCache.cachedInput, 1e-9)

        assertFalse("Dynamic sentinel -1 must be skipped", parsed.containsKey("openrouter/auto"))
        val free = parsed.getValue("meta-llama/llama-4-maverick:free")
        assertEquals(0.0, free.input, 1e-9)
        assertEquals(0.0, free.output, 1e-9)
    }

    @Test
    fun syncIfNeededFetchesUnauthenticatedCaches24hAndFailsSilentlyOffline() =
        runBlocking {
            val server = MockWebServer()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    JSONObject()
                        .put(
                            "data",
                            JSONArray().put(
                                JSONObject()
                                    .put("id", "vendor/dynamic-model-x")
                                    .put(
                                        "pricing",
                                        JSONObject()
                                            .put("prompt", "0.0000012")
                                            .put("completion", "0.0000048")
                                            .put("input_cache_read", "0.00000012"),
                                    ),
                            ),
                        ).toString(),
                ),
            )
            server.start()
            try {
                val cacheFile = File(tempDir!!, "pricing_cache.json")
                val t0 = 1_700_000_000_000L

                val first =
                    PricingCatalogSync.syncIfNeeded(
                        catalogUrl = server.url("/api/v1/models").toString(),
                        httpClient = OkHttpClient(),
                        cacheFile = cacheFile,
                        nowMs = t0,
                    )
                assertTrue(first.ok)
                assertFalse(first.fromCache)
                assertEquals(1, first.modelCount)
                assertEquals(1.2, Pricing.defaultFor("vendor/dynamic-model-x").input, 1e-9)
                assertEquals(4.8, Pricing.defaultFor("vendor/dynamic-model-x").output, 1e-9)
                assertEquals(0.12, Pricing.defaultFor("vendor/dynamic-model-x").cachedInput, 1e-9)
                val recorded = server.takeRequest()
                assertEquals("GET", recorded.method)
                assertEquals(null, recorded.getHeader("Authorization"))

                // Within 24h TTL: uses memory cache without hitting network.
                val second =
                    PricingCatalogSync.syncIfNeeded(
                        catalogUrl = server.url("/api/v1/models").toString(),
                        httpClient = OkHttpClient(),
                        cacheFile = cacheFile,
                        nowMs = t0 + 60_000L,
                    )
                assertTrue(second.ok)
                assertTrue(second.fromCache)
                assertEquals(1, server.requestCount)

                // After memory reset, disk cache still warms dynamic prices within 24h without network.
                Pricing.clearDynamicPrices()
                PricingCatalogSync.resetForTest()
                val third =
                    PricingCatalogSync.syncIfNeeded(
                        catalogUrl = server.url("/api/v1/models").toString(),
                        httpClient = OkHttpClient(),
                        cacheFile = cacheFile,
                        nowMs = t0 + 120_000L,
                    )
                assertTrue(third.ok)
                assertTrue(third.fromCache)
                assertEquals(1.2, Pricing.defaultFor("vendor/dynamic-model-x").input, 1e-9)
                assertEquals(1, server.requestCount)

                // Server error / offline fails silently without throwing or wiping existing dynamic prices.
                server.enqueue(MockResponse().setResponseCode(503).setBody("unavailable"))
                val failed =
                    PricingCatalogSync.syncIfNeeded(
                        catalogUrl = server.url("/api/v1/models").toString(),
                        httpClient = OkHttpClient(),
                        cacheFile = cacheFile,
                        forceRefresh = true,
                        nowMs = t0 + PricingCatalogSync.CACHE_TTL_MS + 1_000L,
                    )
                assertFalse(failed.ok)
                assertEquals(1.2, Pricing.defaultFor("vendor/dynamic-model-x").input, 1e-9)
            } finally {
                server.shutdown()
            }
        }

    @Test
    fun normalizesRegionalProviderAndVersionPrefixesAndSeedsBedrockAndNim() {
        // Seeded Bedrock fallbacks
        for (ergoId in listOf("amazon.ergo-1.0", "global.amazon.ergo-1.0-v1:0")) {
            val p = Pricing.defaultFor(ergoId)
            assertEquals("input mismatch for $ergoId", 1.00, p.input, 1e-9)
            assertEquals("output mismatch for $ergoId", 3.00, p.output, 1e-9)
            assertEquals("cached mismatch for $ergoId", 0.03, p.cachedInput, 1e-9)
        }
        for (novaProId in listOf("amazon.nova-pro", "us.amazon.nova-pro-v1:0", "eu.amazon.nova-pro")) {
            val p = Pricing.defaultFor(novaProId)
            assertEquals(0.80, p.input, 1e-9)
            assertEquals(3.20, p.output, 1e-9)
            assertEquals(0.20, p.cachedInput, 1e-9)
        }
        for (nova2LiteId in listOf("amazon.nova-2-lite", "apac.amazon.nova-2-lite-v1:0", "global.amazon.nova-2-lite")) {
            val p = Pricing.defaultFor(nova2LiteId)
            assertEquals(0.30, p.input, 1e-9)
            assertEquals(2.50, p.output, 1e-9)
            assertEquals(0.075, p.cachedInput, 1e-9)
        }

        // Cross-provider normalization: Bedrock/Direct/Vertex/OpenRouter forms
        val claudeSonnet = Pricing.defaultFor("us.anthropic.claude-sonnet-4-6-v1:0")
        assertEquals(3.00, claudeSonnet.input, 1e-9)
        assertEquals(15.00, claudeSonnet.output, 1e-9)

        val claudeHaiku = Pricing.defaultFor("global.anthropic.claude-haiku-4-5-20251001-v1:0")
        assertEquals(1.00, claudeHaiku.input, 1e-9)
        assertEquals(5.00, claudeHaiku.output, 1e-9)

        val gpt = Pricing.defaultFor("openai.gpt-5.4-20251101")
        assertEquals(2.50, gpt.input, 1e-9)
        assertEquals(10.00, gpt.output, 1e-9)

        val gem = Pricing.defaultFor("models/gemini-2.5-pro")
        assertEquals(1.25, gem.input, 1e-9)
        assertEquals(10.00, gem.output, 1e-9)

        val ds = Pricing.defaultFor("deepseek.deepseek-chat")
        assertEquals(0.14, ds.input, 1e-9)

        // Seeded NIM zero-cost model remains $0 even when dynamic catalog has nemotron-3-ultra
        Pricing.registerDynamicPrices(mapOf("nvidia/nemotron-3-ultra" to Price(0.60, 1.80, 0.60)))
        val nimZero = Pricing.defaultFor("nvidia/nemotron-3-ultra-550b")
        assertEquals(0.0, nimZero.input, 1e-9)
        assertEquals(0.0, nimZero.output, 1e-9)
        assertTrue(Pricing.isFreeModel("nvidia/nemotron-3-ultra-550b", nimZero))

        // AMD Token Lab free-points tier models are $0
        val amdDs = Pricing.defaultFor("amd_tokenlab/DeepSeek-V4.1-Flash")
        assertEquals(0.0, amdDs.input, 1e-9)
        assertEquals(0.0, amdDs.output, 1e-9)
        assertTrue(Pricing.isFreeModel("amd_tokenlab/DeepSeek-V4.1-Flash", amdDs))

        val amdGemma = Pricing.defaultFor("amd-tokenlab/Gemma-4-31B-IT")
        assertEquals(0.0, amdGemma.input, 1e-9)
        assertEquals(0.0, amdGemma.output, 1e-9)
        assertTrue(Pricing.isFreeModel("amd-tokenlab/Gemma-4-31B-IT", amdGemma))
    }

    @Test
    fun pricingLayersSettingsOverridesOverDynamicOverBuiltIn() {
        Pricing.registerDynamicPrices(
            mapOf(
                "anthropic/claude-sonnet-4.6" to Price(2.80, 14.00, 0.28),
                "amazon/nova-pro" to Price(0.70, 2.80, 0.175),
            ),
        )
        // B15: the OpenRouter catalog never overrides a Bedrock regional variant; the hand-entered table wins.
        assertEquals(3.00, Pricing.defaultFor("us.anthropic.claude-sonnet-4-6-v1:0").input, 1e-9)
        assertEquals(0.80, Pricing.defaultFor("us.amazon.nova-pro-v1:0").input, 1e-9)
        // An OpenRouter-style id still takes the dynamic catalog price.
        assertEquals(2.80, Pricing.defaultFor("anthropic/claude-sonnet-4.6").input, 1e-9)

        // Settings overrides still take highest priority
        val overrides = Pricing.parseOverrides("claude-sonnet-4-6 = 9.0, 27.0, 0.9")
        assertEquals(9.0, Pricing.priceFor("us.anthropic.claude-sonnet-4-6-v1:0", overrides).input, 1e-9)

        // :free models stay zero-cost even when base model is in dynamic catalog
        val freePrice = Pricing.defaultFor("anthropic/claude-sonnet-4.6:free")
        assertEquals(0.0, freePrice.input, 1e-9)
        assertEquals(0.0, freePrice.output, 1e-9)
    }

    @Test
    fun normalizesAzureFoundryKimiAndMaiModelsAgainstDynamicCatalogAndRealisticFallback() {
        // 1) Offline / differing-slug fallback returns official Azure Foundry USD pricing (never $0.00 or tiny mispriced pro default)
        for (kimiSlug in listOf("Kimi-K3.1-Pro", "azure_ai/Kimi-K3.1-Pro", "azure/kimi-k3-1-pro", "moonshotai/kimi-k3.1-pro")) {
            val price = Pricing.defaultFor(kimiSlug)
            assertEquals("Expected Kimi-K3.1-Pro fallback input for $kimiSlug", 2.00, price.input, 1e-9)
            assertEquals("Expected Kimi-K3.1-Pro fallback output for $kimiSlug", 10.00, price.output, 1e-9)
            assertEquals("Expected Kimi-K3.1-Pro fallback cachedInput for $kimiSlug", 0.20, price.cachedInput, 1e-9)
        }
        for (maiSlug in listOf("MAI-Thinking-1", "azure_ai/MAI-Thinking-1", "azure/mai-thinking-1", "microsoft/mai-thinking-1", "mai-thinking-2")) {
            val price = Pricing.defaultFor(maiSlug)
            assertEquals("Expected MAI-Thinking-1 fallback input for $maiSlug", 2.00, price.input, 1e-9)
            assertEquals("Expected MAI-Thinking-1 fallback output for $maiSlug", 8.00, price.output, 1e-9)
            assertEquals("Expected MAI-Thinking-1 fallback cachedInput for $maiSlug", 0.20, price.cachedInput, 1e-9)
        }

        // 2) B15: a registered OpenRouter catalog price never reprices Azure ids; the hand-entered table is checked first.
        Pricing.registerDynamicPrices(
            mapOf(
                "moonshotai/kimi-k3.1-pro" to Price(2.00, 8.00, 0.50),
                "microsoft/mai-1-thinking" to Price(3.20, 12.80, 0.80),
            ),
        )
        val azureKimi = Pricing.defaultFor("azure_ai/Kimi-K3.1-Pro")
        assertEquals(2.00, azureKimi.input, 1e-9)
        assertEquals(10.00, azureKimi.output, 1e-9)

        val azureMai = Pricing.defaultFor("MAI-Thinking-1")
        assertEquals(2.00, azureMai.input, 1e-9)
        assertEquals(8.00, azureMai.output, 1e-9)

        // The OpenRouter-style id itself still uses the catalog.
        val orKimi = Pricing.defaultFor("moonshotai/kimi-k3.1-pro")
        assertEquals(2.00, orKimi.input, 1e-9)
        assertEquals(8.00, orKimi.output, 1e-9)

        val sessionCost = Pricing.cost(Usage(input = 100_000L, output = 20_000L, cached = 0L), azureKimi)
        assertEquals(0.40, sessionCost, 1e-9)
    }

    @Test
    fun azureFoundryAndBedrockModelsResolveRealisticPerMillionRatesAndCost() {
        val dsPro = Pricing.defaultFor("DeepSeek-V4-Pro")
        assertEquals(0.60, dsPro.input, 1e-9)
        assertEquals(2.40, dsPro.output, 1e-9)
        assertEquals(0.14, dsPro.cachedInput, 1e-9)

        val dsFlash = Pricing.defaultFor("azure_ai/DeepSeek-V4.1-Flash")
        assertEquals(0.30, dsFlash.input, 1e-9)
        assertEquals(1.20, dsFlash.output, 1e-9)
        assertEquals(0.03, dsFlash.cachedInput, 1e-9)

        val ergoGlobal = Pricing.defaultFor("global.amazon.ergo-1.0")
        assertEquals(1.00, ergoGlobal.input, 1e-9)
        assertEquals(3.00, ergoGlobal.output, 1e-9)
        assertEquals(0.03, ergoGlobal.cachedInput, 1e-9)

        // The US inference profile costs a tenth more than the global one, in every part.
        for (id in listOf("us.amazon.ergo-1.0", "us.amazon.ergo-1.0-v1:0")) {
            val ergoRegional = Pricing.defaultFor(id)
            assertEquals(1.10, ergoRegional.input, 1e-9)
            assertEquals(3.30, ergoRegional.output, 1e-9)
            assertEquals(0.033, ergoRegional.cachedInput, 1e-9)
            assertEquals(1.375, ergoRegional.cacheWrite!!, 1e-9)
        }

        // Uncataloged model variants in the same Azure/Bedrock families use realistic fallbacks (not $0.0036 cached)
        val futureErgo = Pricing.defaultFor("global.amazon.ergo-2.0")
        assertEquals(1.00, futureErgo.input, 1e-9)
        assertEquals(3.00, futureErgo.output, 1e-9)

        val futureDsPro = Pricing.defaultFor("DeepSeek-V4.2-Pro")
        assertEquals(0.60, futureDsPro.input, 1e-9)
        assertEquals(2.40, futureDsPro.output, 1e-9)
        assertEquals(0.14, futureDsPro.cachedInput, 1e-9)

        // Realistic multi-turn session on Azure Kimi-K3.1-Pro: 1M in (600k cached), 200k out -> $2.92 (not $0.029)
        val kimiPrice = Pricing.defaultFor("Kimi-K3.1-Pro")
        val realisticCost =
            Pricing.cost(
                Usage(input = 1_000_000L, output = 200_000L, cached = 600_000L),
                kimiPrice,
            )
        assertEquals(2.92, realisticCost, 1e-6)

        // Zero-cost dynamic promotional slug must NOT poison paid bare lookup for Azure Kimi-K3.1-Pro
        Pricing.registerDynamicPrices(mapOf("partner/kimi-k3.1-pro" to Price(0.0, 0.0, 0.0)))
        val stillPaid = Pricing.defaultFor("Kimi-K3.1-Pro")
        assertEquals(2.00, stillPaid.input, 1e-9)
        assertEquals(10.00, stillPaid.output, 1e-9)
        assertEquals(0.20, stillPaid.cachedInput, 1e-9)
    }

    @Test
    fun b15_cloudRoutedIdsNeverPickUpOpenRouterCatalogPrices() {
        // An OpenRouter catalog entry that shares a vendor slug with an Azure/Bedrock id must not reprice it.
        Pricing.registerDynamicPrices(
            mapOf(
                "deepseek/deepseek-v4-pro" to Price(9.99, 9.99, 9.99),
                "openai/o4-mini" to Price(9.00, 9.00, 9.00),
                "x-ai/grok-3" to Price(9.00, 9.00, 9.00),
            ),
        )
        val dsPro = Pricing.defaultFor("azure_ai/DeepSeek-V4-Pro")
        assertEquals(0.60, dsPro.input, 1e-9)
        assertEquals(2.40, dsPro.output, 1e-9)

        val o4 = Pricing.defaultFor("azure/o4-mini")
        assertEquals(1.10, o4.input, 1e-9)
        assertEquals(4.40, o4.output, 1e-9)

        assertTrue(Pricing.isCloudRouted("azure_ai/DeepSeek-V4-Pro"))
        assertTrue(Pricing.isCloudRouted("us.anthropic.claude-sonnet-4-6-v1:0"))
        assertFalse(Pricing.isCloudRouted("openrouter/deepseek/deepseek-v4-pro"))
        assertFalse(Pricing.isCloudRouted("deepseek/deepseek-v4-pro"))
    }

    @Test
    fun b16_every_allowlisted_model_has_an_explicit_price_row() {
        // Each row: allowlisted id, input, output, cachedInput (USD per 1M tokens).
        val rows = listOf(
            Triple("o4-mini", 1.10, 4.40),
            Triple("azure_ai/o4-mini", 1.10, 4.40),
        )
        for ((model, input, output) in rows) {
            assertTrue("$model must have an explicit row", Pricing.isKnown(model))
            val p = Pricing.defaultFor(model)
            assertEquals(model, input, p.input, 1e-9)
            assertEquals(model, output, p.output, 1e-9)
        }
    }

    @Test
    fun b16_unpriced_model_is_reported_as_unknown_and_highest_tier_covers_the_chain() {
        assertFalse(Pricing.isKnown("some-unlisted-model-x"))
        // The highest tier across a chain is component-wise, so an unpriced model never gets a cheaper rate than the chain.
        val tier = Pricing.highestTier(listOf("o4-mini", "deepseek-reasoner"))
        assertEquals(1.10, tier.input, 1e-9)
        assertEquals(4.40, tier.output, 1e-9)
    }

    @Test
    fun effectiveInputPriceAppliesCacheHitRatioAndClampsIt() {
        val p = Price(1.00, 4.00, 0.10)
        assertEquals(1.00, Pricing.effectiveInputPrice(p, 0.0), 1e-9)
        assertEquals(0.10, Pricing.effectiveInputPrice(p, 1.0), 1e-9)
        assertEquals(0.55, Pricing.effectiveInputPrice(p, 0.5), 1e-9)
        assertEquals(1.00, Pricing.effectiveInputPrice(p, Double.NaN), 1e-9)
        assertEquals(0.10, Pricing.effectiveInputPrice(p, 7.0), 1e-9)
    }

    @Test
    fun grokFastModelsAreNotPricedAsGrok4() {
        // speed-v4a stopped 8 of 12 jobs at the $0.50 cap because grok-4-1-fast-reasoning was billed at Grok 4
        // prices ($3 / $15 per 1M) instead of its own ($0.20 / $0.50 per 1M).
        for (model in listOf(
            "grok-4-1-fast-reasoning",
            "grok-4-1-fast-non-reasoning",
            "x-ai/grok-4.1-fast",
            "azure/grok-4-1-fast-reasoning",
            "grok-4-fast-reasoning",
        )) {
            val p = Pricing.defaultFor(model)
            assertEquals(model, 0.20, p.input, 1e-9)
            assertEquals(model, 0.50, p.output, 1e-9)
            assertEquals(model, 0.05, p.cachedInput, 1e-9)
        }
        val grok4 = Pricing.defaultFor("grok-4")
        assertEquals(3.00, grok4.input, 1e-9)
    }

    @Test
    fun decemberTwentySixAuditPricesResolveForAzureAndBedrockIds() {
        // Each row: model id, input, output, cachedInput (USD per 1M tokens).
        val rows = listOf(
            Row("openai.gpt-oss-120b-1:0", 0.15, 0.60, 0.075),
            Row("openai.gpt-oss-20b-1:0", 0.07, 0.30, 0.035),
            Row("deepseek.v3.2", 0.62, 1.85, 0.31),
            Row("mistral.devstral-2-123b", 0.40, 2.00, 0.20),
            Row("global.amazon.nova-2-lite-v1:0", 0.30, 2.50, 0.075),
            Row("amazon.nova-micro-v1:0", 0.035, 0.14, 0.00875),
            Row("global.anthropic.claude-sonnet-4-6", 3.00, 15.00, 0.30),
            Row("global.moonshotai.kimi-k3.1", 2.00, 10.00, 0.20),
            Row("zai.glm-5", 0.60, 2.20, 0.15),
            Row("zai.glm-4.7", 0.45, 1.80, 0.11),
            Row("minimax.minimax-m2.5", 0.30, 1.20, 0.03),
            Row("Kimi-K2.7-Code", 0.95, 4.00, 0.19),
            Row("grok-4.6", 2.00, 6.00, 0.50),
            Row("grok-4-1-fast-reasoning", 0.20, 0.50, 0.05),
            Row("DeepSeek-V4.1-Flash-1017", 0.30, 1.20, 0.03),
            Row("deepseek-flash", 0.30, 1.20, 0.006),
            Row("mistral-large-4-latest", 0.70, 2.10, 0.175),
        )
        for (row in rows) {
            val p = Pricing.defaultFor(row.model)
            assertEquals("input mismatch for ${row.model}", row.input, p.input, 1e-9)
            assertEquals("output mismatch for ${row.model}", row.output, p.output, 1e-9)
            assertEquals("cached mismatch for ${row.model}", row.cached, p.cachedInput, 1e-9)
            assertTrue("${row.model} must be a table price, not a fallback", Pricing.isKnown(row.model))
        }

        // Open-weight Bedrock models in the audit table resolve to their own table entries.
        assertEquals(0.15, Pricing.defaultFor("openai/gpt-oss-120b").input, 1e-9)
        assertEquals(0.07, Pricing.defaultFor("openai.gpt-oss-20b").input, 1e-9)
        assertEquals(0.035, Pricing.defaultFor("amazon.nova-micro").input, 1e-9)
        assertEquals(0.06, Pricing.defaultFor("amazon.nova-lite").input, 1e-9)
    }

    @Test
    fun tokensWrittenToTheCacheCostTheirOwnPrice() {
        // 100K of input: 90K read from the cache, 8K stored in it, 2K neither.
        val call = Usage(input = 100_000, output = 1_000, cached = 90_000, cacheWrite = 8_000)
        assertEquals(0.0022 + 0.011 + 0.00297 + 0.0033, Pricing.cost(call, Pricing.defaultFor("us.amazon.ergo-1.0")), 1e-9)
        assertEquals("a provider without such a price takes them as input", 0.010 * 0.20 + 0.090 * 0.05 + 0.001 * 0.50, Pricing.cost(call, Price(0.20, 0.50, 0.05)), 1e-9)
        assertEquals("both calls count", 16_000L, (call + call).cacheWrite)
        assertEquals("the highest tier never makes them cheaper than input", 2.00, Pricing.highestTier(listOf("us.amazon.ergo-1.0", "grok-4.6")).cacheWrite!!, 1e-9)
    }

    /** Read on 2026-12-22 at https://platform.claude.com/docs/en/about-claude/pricing. */
    @Test
    fun claudeModelsHaveThePricesOfTheirVersion() {
        val rows =
            listOf(
                Row("claude-opus-5-6", 4.00, 20.00, 0.20),
                Row("global.anthropic.claude-opus-5-6", 4.00, 20.00, 0.20),
                Row("anthropic/claude-opus-5.5", 4.00, 20.00, 0.20),
                Row("claude-opus-5", 5.00, 25.00, 0.50),
                Row("claude-opus-4-7", 5.00, 25.00, 0.50),
                Row("claude-sonnet-5-6", 2.00, 10.00, 0.10),
                Row("claude-sonnet-5", 2.00, 10.00, 0.20),
                Row("claude-sonnet-4-5-20250929", 3.00, 15.00, 0.30),
                Row("claude-fable-5-2", 8.00, 40.00, 0.20),
                Row("claude-haiku-4-5", 1.00, 5.00, 0.10),
            )
        for (row in rows) {
            val p = Pricing.defaultFor(row.model)
            assertEquals(row.model, listOf(row.input, row.output, row.cached, row.input * 1.25), listOf(p.input, p.output, p.cachedInput, p.cacheWrite))
        }
    }

    @Test
    fun aLongPromptOfHaikuCostsFiveTimesAsMuch() {
        val haiku = Pricing.defaultFor("claude-haiku-5-5")
        val short = Usage(input = 100_000, output = 1_000, cached = 90_000, cacheWrite = 10_000)
        assertEquals(0.00125 + 0.0009 + 0.0005, Pricing.cost(short, haiku), 1e-9)
        assertEquals(5 * (0.0000001 + 0.00125 + 0.0009 + 0.0005), Pricing.cost(short.copy(input = 100_001), haiku), 1e-9)
        assertEquals("an estimate for an unknown model reckons with it", 0.50, Pricing.highestTier(listOf("claude-haiku-5-5")).input, 1e-9)
    }

    private data class Row(val model: String, val input: Double, val output: Double, val cached: Double)
}

class PricingOverflowModelsTest {
    @org.junit.Test
    fun bedrockOverflowModelsHaveExactPrices() {
        for (m in listOf("qwen.qwen3-coder-next", "deepseek.v3.2", "openai.gpt-oss-120b-1:0", "DeepSeek-V4.1-Flash")) {
            org.junit.Assert.assertTrue("$m known", Pricing.isKnown(m))
        }
        org.junit.Assert.assertEquals(Price(0.20, 1.00, 0.05), Pricing.defaultFor("qwen.qwen3-coder-next"))
    }
}
