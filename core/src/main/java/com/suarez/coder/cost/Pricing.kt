package com.suarez.coder.cost

import com.suarez.coder.llm.Usage
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Prices in USD per 1M tokens. */
data class Price(
    val input: Double,
    val output: Double,
    val cachedInput: Double,
    val storagePerHour: Double = 0.0,
    /** An input token that the provider stores in its prompt cache. Null where it costs the same as any other. */
    val cacheWrite: Double? = null,
    /** A call with more input tokens than this costs [longPromptFactor] times as much. Null where length does not matter. */
    val longPromptFrom: Long? = null,
    val longPromptFactor: Double = 1.0,
) {
    /** What a call costs beyond [longPromptFrom]. */
    fun forLongPrompts(): Price =
        copy(
            input = input * longPromptFactor,
            output = output * longPromptFactor,
            cachedInput = cachedInput * longPromptFactor,
            cacheWrite = cacheWrite?.let { it * longPromptFactor },
            longPromptFrom = null,
            longPromptFactor = 1.0,
        )
}

object Pricing {
    /** One of Anthropic's prices. Writing a token to the cache costs a quarter more than reading it as input. */
    private fun claude(input: Double, output: Double, cached: Double) = Price(input, output, cached, cacheWrite = input * 1.25)

    /**
     * Standard paid-tier prices (prompts ≤200k) from the Gemini API pricing page, read on 2026-11-20.
     * Gemini 4 models support only implicit caching. DeepSeek values are estimates; override them in Settings.
     */
    private val TABLE: Map<String, Price> = linkedMapOf(
        "gemini-decision-1" to Price(0.10, 0.0, 0.10),
        // OpenRouter decision models: input only (usage.cost is used when the API reports it).
        "typesafe/jev" to Price(0.042, 0.0, 0.042),
        "gemini-4-neon" to Price(3.00, 15.00, 0.15),
        "gemini-4-hydrogen" to Price(1.50, 7.50, 0.075),
        "gemini-4-carbon" to Price(2.00, 10.00, 0.10),
        "gemini-4-argon" to Price(2.00, 10.00, 0.10),
        "gemini-3.8-flash" to Price(0.75, 3.75, 0.075, 0.50),
        "gemini-3.6-flash" to Price(0.75, 3.75, 0.075, 0.50),
        "gemini-3.5-flash-lite" to Price(0.30, 2.50, 0.03, 1.00),
        "gemini-3.1-pro-preview" to Price(2.00, 12.00, 0.20, 4.50),
        "gemini-3.1-flash-lite" to Price(0.25, 1.50, 0.025, 1.00),
        "gemini-3-flash-preview" to Price(0.50, 3.00, 0.05, 1.00),
        "gemini-2.5-pro" to Price(1.25, 10.00, 0.125, 4.50),
        "gemini-2.5-flash-lite" to Price(0.10, 0.40, 0.01, 1.00),
        "gemini-2.5-flash" to Price(0.30, 2.50, 0.03, 1.00),
        // ---- DeepSeek & Multi-Family Fallbacks ----
        "deepseek-chat" to Price(0.14, 0.28, 0.014),
        "deepseek-reasoner" to Price(0.55, 2.19, 0.14),
        "deepseek/deepseek-v4-pro" to Price(0.60, 2.40, 0.14),
        // Azure AI Foundry Global Standard list price.
        "deepseek/deepseek-v4.1-flash" to Price(0.30, 1.20, 0.03),
        "deepseek-v4.1-flash-1017" to Price(0.30, 1.20, 0.03),
        // DeepSeek's own API, https://api-docs.deepseek.com/quick_start/pricing, read on 2026-12-22. The peak rate; other hours cost half.
        "deepseek-flash" to Price(0.30, 1.20, 0.006),
        // Anthropic, https://platform.claude.com/docs/en/about-claude/pricing, read on 2026-12-22.
        "claude-fable-5-2" to claude(8.00, 40.00, 0.20),
        "claude-fable-5-1" to claude(10.00, 50.00, 0.25),
        "claude-fable-5" to claude(10.00, 50.00, 1.00),
        "claude-opus-5-6" to claude(4.00, 20.00, 0.20),
        "claude-opus-5-5" to claude(4.00, 20.00, 0.20),
        "claude-opus-5" to claude(5.00, 25.00, 0.50),
        "claude-opus-4-8" to claude(5.00, 25.00, 0.50),
        "claude-opus-4-7" to claude(5.00, 25.00, 0.50),
        "claude-opus-4-6" to claude(5.00, 25.00, 0.50),
        "claude-opus-4-5" to claude(5.00, 25.00, 0.50),
        "claude-sonnet-5-6" to claude(2.00, 10.00, 0.10),
        "claude-sonnet-5-5" to claude(2.00, 10.00, 0.10),
        "claude-sonnet-5" to claude(2.00, 10.00, 0.20),
        "claude-sonnet-4-6" to claude(3.00, 15.00, 0.30),
        "claude-sonnet-4-5" to claude(3.00, 15.00, 0.30),
        "claude-haiku-5-5" to claude(0.10, 0.50, 0.01).copy(longPromptFrom = 100_000, longPromptFactor = 5.0),
        "claude-haiku-4-5" to claude(1.00, 5.00, 0.10),
        "openai/gpt-5.4-pro" to Price(15.00, 60.00, 3.75),
        "openai/gpt-5.4" to Price(2.50, 10.00, 0.625),
        "openai/gpt-5.3-codex" to Price(1.50, 6.00, 0.375),
        "openai/gpt-5-mini" to Price(0.25, 2.00, 0.06),
        "openai/o3" to Price(2.00, 8.00, 0.50),
        "openai/gpt-4.1" to Price(2.00, 8.00, 0.50),
        "qwen/qwen3.8-coder" to Price(0.30, 1.20, 0.06),
        "qwen/qwen3-coder" to Price(0.22, 0.95, 0.05),
        // Direct Qwen (Alibaba DashScope) model IDs
        "qwen3-coder-plus" to Price(1.00, 5.00, 0.20),
        "qwen3-coder-flash" to Price(0.30, 1.50, 0.06),
        "qwen3-coder" to Price(0.22, 0.95, 0.05),
        "qwen3-max" to Price(1.20, 6.00, 0.24),
        "qwen-plus" to Price(0.40, 1.20, 0.08),
        "qwen-turbo" to Price(0.05, 0.20, 0.01),
        "z-ai/glm-5" to Price(0.60, 2.20, 0.15),
        "z-ai/glm-4.7" to Price(0.45, 1.80, 0.11),
        "minimax/minimax-m2.5" to Price(0.30, 1.20, 0.03),
        "x-ai/grok-4" to Price(3.00, 15.00, 0.75),
        // Grok 4 Fast / 4.1 Fast (reasoning and non-reasoning), xAI and Azure Foundry list price.
        "x-ai/grok-4-1-fast-reasoning" to Price(0.20, 0.50, 0.05),
        "x-ai/grok-4-1-fast-non-reasoning" to Price(0.20, 0.50, 0.05),
        "x-ai/grok-4.1-fast" to Price(0.20, 0.50, 0.05),
        "x-ai/grok-4-fast-reasoning" to Price(0.20, 0.50, 0.05),
        "x-ai/grok-4-fast-non-reasoning" to Price(0.20, 0.50, 0.05),
        "x-ai/grok-code-fast-1" to Price(0.20, 1.50, 0.02),
        "moonshotai/kimi-k3.1-pro" to Price(2.00, 10.00, 0.20),
        "moonshotai/kimi-k2.5" to Price(0.60, 2.50, 0.15),
        "moonshotai/kimi-k2" to Price(0.50, 2.00, 0.15),
        "moonshotai/kimi-k2.7-code" to Price(0.95, 4.00, 0.19),
        "moonshotai/kimi-k3" to Price(3.00, 15.00, 0.30),
        "moonshotai/kimi-k3.1" to Price(2.00, 10.00, 0.20),
        "x-ai/grok-4.6" to Price(2.00, 6.00, 0.50),
        "mistralai/mistral-large-4" to Price(0.70, 2.10, 0.175),
        "mistral-large-4-latest" to Price(0.70, 2.10, 0.175),
        "microsoft/mai-thinking-1" to Price(2.00, 8.00, 0.20),
        "mistralai/devstral-medium" to Price(0.40, 2.00, 0.40),
        "nvidia/nemotron-3-ultra" to Price(0.60, 1.80, 0.60),
        "nvidia/nemotron-3-ultra-550b" to Price(0.0, 0.0, 0.0),
        "meta-llama/llama-4-maverick" to Price(0.20, 0.60, 0.20),
        // ---- AWS Bedrock & Flagship Offline Fallbacks ----
        // https://docs.aws.amazon.com/bedrock/latest/userguide/model-card-amazon-ergo-1-0.html, read on 2026-12-22.
        // The US inference profile costs a tenth more than the global one.
        "amazon.ergo-1.0" to Price(1.00, 3.00, 0.03, cacheWrite = 1.25),
        "us.amazon.ergo-1.0" to Price(1.10, 3.30, 0.033, cacheWrite = 1.375),
        "amazon.nova-pro" to Price(0.80, 3.20, 0.20),
        "amazon.nova-2-lite" to Price(0.30, 2.50, 0.075),
        "amazon.nova-lite" to Price(0.06, 0.24, 0.015),
        "amazon.nova-micro" to Price(0.035, 0.14, 0.00875),
        // Open-weight models live-verified on Bedrock us-east-1.
        "openai/gpt-oss-120b" to Price(0.15, 0.60, 0.075),
        "openai/gpt-oss-20b" to Price(0.07, 0.30, 0.035),
        "deepseek/v3.2" to Price(0.62, 1.85, 0.31),
        // P32a: exact prices for the Bedrock overflow allowlist (no heuristic fallback).
        "qwen.qwen3-coder-next" to Price(0.20, 1.00, 0.05),
        "deepseek.v3.2" to Price(0.62, 1.85, 0.31),
        "openai.gpt-oss-120b-1:0" to Price(0.15, 0.60, 0.075),
        "mistralai/devstral-2-123b" to Price(0.40, 2.00, 0.20),
        "mistralai/mistral-large-3-675b-instruct" to Price(0.50, 1.50, 0.25),
        "mistralai/magistral-small-2509" to Price(0.50, 1.50, 0.25),
        "mistralai/ministral-3-14b-instruct" to Price(0.20, 0.20, 0.10),
        "mistralai/ministral-3-8b-instruct" to Price(0.15, 0.15, 0.075),
        "mistralai/pixtral-large-2502" to Price(2.00, 6.00, 1.00),
        "nvidia/nemotron-nano-3-30b" to Price(0.06, 0.24, 0.03),
        "google/gemma-4-31b-it" to Price(0.14, 0.40, 0.07),
        // B16: hand-entered rows must trace to an official price page (checked 2026-12-20).
        // o4-mini: https://developers.openai.com/api/docs/models/o4-mini ($1.10 in, $0.275 cached, $4.40 out per 1M).
        // Not listed on an official page that day, so no row (they fall back to the generic rate, and to the chain's
        // highest tier for capped jobs, which errs high): Azure DeepSeek-R1 and DeepSeek-V3-0324, Llama-3.3-70B-Instruct
        // (Azure page shows no figure), grok-3 and grok-3-mini (not in xAI's price table), Mistral Large 2411/2407
        // (not in Mistral's price table).
        "openai/o4-mini" to Price(1.10, 4.40, 0.275),
    )

