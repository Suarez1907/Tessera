package com.suarez.coder.vps

import java.security.MessageDigest

/**
 * P20b — Prompt prefix pinning guard (KV-cache hit-rate protection).
 *
 * The static prompt prefix (system prompt + sorted tool schema definitions) must be byte-identical across every turn of a
 * job. Any mutation of the prefix invalidates the provider-side KV cache and inflates input token costs by 3-5x.
 *
 * The guard:
 * - Computes a SHA-256 fingerprint of the raw static prefix on Turn 1 of a job. Tool schemas are sorted by their
 *   canonical JSON text, so the fingerprint does not depend on the order the tools were registered in.
 * - On subsequent turns, re-computes the fingerprint and reports drift when it differs.
 * - Does not hide volatile values. A timestamp, epoch, or turn/step counter inside the static prefix is part of the hash,
 *   so it reports drift. [PrefixDriftReport.volatileLeakDetected] flags it so the cause is visible in telemetry.
 *   Per-turn context belongs in the dynamic tail, passed to [canonicalizePrefix] as `dynamicTurnContext`.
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

    private val VOLATILE_PATTERNS = listOf(ISO_TIMESTAMP, EPOCH_TIMESTAMP, TURN_COUNTER, STEP_COUNTER)

    /** Structured telemetry for one observed turn. Never throws; on any internal failure this is a safe no-op. */
    data class PrefixDriftReport(
        val drifted: Boolean,
        val turn: Int,
        val expectedHash: String?,
        val actualHash: String?,
        val suspectedCause: String?,
        /** True when the raw static prefix contains a timestamp, epoch, or turn/step counter. Those values are hashed. */
        val volatileLeakDetected: Boolean = false,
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
     * Builds the hashed static prefix: the system prompt, then the tool schemas sorted by their text. The text is not
     * modified, so volatile values stay visible to the hash. [dynamicTurnContext] is appended strictly at the tail.
     */
    fun canonicalizePrefix(
        systemPrompt: String,
        toolSchemas: List<String>,
        dynamicTurnContext: String? = null,
    ): String =
        try {
            val staticPart =
                buildString {
                    append(systemPrompt)
                    append('\n')
                    toolSchemas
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

    /** True when [text] contains a timestamp, epoch, or turn/step counter. Used for telemetry only; it does not change text. */
    fun containsVolatilePattern(text: String): Boolean =
        try {
            VOLATILE_PATTERNS.any { it.containsMatchIn(text) }
        } catch (t: Throwable) {
            false
        }

    /**
     * Replaces volatile timestamps and turn/step counters with a placeholder. This is a diagnostic helper. The guard
     * does not call it before hashing, because stripping would hide the drift these values cause.
     */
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

    /** SHA-256 hex fingerprint of the canonical static prefix (no volatile stripping). */
    fun fingerprint(
        systemPrompt: String,
        toolSchemas: List<String>,
    ): String = fingerprintOfCanonical(canonicalizePrefix(systemPrompt, toolSchemas))

    /** SHA-256 hex of an already canonicalized prefix string. */
    fun fingerprintOfCanonical(canonical: String): String = sha256Hex(canonical)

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
     * [toolSchemas] should be canonical JSON text per tool, so the same tool set always produces the same bytes.
     */
    fun observe(
        turn: Int,
        systemPrompt: String,
        toolSchemas: List<String>,
    ): PromptPrefixPinningGuard.PrefixDriftReport {
        return try {
            if (!enabled) return PromptPrefixPinningGuard.PrefixDriftReport.noOp(turn, cause = "flag_off")
            val canonical = PromptPrefixPinningGuard.canonicalizePrefix(systemPrompt, toolSchemas)
            val actual = PromptPrefixPinningGuard.fingerprintOfCanonical(canonical)
            val leak = PromptPrefixPinningGuard.containsVolatilePattern(canonical)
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
                    volatileLeakDetected = leak,
                )
            }
            if (actual == pinned) {
                PromptPrefixPinningGuard.PrefixDriftReport(
                    drifted = false,
                    turn = turn,
                    expectedHash = pinned,
                    actualHash = actual,
                    suspectedCause = null,
                    volatileLeakDetected = leak,
                )
            } else {
                val base =
                    "static prefix mutated after turn $pinnedTurn " +
                        "(system prompt or tool schemas changed; KV-cache invalidated)"
                PromptPrefixPinningGuard.PrefixDriftReport(
                    drifted = true,
                    turn = turn,
                    expectedHash = pinned,
                    actualHash = actual,
                    suspectedCause =
                        if (leak) {
                            "$base; volatile timestamp/turn/step value present in static prefix"
                        } else {
                            base
                        },
                    volatileLeakDetected = leak,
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
