package com.suarez.coder.vps.routing

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** P2-2: a routed provider switch waits while the cache is warm, unless the current provider is failing. */
class ProviderSwitchPolicyTest {
    @Test
    fun warm_cache_keeps_the_current_provider() {
        assertTrue(ProviderSwitchPolicy.keepWarmProvider("azure", "nvidia", cacheWarm = true, lastTurnFailedOver = false))
    }

    @Test
    fun cold_cache_allows_the_switch() {
        assertFalse(ProviderSwitchPolicy.keepWarmProvider("azure", "nvidia", cacheWarm = false, lastTurnFailedOver = false))
    }

    @Test
    fun a_failing_current_provider_allows_the_switch_even_when_warm() {
        assertFalse(ProviderSwitchPolicy.keepWarmProvider("azure", "nvidia", cacheWarm = true, lastTurnFailedOver = true))
    }

    @Test
    fun the_same_provider_is_never_a_switch() {
        assertFalse(ProviderSwitchPolicy.keepWarmProvider("NVIDIA", "nvidia", cacheWarm = true, lastTurnFailedOver = false))
    }

    @Test
    fun no_previous_provider_means_nothing_to_keep() {
        assertFalse(ProviderSwitchPolicy.keepWarmProvider("azure", null, cacheWarm = true, lastTurnFailedOver = false))
    }
}