    private val REGIONAL_PREFIX_REGEX = Regex("^(?:global|us|eu|apac|ap)\\.")
    private val VERSION_COLON_SUFFIX_REGEX = Regex(":\\d+$")
    private val VERSION_TAG_SUFFIX_REGEX = Regex("-v\\d+(?:\\.\\d+)?$")
    private val DATE_COMPACT_SUFFIX_REGEX = Regex("-\\d{8}$")
    private val DATE_ISO_SUFFIX_REGEX = Regex("-\\d{4}-\\d{2}-\\d{2}$")
    private val HYPHEN_MINOR_VERSION_REGEX = Regex("(?<=-\\d|[a-z]\\d)-(?=\\d(?:$|[-:]))")
    private val DOT_MINOR_VERSION_REGEX = Regex("(?<=-\\d|[a-z]\\d)\\.(?=\\d(?:$|[-:]))")

    private val CLOUD_PROVIDER_PREFIXES = listOf(
        "openrouter/",
        "azure_ai/",
        "azure-ai/",
        "azure_foundry/",
        "azure-foundry/",
        "foundry/",
        "azure/",
        "aws_bedrock/",
        "aws-bedrock/",
        "bedrock/",
        "nvidia_nim/",
        "nvidia-nim/",
        "nim/",
        "amd_tokenlab/",
        "amd-tokenlab/",
        "tokenlab/",
    )

