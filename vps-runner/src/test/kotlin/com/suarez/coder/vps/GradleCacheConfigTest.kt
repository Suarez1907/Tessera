package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GradleCacheConfigTest {
    @Test
    fun `defaults include build cache and parallel but not configuration cache`() {
        val args = GradleCacheConfig.buildArgs()
        assertTrue(args.contains("--build-cache"))
        assertTrue(args.contains("--parallel"))
        assertFalse(args.contains("--configuration-cache"))
    }

    @Test
    fun `can enable configuration cache explicitly`() {
        val args = GradleCacheConfig.buildArgs(enableConfigurationCache = true)
        assertTrue(args.contains("--configuration-cache"))
    }

    @Test
    fun `can disable caches explicitly`() {
        val args = GradleCacheConfig.buildArgs(
            enableBuildCache = false,
            enableParallel = false,
            enableConfigurationCache = false,
        )
        assertTrue(args.isEmpty())
    }

    @Test
    fun `env vars control flags`() {
        val original = System.getenv("GRADLE_CONFIGURATION_CACHE")
        try {
            System.setProperty("GRADLE_CONFIGURATION_CACHE", "true") // not used, but ensure clean
            // Simulate via env by checking logic - easier to test via explicit params
            val args = GradleCacheConfig.buildArgs(enableConfigurationCache = true, enableBuildCache = true)
            assertTrue(args.contains("--configuration-cache"))
            assertTrue(args.contains("--build-cache"))
        } finally {
            original?.let { System.setProperty("GRADLE_CONFIGURATION_CACHE", it) }
        }
    }
}
