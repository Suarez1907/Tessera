package com.suarez.coder.vps

import java.security.MessageDigest

/**
 * P20b — Prompt prefix pinning guard (KV-cache hit-rate protection).
 *
 * The static prompt prefix (system prompt + sorted tool schema definitions) must be byte-identical across every turn of a
 * job. Any mutation of the prefix invalidates the provider-side KV cache and inflates input token costs by 3-5x.
 *
 * The guard:
 * - Computes a SHA-256 fingerprint of the canonicalized static prefix on Turn 1 of a job.
 * - On subsequent turns, re-computes the fingerprint and reports drift when it differs.
 * - [canonicalizePrefix] strips volatile timestamps/turn-counters from the prefix and moves dynamic turn context strictly
 *   to the tail, so legitimate per-turn changes do not register as drift.
 *
 * The guard is behind the `TESSERA_PREFIX_PINNING=on` env flag (default OFF) and is 100% fail-open: every public entry
 * point catches all exceptions and returns a safe no-op result. It never aborts a job.
 */
object PromptPrefixPinningGuard {
    const val ENV_FLAG = "TESSERA_PREFIX_PINNING"
    const val FLAG_ON = "on"

    /** ISO-8601 date/time, e.g. `2024-05-01T12:34:56Z` or `2024-05-01 12:34:56.123+02:00`. */
    private val ISO_TIMESTAMP =
        Regex(
            """\d{4}-\d{2}-\d{2}[T ]\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:?\d{2})?""",
        )

    /** Epoch timestamps: 10-digit seconds or 13-digit milliseconds, standalone. */
    private val EPOCH_TIMESTAMP = Regex("""\b1\d{9}(?:\d{3})?\b""")

    /** Turn counters such as `turn 3`, `Turn 12/40`, `turn=7`, `#turn 2`. */
    private val TURN_COUNTER = Regex("""(?i)\bturn\s*[=#]?\s*\d+(?:\s*/\s*\d+)?""")

    /** Standalone step/iteration counters such as `step 4`, `iteration 9`. */
    private val STEP_COUNTER = Regex("""(?i)\b(?:step|iteration)\s*[=#]?\s*\d+\b""")

    /** Runs of two or more spaces (alignment padding left behind after stripping). */
    private val MULTI_SPACE = Regex(" {2,}")

    /** A volatile placeholder adjacent to punctuation or whitespace, e.g. ` Run at <volatile>.` or ` (<volatile>)`. */
    private val VOLATILE_SEGMENT =
        Regex("""(?is)[\s(\["']*(?:[A-Za-z][A-Za-z ]{0,24}?[=:]?\s*)?<volatile>\s*[\s).,\]"']*""")

    private const val VOLATILE_PLACEHOLDER = "<volatile>"

    /** Structured telemetry for one observed turn. Never throws; on any internal failure this is a safe no-op. */
    data class PrefixDriftReport(
        val drifted: Boolean,
        val turn: Int,
        val expectedHash: String?,
        val actualHash: String?,
        val suspectedCause: String?,
    ) {
        companion object {
            /** Safe no-op result used when the flag is off or an internal error occurred. */
            fun noOp(
                turn: Int = 0,
                cause: String? = null,
            ): PrefixDriftReport =
                PrefixDriftReport(
                    drifted = false,
                    turn = turn,
                    expectedHash = null,
                    actualHash = null,
                    suspectedCause = cause,
                )
        }
    }

    /** True only when `TESSERA_PREFIX_PINNING` is exactly `on` (case-insensitive). Default OFF. */
    fun isEnabled(env: Map<String, String> = System.getenv()): Boolean =
        try {
            env[ENV_FLAG]?.trim()?.equals(FLAG_ON, ignoreCase = true) == true
        } catch (t: Throwable) {
            false
        }