    private val DOT_PROVIDER_SLASH_MAP: Map<String, String> = mapOf(
        "anthropic." to "anthropic/",
        "openai." to "openai/",
        "amazon." to "amazon/",
        "deepseek." to "deepseek/",
        "google." to "google/",
        "qwen." to "qwen/",
        "nvidia." to "nvidia/",
        "meta." to "meta-llama/",
        "mistral." to "mistralai/",
        "cohere." to "cohere/",
        "xai." to "x-ai/",
        "moonshotai." to "moonshotai/",
        "moonshot." to "moonshotai/",
        "microsoft." to "microsoft/",
        "zai." to "z-ai/",
        "minimax." to "minimax/",
        "azure." to "",
    )

    private val TABLE_BARE: Map<String, Price> = LinkedHashMap<String, Price>().apply {
        for ((k, v) in TABLE) {
            if (k.endsWith(":free")) continue
            val bare = when {
                k.contains('/') -> k.substringAfter('/')
                DOT_PROVIDER_SLASH_MAP.keys.any { k.startsWith(it) } -> k.substringAfter('.')
                else -> continue
            }
            if (bare.isNotBlank() && bare !in TABLE) putIfAbsent(bare, v)
        }
    }

    /** Thread-safe live catalog pricing layer (Settings overrides > Dynamic > Built-in). */
    /**
     * The OpenRouter catalog, keyed by OpenRouter `vendor/model` ids. It is consulted only for OpenRouter-style ids
     * (see [usesDynamicCatalog]). Its vendor slugs never apply to Azure, Bedrock or NIM ids (B15).
     */
    private val DYNAMIC_TABLE = ConcurrentHashMap<String, Price>()

