package com.suarez.coder.prompt

/**
 * Magpie-style Sticky KV-Cache Affinity Tracker:
 * pins consecutive session turns to their warm KV-cache route so cache prefixes stay hot.
 *
 * Implements exact affinity parameters and "written counts as read" warm accounting:
 *  - [CACHE_WORTH_TOKENS] = 1024 minimum cached/written tokens before pinning
 *  - [CACHE_COLD_MS] = 5 minutes default warm window
 *  - [DEEPSEEK_COLD_MS] = 1 hour for DeepSeek models/providers
 *  - [CHATGPT_COLD_MS] = 1 hour for ChatGPT / OpenAI GPT / o-series models
 *  - [STICK_KEEP_MS] = 30 days stick metadata retention
 *  - [STICKS_KEPT] = 4096 LRU capacity
 */
class StickyCacheAffinityTracker(
    private val sticksKept: Int = STICKS_KEPT,
    private val cacheWorth: Long = CACHE_WORTH_TOKENS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    data class StickRecord(
        val sessionKey: String,
        val routeKey: String,
        val model: String,
        val provider: String,
        val lastWarmMs: Long,
        val lastSeenMs: Long,
        val coldWindowMs: Long,
        val lastWarmTokens: Long,
        val warmHits: Int = 0,
    )

    data class AffinityDecision(
        val stickyRouteKey: String?,
        val isWarm: Boolean,
        val withinStickKeep: Boolean,
        val ageMs: Long = 0L,
        val coldWindowMs: Long = CACHE_COLD_MS,
        val warmTokens: Long = 0L,
    )

    data class TrackerStats(
        val activeSticks: Int,
        val warmHits: Long,
        val coldMisses: Long,
    )

    private val lock = Any()
    private val lru =
        object : LinkedHashMap<String, StickRecord>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StickRecord>?): Boolean =
                size > sticksKept.coerceAtLeast(1)
        }
    private var warmHitsTotal: Long = 0L
    private var coldMissesTotal: Long = 0L

    /**
     * Records a completed LLM turn using "written counts as read" accounting.
     * Turns whose effective warm tokens reach [cacheWorth] (1024) establish or refresh the sticky route.
     */
    fun recordTurn(
        sessionKey: String,
        routeKey: String,
        model: String,
        provider: String = "",
        inputTokens: Long = 0L,
        cachedReadTokens: Long = 0L,
        cacheWrittenTokens: Long = 0L,
        implicitWrite: Boolean = true,
        nowMs: Long = clock(),
    ): StickRecord? {
        val cleanSession = sessionKey.trim()
        val cleanRoute = routeKey.trim()
        if (cleanSession.isBlank() || cleanRoute.isBlank()) return null

        val explicitWarm = cachedReadTokens.coerceAtLeast(0L) + cacheWrittenTokens.coerceAtLeast(0L)
        // Written counts as read: first-pass prompt tokens implicitly populate provider prefix cache when >= cacheWorth.
        val effectiveWarmTokens =
            when {
                explicitWarm > 0L -> explicitWarm
                implicitWrite -> inputTokens.coerceAtLeast(0L)
                else -> 0L
            }

        synchronized(lock) {
            evictExpiredLocked(nowMs)
            val prev = lru[cleanSession]
            if (effectiveWarmTokens < cacheWorth) {
                return prev
            }
            val coldMs = coldWindowMs(model, provider)
            val isSameRoute = prev != null && prev.routeKey == cleanRoute
            val hits = if (isSameRoute && (nowMs - prev!!.lastWarmMs) < coldMs) prev.warmHits + 1 else 0
            val updated =
                StickRecord(
                    sessionKey = cleanSession,
                    routeKey = cleanRoute,
                    model = model,
                    provider = provider,
                    lastWarmMs = nowMs,
                    lastSeenMs = nowMs,
                    coldWindowMs = coldMs,
                    lastWarmTokens = effectiveWarmTokens,
                    warmHits = hits,
                )
            lru[cleanSession] = updated
            return updated
        }
    }

    /** Returns sticky route affinity for [sessionKey], constrained to [candidateRoutes] when non-empty. */
    fun resolve(
        sessionKey: String,
        candidateRoutes: List<String> = emptyList(),
        nowMs: Long = clock(),
    ): AffinityDecision {
        val cleanSession = sessionKey.trim()
        if (cleanSession.isBlank()) {
            synchronized(lock) { coldMissesTotal++ }
            return AffinityDecision(stickyRouteKey = null, isWarm = false, withinStickKeep = false)
        }
        synchronized(lock) {
            evictExpiredLocked(nowMs)
            val record = lru[cleanSession]
            if (record == null) {
                coldMissesTotal++
                return AffinityDecision(stickyRouteKey = null, isWarm = false, withinStickKeep = false)
            }
            if (candidateRoutes.isNotEmpty() && record.routeKey !in candidateRoutes) {
                coldMissesTotal++
                return AffinityDecision(
                    stickyRouteKey = null,
                    isWarm = false,
                    withinStickKeep = true,
                    ageMs = (nowMs - record.lastWarmMs).coerceAtLeast(0L),
                    coldWindowMs = record.coldWindowMs,
                    warmTokens = record.lastWarmTokens,
                )
            }
            val ageMs = (nowMs - record.lastWarmMs).coerceAtLeast(0L)
            val isWarm = ageMs < record.coldWindowMs && record.lastWarmTokens >= cacheWorth
            if (isWarm) warmHitsTotal++ else coldMissesTotal++
            lru[cleanSession] = record.copy(lastSeenMs = nowMs)
            return AffinityDecision(
                stickyRouteKey = record.routeKey,
                isWarm = isWarm,
                withinStickKeep = true,
                ageMs = ageMs,
                coldWindowMs = record.coldWindowMs,
                warmTokens = record.lastWarmTokens,
            )
        }
    }

    fun size(): Int = synchronized(lock) { lru.size }

    fun evictExpired(nowMs: Long = clock()): Int = synchronized(lock) { evictExpiredLocked(nowMs) }

    fun snapshotStats(): TrackerStats =
        synchronized(lock) {
            TrackerStats(
                activeSticks = lru.size,
                warmHits = warmHitsTotal,
                coldMisses = coldMissesTotal,
            )
        }

    private fun evictExpiredLocked(nowMs: Long): Int {
        var removed = 0
        val iter = lru.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next().value
            if (nowMs - entry.lastSeenMs > STICK_KEEP_MS) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    companion object {
        const val CACHE_WORTH_TOKENS = 1024L
        const val CACHE_COLD_MS = 5L * 60_000L
        const val DEEPSEEK_COLD_MS = 60L * 60_000L
        const val CHATGPT_COLD_MS = 60L * 60_000L
        const val STICK_KEEP_MS = 30L * 24L * 60L * 60_000L
        const val STICKS_KEPT = 4096

        private val OPENAI_O_SERIES_REGEX = Regex("""(?:^|/)o[134](?:[-.]|$)""")

        fun coldWindowMs(
            model: String,
            provider: String = "",
        ): Long {
            val m = model.trim().lowercase()
            val p = provider.trim().lowercase()
            if (m.contains("deepseek") || p.contains("deepseek")) {
                return DEEPSEEK_COLD_MS
            }
            if (
                m.contains("gpt") ||
                m.contains("chatgpt") ||
                m.contains("codex") ||
                OPENAI_O_SERIES_REGEX.containsMatchIn(m) ||
                p.contains("openai") ||
                p.contains("chatgpt")
            ) {
                return CHATGPT_COLD_MS
            }
            return CACHE_COLD_MS
        }
    }
}
