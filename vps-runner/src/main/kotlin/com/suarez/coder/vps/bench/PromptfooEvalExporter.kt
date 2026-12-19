package com.suarez.coder.vps.bench

/**
 * P28e: PromptfooEvalExporter — exports Tessera benchmark/eval tasks into the
 * MIT-licensed Promptfoo declarative YAML config format.
 *
 * Pure Kotlin, fail-open: no external YAML library is required and exportYaml
 * never throws; malformed inputs degrade to safe, valid YAML.
 */

/** A single eval task case to export as a Promptfoo test entry. */
data class EvalTaskCase(
    val id: String,
    val prompt: String,
    val expectedSubstrings: List<String> = emptyList(),
    val maxLatencyMs: Long? = null,
    val maxCostUsd: Double? = null,
)

/** A provider entry in the exported Promptfoo config. */
data class ProviderSpec(
    val id: String,
    val label: String,
)

object PromptfooEvalExporter {
    /**
     * Renders a clean, valid Promptfoo YAML document.
     *
     * Structure:
     * ```yaml
     * description: "..."
     * providers:
     *   - id: "..."
     *     label: "..."
     * tests:
     *   - description: "..."
     *     vars:
     *       prompt: "..."
     *     assert:
     *       - type: icontains
     *         value: "..."
     *       - type: latency
     *         threshold: 1000
     *       - type: cost
     *         threshold: 0.01
     * ```
     */
    fun exportYaml(
        description: String,
        providers: List<ProviderSpec>,
        cases: List<EvalTaskCase>,
    ): String =
        runCatching {
            val sb = StringBuilder()
            sb.append("description: ").append(quote(description)).append('\n')
            sb.append("providers:\n")
            if (providers.isEmpty()) {
                sb.append("  []\n")
            } else {
                for (p in providers) {
                    sb.append("  - id: ").append(quote(p.id)).append('\n')
                    sb.append("    label: ").append(quote(p.label)).append('\n')
                }
            }
            sb.append("tests:\n")
            if (cases.isEmpty()) {
                sb.append("  []\n")
            } else {
                for (c in cases) {
                    sb.append("  - description: ").append(quote(c.id)).append('\n')
                    sb.append("    vars:\n")
                    sb.append("      prompt: ").append(quote(c.prompt)).append('\n')
                    val asserts =
                        buildList {
                            for (sub in c.expectedSubstrings) {
                                add("      - type: icontains\n        value: ${quote(sub)}")
                            }
                            c.maxLatencyMs?.let {
                                add("      - type: latency\n        threshold: $it")
                            }
                            c.maxCostUsd?.let {
                                add("      - type: cost\n        threshold: ${formatDouble(it)}")
                            }
                        }
                    if (asserts.isEmpty()) {
                        sb.append("    assert: []\n")
                    } else {
                        sb.append("    assert:\n")
                        sb.append(asserts.joinToString("\n")).append('\n')
                    }
                }
            }
            sb.toString()
        }.getOrElse {
            // Fail-open: emit a minimal valid document rather than throwing.
            "description: \"export-error\"\nproviders: []\ntests: []\n"
        }

    /** Escapes a string as a double-quoted YAML scalar (quotes, newlines, colons, backslashes). */
    private fun quote(raw: String): String {
        val sb = StringBuilder(raw.length + 2)
        sb.append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun formatDouble(value: Double): String =
        if (value.isFinite()) {
            if (value == value.toLong().toDouble()) {
                value.toLong().toString()
            } else {
                value.toString()
            }
        } else {
            "0"
        }
}