    fun registerDynamicPrices(prices: Map<String, Price>) {
        for ((rawKey, price) in prices) {
            val key = rawKey.trim().lowercase()
            if (key.isBlank()) continue
            if (!isValidPrice(price)) continue
            DYNAMIC_TABLE[key] = price
        }
    }

    fun clearDynamicPrices() {
        DYNAMIC_TABLE.clear()
    }

    fun dynamicPriceCount(): Int = DYNAMIC_TABLE.size

    private fun isValidPrice(p: Price): Boolean =
        p.input.isFinite() && p.output.isFinite() && p.cachedInput.isFinite() && p.storagePerHour.isFinite() &&
            p.input >= 0.0 && p.output >= 0.0 && p.cachedInput >= 0.0 && p.storagePerHour >= 0.0 &&
            (p.cacheWrite == null || (p.cacheWrite.isFinite() && p.cacheWrite >= 0.0))

    /** A published future price (from the provider's announcement), applied from [effectiveMs]. */
    data class ScheduledPrice(val model: String, val effectiveMs: Long, val price: Price, val source: String)

    private fun utc(y: Int, m: Int, d: Int) = java.time.LocalDate.of(y, m, d).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()

    /** Gemini 3.8 Flash's introductory price ends on 2027-01-01 (reported by several pricing trackers in November 2026). */
    val SCHEDULED: List<ScheduledPrice> = listOf(
        ScheduledPrice("gemini-3.8-flash", utc(2027, 1, 1), Price(1.50, 7.50, 0.15, 0.50), "fiyat takip siteleri, Kasım 2026"),
    )

    /** The next scheduled change for a model that has not taken effect yet. */
    fun upcoming(model: String, now: Long = System.currentTimeMillis()): ScheduledPrice? {
        val m = model.lowercase().substringAfterLast('/')
        return SCHEDULED.filter { m.startsWith(it.model) && it.effectiveMs > now }.minByOrNull { it.effectiveMs }
    }

