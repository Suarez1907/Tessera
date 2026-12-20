package com.suarez.coder.vps.harness

import org.json.JSONObject

/**
 * P25b: Per-job harness flag overrides.
 *
 * Immutable resolver that lets a single job flip harness flags (A/B benchmarking) without restarting the runner.
 * Resolution order: per-job override map first (exact, then case-insensitive trimmed key), then the environment
 * variable named [flagName], then [defaultValue]. Fail-open everywhere: malformed input never throws.
 */
class HarnessFlagOverrides(
    private val overrides: Map<String, Boolean>,
) {
    /** True when [flagName] is enabled: override map wins over env, env wins over [defaultValue]. */
    fun isEnabled(
        flagName: String,
        envProvider: (String) -> String? = System::getenv,
        defaultValue: Boolean = false,
    ): Boolean {
        val key = flagName.trim()
        if (key.isEmpty()) return defaultValue
        overrides[key]?.let { return it }
        val normalized = key.lowercase()
        overrides.entries.firstOrNull { it.key.trim().lowercase() == normalized }?.let { return it.value }
        val env = runCatching { envProvider(key) }.getOrNull()
        return parseEnv(env) ?: defaultValue
    }

    /**
     * An env lookup that serves the overrides first: a key this job overrides reads as `"on"` or `"off"` (the
     * spelling every TESSERA_* switch accepts), any other key falls through to [base]. Components that read switches
     * through an env lookup therefore see the job's settings without knowing about overrides.
     */
    fun wrap(base: (String) -> String?): (String) -> String? =
        { key ->
            val name = key.trim()
            val override =
                overrides[name] ?: overrides.entries.firstOrNull { it.key.trim().equals(name, ignoreCase = true) }?.value
            when (override) {
                null -> base(key)
                true -> "on"
                false -> "off"
            }
        }

    companion object {
        /** No overrides at all: every lookup falls through to env/default. */
        val EMPTY = HarnessFlagOverrides(emptyMap())

        private val TRUE_VALUES = setOf("true", "1", "on", "yes")
        private val FALSE_VALUES = setOf("false", "0", "off", "no")

        /** `"true"|"1"|"on"|"yes"` -> true, `"false"|"0"|"off"|"no"` -> false, blank/unknown -> null. */
        internal fun parseEnv(raw: String?): Boolean? {
            val v = raw?.trim()?.lowercase().orEmpty()
            if (v in TRUE_VALUES) return true
            if (v in FALSE_VALUES) return false
            return null
        }

        /**
         * Fail-open parse of an optional `"harnessFlags"` JSON object: non-boolean / invalid entries are ignored,
         * `"true"/"false"/"on"/"off"` strings are accepted, null or broken input yields [EMPTY].
         */
        fun fromJson(obj: JSONObject?): HarnessFlagOverrides {
            if (obj == null) return EMPTY
            return runCatching {
                val out = LinkedHashMap<String, Boolean>()
                for (k in obj.keys()) {
                    val name = k.trim()
                    if (name.isEmpty()) continue
                    when (val raw = obj.opt(k)) {
                        is Boolean -> {
                            out[name] = raw
                        }

                        is String -> {
                            when (raw.trim().lowercase()) {
                                in TRUE_VALUES -> out[name] = true
                                in FALSE_VALUES -> out[name] = false
                                else -> Unit
                            }
                        }

                        else -> {
                            Unit
                        }
                    }
                }
                HarnessFlagOverrides(out)
            }.getOrDefault(EMPTY)
        }
    }

    /** Serialized form; empty map yields an empty object. */
    fun toJson(): JSONObject {
        val out = JSONObject()
        overrides.forEach { (k, v) -> out.put(k, v) }
        return out
    }
}
