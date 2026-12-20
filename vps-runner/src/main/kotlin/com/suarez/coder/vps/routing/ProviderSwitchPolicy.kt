package com.suarez.coder.vps.routing

/**
 * P2-2: decides whether a complexity-routed turn may switch to another provider in the middle of a job.
 *
 * A switch is expensive. The new provider has a cold KV-cache, and the provider-specific reasoning keys in old messages
 * are rewritten (`stripProviderSpecificMessageKeys`), so the cached prefix is lost on both sides. So while the sticky
 * cache is warm, the job stays on its current provider. The one exception is when the current provider is failing,
 * which the failover path already reports. A failover is treated as the failing signal.
 */
object ProviderSwitchPolicy {
    /**
     * True when a routed turn should stay on [lastProvider] instead of switching to [routedProvider].
     *
     * @param cacheWarm the sticky-cache tracker reports a warm cache for this job's prefix.
     * @param lastTurnFailedOver the previous turn was served by a failover target, so the current provider is failing.
     */
    fun keepWarmProvider(
        routedProvider: String,
        lastProvider: String?,
        cacheWarm: Boolean,
        lastTurnFailedOver: Boolean,
    ): Boolean {
        if (lastProvider.isNullOrBlank()) return false
        if (routedProvider.equals(lastProvider, ignoreCase = true)) return false
        return cacheWarm && !lastTurnFailedOver
    }
}