    /** Models where only implicit caching exists (explicit cachedContents is rejected). */
    fun supportsExplicitCache(model: String): Boolean {
        val m = model.lowercase()
        return !(m.startsWith("gemini-4-") || m.contains("decision") || !m.startsWith("gemini"))
    }

    /** Models whose thinking can be switched (nearly) off, so a 10-token answer is not eaten by thinking. */
    fun canNearlyDisableThinking(model: String): Boolean {
        val m = model.lowercase()
        if (m.startsWith("deepseek")) return !m.contains("reason") && !m.contains("think")
        return m.startsWith("gemini-2.5-flash") || m.startsWith("gemini-3.6-flash") ||
            m.startsWith("gemini-3.5-flash-lite") || m.startsWith("gemini-3.1-flash-lite") || m.startsWith("gemini-3-flash")
    }

    /** True when the price comes from the published table (not a guess). */
    fun isKnown(model: String) = lookupTable(model) != null

    /**
     * True for ids routed through a cloud or regional provider: Azure, Bedrock, NIM, AMD Token Lab, or a
     * `region.` / `vendor.` dot prefix. Their prices come from the hand-entered [TABLE] only (B15).
     */
    internal fun isCloudRouted(model: String): Boolean {
        val m = model.trim().lowercase().removePrefix("models/").removePrefix("~")
        if (m.startsWith("openrouter/")) return false
        return CLOUD_PROVIDER_PREFIXES.any { m.startsWith(it) } ||
            REGIONAL_PREFIX_REGEX.containsMatchIn(m) ||
            DOT_PROVIDER_SLASH_MAP.keys.any { m.startsWith(it) }
    }

    /** The dynamic OpenRouter catalog applies only to OpenRouter-style `vendor/model` ids that are not cloud-routed. */
    private fun usesDynamicCatalog(model: String): Boolean = model.contains('/') && !isCloudRouted(model)

    /**
     * Effective input price per 1M tokens when [cacheHitRatio] of the input is served from the prompt cache.
     * A non-finite ratio counts as 0 (no discount). The ratio is clamped to 0..1.
     */
    fun effectiveInputPrice(p: Price, cacheHitRatio: Double): Double {
        val h = if (cacheHitRatio.isFinite()) cacheHitRatio.coerceIn(0.0, 1.0) else 0.0
        return p.input * (1.0 - h) + p.cachedInput * h
    }

    /**
     * The most expensive price across [models], component by component. Used to price a capped job's call when the
     * model it will run is unpriced (B16). An empty list gives the generic fallback.
     */
    fun highestTier(models: List<String>): Price {
        if (models.isEmpty()) return defaultFor("")
        val prices = models.map { defaultFor(it).forLongPrompts() }
        return Price(
            input = prices.maxOf { it.input },
            output = prices.maxOf { it.output },
            cachedInput = prices.maxOf { it.cachedInput },
            storagePerHour = prices.maxOf { it.storagePerHour },
            cacheWrite = prices.maxOf { it.cacheWrite ?: it.input },
        )
    }

    private fun startsWithAtBoundary(candidate: String, prefix: String): Boolean {
        if (!candidate.startsWith(prefix)) return false
        if (candidate.length == prefix.length) return true
        val next = candidate[prefix.length]
        return next == '-' || next == '.' || next == ':' || next == '/' || next == '_'
    }

