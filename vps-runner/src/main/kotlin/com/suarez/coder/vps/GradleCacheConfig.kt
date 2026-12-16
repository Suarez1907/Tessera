package com.suarez.coder.vps

import java.util.Locale

/**
 * Testable helper for building Gradle CLI flags related to caching and parallelism.
 * - Enables `--build-cache` and `--parallel` by default.
 * - Opt-in `--configuration-cache` via environment variable or explicit flag.
 */
object GradleCacheConfig {
    private const val ENV_CONFIG_CACHE = "GRADLE_CONFIGURATION_CACHE"
    private const val ENV_BUILD_CACHE = "GRADLE_BUILD_CACHE"
    private const val ENV_PARALLEL = "GRADLE_PARALLEL"

    /**
     * Build Gradle CLI arguments based on defaults and environment overrides.
     *
     * @param enableConfigurationCache If true, forces `--configuration-cache`. If false, forces no flag.
     *   If null, uses environment variable [ENV_CONFIG_CACHE] ("true"/"1"/"yes") to opt-in.
     * @param enableBuildCache If null, uses env [ENV_BUILD_CACHE] or defaults to true.
     * @param enableParallel If null, uses env [ENV_PARALLEL] or defaults to true.
     */
    fun buildArgs(
        enableConfigurationCache: Boolean? = null,
        enableBuildCache: Boolean? = null,
        enableParallel: Boolean? = null,
    ): List<String> {
        val args = mutableListOf<String>()

        val buildCache = enableBuildCache ?: envBool(ENV_BUILD_CACHE, default = true)
        if (buildCache) {
            args.add("--build-cache")
        }

        val parallel = enableParallel ?: envBool(ENV_PARALLEL, default = true)
        if (parallel) {
            args.add("--parallel")
        }

        val configCache = enableConfigurationCache ?: envBool(ENV_CONFIG_CACHE, default = false)
        if (configCache) {
            args.add("--configuration-cache")
        }

        return args
    }

    private fun envBool(
        name: String,
        default: Boolean,
    ): Boolean {
        val value = System.getenv(name) ?: return default
        return when (value.lowercase(Locale.ROOT).trim()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }
    }
}