    /**
     * Strips volatile timestamps and turn/step counters from the static prefix so the fingerprint is stable across turns,
     * then appends [dynamicTurnContext] strictly at the tail (never inside the static prefix).
     */
    fun canonicalizePrefix(
        systemPrompt: String,
        toolSchemas: List<String>,
        dynamicTurnContext: String? = null,
    ): String =
        try {
            val staticPart =
                buildString {
                    append(stripVolatile(systemPrompt))
                    append('\n')
                    toolSchemas
                        .map { stripVolatile(it) }
                        .sorted()
                        .forEach {
                            append(it)
                            append('\n')
                        }
                }
            val tail = dynamicTurnContext?.takeIf { it.isNotBlank() }
            if (tail == null) staticPart else "$staticPart\n--- dynamic turn context (tail) ---\n$tail"
        } catch (t: Throwable) {
            // Fail-open: fall back to a raw concatenation so callers still get a deterministic string.
            systemPrompt + "\n" + toolSchemas.sorted().joinToString("\n")
        }

    /** Replaces volatile timestamps and turn/step counters with a stable placeholder. */
    fun stripVolatile(text: String): String =
        try {
            text
                .replace(ISO_TIMESTAMP, VOLATILE_PLACEHOLDER)
                .replace(EPOCH_TIMESTAMP, VOLATILE_PLACEHOLDER)
                .replace(TURN_COUNTER, VOLATILE_PLACEHOLDER)
                .replace(STEP_COUNTER, VOLATILE_PLACEHOLDER)
                .replace(VOLATILE_SEGMENT, "")
                .replace(MULTI_SPACE, " ")
        } catch (t: Throwable) {
            text
        }

    /** SHA-256 hex fingerprint of the canonicalized static prefix. */
    fun fingerprint(
        systemPrompt: String,
        toolSchemas: List<String>,
    ): String = sha256Hex(canonicalizePrefix(systemPrompt, toolSchemas))

    private fun sha256Hex(text: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * Per-job tracker. Call [observe] once per turn with the current system prompt and tool schemas.
 *
 * Turn 1 pins the expected fingerprint; later turns compare against it. All methods are fail-open: when the env flag is
 * off or anything throws, a no-op report is returned and no state is mutated in a way that can break the job.
 */
class PrefixPinningSession(
    private val envProvider: () -> Map<String, String> = { System.getenv() },
) {
    private var pinnedHash: String? = null
    private var pinnedTurn: Int = 0

    /** True when the env flag enables the guard. Evaluated per call so tests can flip it. */
    val enabled: Boolean
        get() =
            try {
                PromptPrefixPinningGuard.isEnabled(envProvider())
            } catch (t: Throwable) {
                false
            }

    /**
     * Observes one turn. On turn 1 (or the first observed turn) the fingerprint is pinned. On later turns the
     * fingerprint is compared; a mismatch yields [PrefixDriftReport.drifted] = true with a suspected cause.
     */
    fun observe(
        turn: Int,
        systemPrompt: String,
        toolSchemas: List<String>,
    ): PromptPrefixPinningGuard.PrefixDriftReport {
        return try {
            if (!enabled) return PromptPrefixPinningGuard.PrefixDriftReport.noOp(turn, cause = "flag_off")
            val actual = PromptPrefixPinningGuard.fingerprint(systemPrompt, toolSchemas)
            val pinned = pinnedHash
            if (pinned == null) {
                pinnedHash = actual
                pinnedTurn = turn
                return PromptPrefixPinningGuard.PrefixDriftReport(
                    drifted = false,
                    turn = turn,
                    expectedHash = actual,
                    actualHash = actual,
                    suspectedCause = null,
                )
            }
            if (actual == pinned) {
                PromptPrefixPinningGuard.PrefixDriftReport(
                    drifted = false,
                    turn = turn,
                    expectedHash = pinned,
                    actualHash = actual,
                    suspectedCause = null,
                )
            } else {
                PromptPrefixPinningGuard.PrefixDriftReport(
                    drifted = true,
                    turn = turn,
                    expectedHash = pinned,
                    actualHash = actual,
                    suspectedCause =
                        "static prefix mutated after turn $pinnedTurn " +
                            "(system prompt or tool schemas changed; KV-cache invalidated)",
                )
            }
        } catch (t: Throwable) {
            PromptPrefixPinningGuard.PrefixDriftReport.noOp(turn, cause = "guard_error:${t.javaClass.simpleName}")
        }
    }

    /** Clears the pinned fingerprint (e.g. when a job restarts). */
    fun reset() {
        try {
            pinnedHash = null
            pinnedTurn = 0
        } catch (t: Throwable) {
            // Fail-open: nothing to do.
        }
    }
}