    /**
     * Generates normalized lookup keys from most specific to least specific, stripping
     * `models/`, regional prefixes (`global.`, `us.`, `eu.`, `apac.`), provider prefixes
     * (`anthropic.`, `openai.`, `amazon.`, `deepseek.`), version/date suffixes (`-v1:0`, `-20251101`),
     * and minor-version separator differences (`4-6` ↔ `4.6`).
     */
    internal fun normalizeModelCandidates(model: String): List<String> {
        val raw = model.trim().lowercase().removePrefix("models/").removePrefix("~")
        if (raw.isBlank()) return emptyList()

        val seeds = LinkedHashSet<String>()
        fun addSeed(s: String) {
            val clean = s.trim().removePrefix("models/").removePrefix("~")
            if (clean.isNotBlank()) seeds += clean
        }

        addSeed(raw)
        for (prefix in CLOUD_PROVIDER_PREFIXES) {
            if (raw.startsWith(prefix)) {
                val stripped = raw.removePrefix(prefix)
                if (prefix != "openrouter/" || stripped.contains('/')) {
                    addSeed(stripped)
                }
            }
        }
        val currentSeeds = seeds.toList()
        for (s in currentSeeds) {
            val noRegion = s.replace(REGIONAL_PREFIX_REGEX, "")
            if (noRegion != s) addSeed(noRegion)
        }

        // Iteratively strip trailing version/date suffixes, preserving intermediate forms (e.g. -v1).
        val baseForms = seeds.toList()
        for (base in baseForms) {
            var cur = base
            repeat(4) {
                val stripped = cur
                    .replace(VERSION_COLON_SUFFIX_REGEX, "")
                    .let { if (it == cur) cur.replace(VERSION_TAG_SUFFIX_REGEX, "") else it }
                    .let { if (it == cur) cur.replace(DATE_COMPACT_SUFFIX_REGEX, "") else it }
                    .let { if (it == cur) cur.replace(DATE_ISO_SUFFIX_REGEX, "") else it }
                if (stripped == cur || stripped.isBlank()) return@repeat
                addSeed(stripped)
                cur = stripped
            }
        }

        val expanded = LinkedHashSet<String>()
        fun addWithVersionVariants(s: String) {
            if (s.isBlank()) return
            expanded += s
            val dotted = s.replace(HYPHEN_MINOR_VERSION_REGEX, ".")
            if (dotted != s) expanded += dotted
            val hyphened = s.replace(DOT_MINOR_VERSION_REGEX, "-")
            if (hyphened != s) expanded += hyphened
        }

        fun addVendorAndAliasVariants(slug: String) {
            addWithVersionVariants(slug)
            if (slug.startsWith("kimi-")) {
                addWithVersionVariants("moonshotai/$slug")
            } else if (slug.startsWith("deepseek-")) {
                addWithVersionVariants("deepseek/$slug")
            } else if (slug.startsWith("ergo-") || slug.startsWith("nova-")) {
                addWithVersionVariants("amazon.$slug")
                addWithVersionVariants("amazon/$slug")
            } else if (slug.startsWith("mai-")) {
                addWithVersionVariants("microsoft/$slug")
                if (slug == "mai-thinking-1") {
                    addWithVersionVariants("mai-1-thinking")
                    addWithVersionVariants("microsoft/mai-1-thinking")
                } else if (slug == "mai-1-thinking") {
                    addWithVersionVariants("mai-thinking-1")
                    addWithVersionVariants("microsoft/mai-thinking-1")
                }
            }
        }

        for (form in seeds) {
            addVendorAndAliasVariants(form)
            val withoutRegion = form.replace(REGIONAL_PREFIX_REGEX, "")
            if (withoutRegion != form) addVendorAndAliasVariants(withoutRegion)

            for ((dotPrefix, slashPrefix) in DOT_PROVIDER_SLASH_MAP) {
                if (withoutRegion.startsWith(dotPrefix)) {
                    val tail = withoutRegion.removePrefix(dotPrefix)
                    addVendorAndAliasVariants("$slashPrefix$tail")
                    if (!tail.endsWith(":free")) addVendorAndAliasVariants(tail)
                }
            }
            if (withoutRegion.contains('/')) {
                val bare = withoutRegion.substringAfter('/')
                if (bare.isNotBlank() && !withoutRegion.endsWith(":free")) {
                    addVendorAndAliasVariants(bare)
                }
            }
        }
        return expanded.toList()
    }

