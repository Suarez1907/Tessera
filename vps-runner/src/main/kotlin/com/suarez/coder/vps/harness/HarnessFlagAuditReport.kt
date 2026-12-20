package com.suarez.coder.vps.harness

import com.suarez.coder.vps.DefaultOnFlag
import java.security.MessageDigest

/**
 * Read-only audit of the eight Frontier-Equalizer / Token-Diet harness env flags, for `speed-v4` A/B telemetry logs.
 *
 * 100% fail-open: any exception while reading the environment yields [FlagSnapshot.EMPTY] and a matching summary, so
 * auditing can never fail a job. This report only observes; it never decides or changes flag behaviour. Only flag
 * names are ever written; environment values are never logged.
 */
object HarnessFlagAuditReport {
    /** The eight audited flags, fixed and ordered. */
    val FLAGS: List<String> =
        listOf(
            "TESSERA_TOOL_OUTPUT_BUDGET",
            "TESSERA_TOOL_ARGS_REPAIR",
            "TESSERA_SURGICAL_COMPILE_CARD",
            "TESSERA_FUZZY_PATCH",
            "TESSERA_HYPOTHESIS_RESET",
            "TESSERA_PREFIX_PINNING",
            "TESSERA_ATOMIC_MICRO_PLAN",
            "TESSERA_BEST_OF_N",
        )

    private val TRUTHY = setOf("1", "true", "yes", "on")

    /** Flags active by default (see [DefaultOnFlag]). Unset or unrecognized values count as enabled for these. */
    private val DEFAULT_ON = setOf("TESSERA_TOOL_OUTPUT_BUDGET")
    private const val EMPTY_FINGERPRINT = "000000000000"

    /**
     * Which flags are enabled, which are disabled, and a stable fingerprint of the enabled set.
     *
     * @property enabledFlags enabled flag names, in [FLAGS] order.
     * @property disabledFlags disabled flag names, in [FLAGS] order.
     * @property fingerprint first 12 hex chars of SHA-256 over the newline-joined enabled names;
     *   [EMPTY_FINGERPRINT] when nothing is enabled. Deterministic across JVMs (no `hashCode`).
     */
    data class FlagSnapshot(
        val enabledFlags: List<String>,
        val disabledFlags: List<String>,
        val fingerprint: String,
    ) {
        companion object {
            /** Safe snapshot when every flag is off or the environment could not be read. */
            val EMPTY =
                FlagSnapshot(
                    enabledFlags = emptyList(),
                    disabledFlags = FLAGS.toList(),
                    fingerprint = EMPTY_FINGERPRINT,
                )
        }
    }

    /**
     * Reads the eight flags through [envProvider] and classifies them. Fail-open: any exception returns
     * [FlagSnapshot.EMPTY].
     */
    fun snapshot(envProvider: (String) -> String? = System::getenv): FlagSnapshot =
        try {
            val enabled = ArrayList<String>(FLAGS.size)
            val disabled = ArrayList<String>(FLAGS.size)
            for (flag in FLAGS) {
                if (isEnabledFlag(flag, envProvider(flag))) enabled += flag else disabled += flag
            }
            FlagSnapshot(
                enabledFlags = enabled,
                disabledFlags = disabled,
                fingerprint = fingerprintOf(enabled),
            )
        } catch (_: Throwable) {
            FlagSnapshot.EMPTY
        }

    /**
     * Compact one-line summary for telemetry logs, e.g.
     * `flagAudit on=3/8 fp=a1b2c3d4e5f6 enabled=A,B,C`. Never contains newlines and never exceeds 300 chars.
     * Fail-open: any exception yields the empty-snapshot summary.
     */
    fun summary(envProvider: (String) -> String? = System::getenv): String =
        try {
            val snap = snapshot(envProvider)
            val enabledPart = if (snap.enabledFlags.isEmpty()) "" else " enabled=" + snap.enabledFlags.joinToString(",")
            ("flagAudit on=${snap.enabledFlags.size}/${FLAGS.size} fp=${snap.fingerprint}$enabledPart")
                .filterNot { it == '\n' || it == '\r' }
                .take(300)
        } catch (_: Throwable) {
            "flagAudit on=0/${FLAGS.size} fp=$EMPTY_FINGERPRINT"
        }

    private fun isEnabledFlag(
        flag: String,
        raw: String?,
    ): Boolean = if (flag in DEFAULT_ON) DefaultOnFlag.isActive(raw) else raw?.trim()?.lowercase() in TRUTHY

    private fun fingerprintOf(enabled: List<String>): String {
        if (enabled.isEmpty()) return EMPTY_FINGERPRINT
        val digest =
            MessageDigest
                .getInstance("SHA-256")
                .digest(enabled.joinToString("\n").toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(12)
    }
}