    private fun lookupTable(model: String, now: Long = System.currentTimeMillis()): Price? {
        val candidates = normalizeModelCandidates(model)
        if (candidates.isEmpty()) return null
        SCHEDULED.filter { sched ->
            sched.effectiveMs <= now && candidates.any { startsWithAtBoundary(it, sched.model) }
        }.maxByOrNull { it.effectiveMs }?.let { return it.price }

        // B15: the hand-entered table is checked first for cloud-routed ids. The OpenRouter catalog only ever
        // prices OpenRouter-style ids, so its vendor slugs cannot override an Azure or Bedrock rate.
        val dynamic = usesDynamicCatalog(model)
        if (dynamic) for (c in candidates) DYNAMIC_TABLE[c]?.let { return it }
        for (c in candidates) TABLE[c]?.let { return it }
        for (c in candidates) TABLE_BARE[c]?.let { return it }

        if (dynamic) {
            var bestDynamicKeyLen = -1
            var bestDynamicPrice: Price? = null
            for ((k, v) in DYNAMIC_TABLE) {
                if (k.length > bestDynamicKeyLen && candidates.any { startsWithAtBoundary(it, k) }) {
                    bestDynamicKeyLen = k.length
                    bestDynamicPrice = v
                }
            }
            if (bestDynamicPrice != null) return bestDynamicPrice
        }

        var bestTableKeyLen = -1
        var bestTablePrice: Price? = null
        for ((k, v) in TABLE) {
            if (k.length > bestTableKeyLen && candidates.any { startsWithAtBoundary(it, k) }) {
                bestTableKeyLen = k.length
                bestTablePrice = v
            }
        }
        return bestTablePrice
    }

    /** True when the model is tagged `:free` (OpenRouter), served by AMD Token Lab (`$0` points tier), or has $0 input and output price. */
    fun isFreeModel(model: String, price: Price): Boolean {
        val m = model.trim().lowercase()
        return m.endsWith(":free") ||
            m.startsWith("amd_tokenlab/") ||
            m.startsWith("amd-tokenlab/") ||
            m.startsWith("tokenlab/") ||
            (price.input <= 0.0 && price.output <= 0.0)
    }

    fun defaultFor(model: String): Price {
        val m = model.lowercase().trim()
        if (m.endsWith(":free") ||
            m.startsWith("amd_tokenlab/") ||
            m.startsWith("amd-tokenlab/") ||
            m.startsWith("tokenlab/")
        ) return Price(0.0, 0.0, 0.0)
        lookupTable(model)?.let { return it }
        return when {
            m.contains("decision") -> Price(0.10, 0.0, 0.10)
            m.contains("deepseek") && (m.contains("v4.1") || m.contains("v4-1") || m.contains("flash")) -> Price(0.20, 0.60, 0.02)
            m.contains("deepseek") && (m.contains("reason") || m.contains("pro") || m.contains("v4")) -> Price(0.60, 2.40, 0.14)
            m.contains("deepseek") -> Price(0.14, 0.28, 0.014)
            m.contains("grok") && m.contains("fast") && !m.contains("code") -> Price(0.20, 0.50, 0.05)
            m.contains("grok-4") -> Price(3.00, 15.00, 0.75)
            m.contains("ergo") -> Price(1.00, 3.00, 0.03, cacheWrite = 1.25)
            m.contains("nova") && m.contains("lite") -> Price(0.06, 0.24, 0.015)
            m.contains("nova") -> Price(0.80, 3.20, 0.20)
            m.contains("claude") && m.contains("opus") -> claude(5.00, 25.00, 0.50)
            m.contains("claude") && m.contains("haiku") -> claude(1.00, 5.00, 0.10)
            m.contains("claude") -> claude(3.00, 15.00, 0.30)
            m.contains("qwen") && m.contains("coder") -> Price(0.30, 1.50, 0.06)
            m.contains("qwen") -> Price(0.40, 1.20, 0.08)
            m.contains("kimi") && (m.contains("k3") || m.contains("pro")) -> Price(2.00, 10.00, 0.20)
            m.contains("kimi") -> Price(0.60, 2.50, 0.15)
            m.contains("mai-thinking") || m.contains("mai-1") -> Price(2.00, 8.00, 0.20)
            m.contains("flash-lite") -> Price(0.30, 2.50, 0.03, 1.0)
            m.contains("flash") -> Price(0.75, 3.75, 0.075, 0.50)
            m.contains("pro") -> Price(2.00, 12.00, 0.20, 4.50)
            else -> Price(2.00, 10.00, 0.10)
        }
    }

    /** Lines like `gemini-2.5-pro = 1.25, 10, 0.125, 4.5` (input, output, cached input, storage/hour). */
    fun parseOverrides(text: String): Map<String, Price> {
        val out = LinkedHashMap<String, Price>()
        for (line in text.lines()) {
            val t = line.substringBefore('#').trim()
            if (!t.contains('=')) continue
            val key = t.substringBefore('=').trim().lowercase()
            val nums = t.substringAfter('=').split(',').mapNotNull { it.trim().replace(',', '.').toDoubleOrNull() }
            if (key.isEmpty() || nums.size < 2) continue
            out[key] = Price(nums[0], nums[1], nums.getOrElse(2) { nums[0] / 4 }, nums.getOrElse(3) { 0.0 })
        }
        return out
    }

    fun priceFor(model: String, overrides: Map<String, Price>): Price {
        val m = model.lowercase()
        overrides[m]?.let { return it }
        overrides.entries.filter { m.contains(it.key) }.maxByOrNull { it.key.length }?.let { return it.value }
        return defaultFor(model)
    }

    /** Price of a typical tiny call, used to pick the cheapest router model. */
    fun blended(p: Price) = p.input * 0.9 + p.output * 0.1

    fun cost(u: Usage, price: Price): Double {
        u.actualUsd?.takeIf { it.isFinite() && it > 0.0 }?.let { return it }
        val p = if (price.longPromptFrom != null && u.input > price.longPromptFrom) price.forLongPrompts() else price
        val fresh = (u.input - u.cached).coerceAtLeast(0)
        val written = u.cacheWrite.coerceIn(0, fresh)
        val inputUsd = (fresh - written) * p.input + written * (p.cacheWrite ?: p.input) + u.cached * p.cachedInput
        return ((inputUsd + (u.output + u.thoughts) * p.output) / 1_000_000.0)
            .coerceAtLeast(0.0)
    }

    fun inputCost(tokens: Long, p: Price) = tokens * p.input / 1_000_000.0

    fun storageCost(tokens: Long, minutes: Double, p: Price) = tokens * p.storagePerHour / 1_000_000.0 * (minutes / 60.0)

    fun formatUsd(v: Double): String = when {
        v == 0.0 -> "$0"
        v < 0.01 -> String.format(Locale.US, "$%.5f", v)
        // "$4.932" reads as almost five thousand where the dot groups thousands.
        v >= 1.0 -> String.format(Locale.US, "$%.2f", v)
        else -> String.format(Locale.US, "$%.3f", v)
    }

    fun formatTry(v: Double): String = String.format(Locale.US, "₺%.2f", v)

    data class StreamCut(
        val model: String,
        val outputTokens: Long,
        val savedOutputTokens: Long,
        val usd: Double,
        val savedUsd: Double,
        val at: Long,
    )

    private val streamCuts = ArrayList<StreamCut>()

    /** Tokens already generated when a stream is cut, plus the output the cut avoided. */
    @Synchronized
    fun recordStreamCut(model: String, outputTokens: Long, savedOutputTokens: Long, price: Price, at: Long = System.currentTimeMillis()): StreamCut {
        val usd = outputTokens.coerceAtLeast(0) * price.output / 1_000_000.0
        val savedUsd = savedOutputTokens.coerceAtLeast(0) * price.output / 1_000_000.0
        val row = StreamCut(model, outputTokens.coerceAtLeast(0), savedOutputTokens.coerceAtLeast(0), usd, savedUsd, at)
        streamCuts += row
        return row
    }

    @Synchronized fun streamCuts(): List<StreamCut> = streamCuts.toList()

    @Synchronized fun clearStreamCuts() { streamCuts.clear() }

    /** Output still inside the cap after a cut. A loop would have spent it. */
    fun savedOutputTokens(consumed: Long, maxOut: Int?): Long {
        val cap = (maxOut ?: 8_192).toLong()
        return (cap - consumed.coerceAtLeast(0)).coerceAtLeast(256)
    }

    fun formatTokens(n: Long): String = when {
        n >= 1_000_000 -> String.format(Locale.US, "%.2fM", n / 1e6)
        n >= 1_000 -> String.format(Locale.US, "%.1fk", n / 1e3)
        else -> n.toString()
    }
}
