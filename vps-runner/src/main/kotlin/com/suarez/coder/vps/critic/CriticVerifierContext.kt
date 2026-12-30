package com.suarez.coder.vps.critic

import com.suarez.coder.vps.VpsAdversarialReviewer
import java.io.File

/** Latest local verifier evidence which the independent Critic is required to consider. */
class CriticVerifierContext(
    private val outputTailChars: Int = DEFAULT_OUTPUT_TAIL_CHARS,
) {
    data class Evidence(
        val tool: String,
        val command: String,
        val buildRoot: String,
        val exitCode: Int,
        val outputTail: String,
    )

    @Volatile
    private var latest: Evidence? = null

    val hasPassingVerification: Boolean get() = latest?.exitCode == 0

    fun capture(
        tool: String,
        command: String,
        buildRoot: String,
        exitCode: Int,
        output: String,
    ) {
        ownChecks = null
        latest =
            Evidence(
                tool = tool.trim().ifBlank { "unknown" },
                command = command.trim(),
                buildRoot = buildRoot.trim(),
                exitCode = exitCode,
                outputTail = output.takeLast(outputTailChars.coerceAtLeast(0)),
            )
    }

    fun capture(
        tool: String,
        command: String,
        buildRoot: File?,
        exitCode: Int,
        output: String,
    ) = capture(tool, command, buildRoot?.absolutePath.orEmpty(), exitCode, output)

    fun latest(): Evidence? = latest

    /**
     * What the job itself ran on exactly the delivered files, for a repository that the runner has no build of its own for.
     * Null while a build of the runner is what counts.
     */
    @Volatile
    private var ownChecks: List<OwnCheck>? = null

    data class OwnCheck(
        val command: String,
        val passed: Boolean,
        val failures: List<String> = emptyList(),
    )

    fun captureOwnChecks(checks: List<OwnCheck>) {
        ownChecks = checks
        latest = null
    }

    /** True when nobody could have brought the evidence. */
    private val lacksVerifier: Boolean get() = latest == null && ownChecks != null

    /**
     * Takes findings out of the way that only say that no verifier ran. The runner knows that better than the Critic, the
     * worker cannot change it, and tested work of 48 minutes was thrown away over it.
     */
    fun withoutEvidenceFindings(result: VpsAdversarialReviewer.Result): VpsAdversarialReviewer.Result {
        val isFine = if (lacksVerifier) ownChecks.orEmpty().all { it.passed } else hasPassingVerification
        if (!isFine) return result
        val kept = result.findings.filterNot { ABOUT_EVIDENCE.containsMatchIn(it.issue) }
        if (kept.size == result.findings.size) return result
        val verdict = if (result.verdict == VpsAdversarialReviewer.Verdict.FIX_REQUIRED && kept.isEmpty()) VpsAdversarialReviewer.Verdict.PASS else result.verdict
        return result.copy(verdict = verdict, findings = kept)
    }

    private fun renderOwnChecks(checks: List<OwnCheck>): String =
        "[VERIFIER_EVIDENCE]\n" +
            "status=NO_BUILD_OF_THE_RUNNER_FOR_THIS_REPOSITORY\n" +
            (if (checks.isEmpty()) "No test ran here; GitHub CI checks the change after the delivery.\n" else "Run by the job on exactly these files:\n") +
            checks.joinToString("") { check -> "exitCode=${if (check.passed) 0 else 1} command=${check.command}\n" + check.failures.take(MAX_FAILURES).joinToString("") { "  $it\n" } } +
            "Review the diff itself. Do not report a finding about missing verifier evidence, and ignore old logs in .tessera/.\n" +
            "[/VERIFIER_EVIDENCE]"

    /** Always renders a block: missing evidence is itself a mandatory approval blocker. */
    fun renderPromptBlock(): String {
        val evidence = latest
        if (evidence == null) ownChecks?.let { return renderOwnChecks(it) }
        val body =
            if (evidence == null) {
                "tool=NONE\ncommand=NONE\nbuildRoot=NONE\nexitCode=NONE\noutputTail=NO_VERIFIER_RUN_RECORDED"
            } else {
                "tool=${evidence.tool}\ncommand=${evidence.command}\nbuildRoot=${evidence.buildRoot}\n" +
                    "exitCode=${evidence.exitCode}\noutputTail:\n${evidence.outputTail.ifBlank { "<empty>" }}"
            }
        return "[VERIFIER_EVIDENCE]\n$body\n" +
            "MANDATORY: Block approval with a HIGH finding if exitCode != 0, exitCode is NONE, " +
            "or no passing verification was recorded. Do not treat an unverified diff as approved.\n" +
            "[/VERIFIER_EVIDENCE]"
    }

    /**
     * Block for a Critic that runs while the verifier is still running (speculative review). The runner does not
     * deliver unless that verifier passes, so the Critic must not block on the evidence it cannot have yet. Without
     * this, the speculative Critic always saw NO_VERIFIER_RUN_RECORDED, raised a HIGH VERIFIER_EVIDENCE finding and
     * cost the job a repair cycle even when Gradle then passed.
     */
    fun renderPendingBlock(verifierCommand: String): String =
        "[VERIFIER_EVIDENCE]\n" +
            "status=RUNNING_IN_PARALLEL\ncommand=${verifierCommand.trim().ifBlank { "unknown" }}\n" +
            "The runner is running this verifier now and will not deliver the change unless it exits 0. " +
            "Review the diff itself. Do not report a finding about missing or pending verifier evidence.\n" +
            "[/VERIFIER_EVIDENCE]"

    companion object {
        const val DEFAULT_OUTPUT_TAIL_CHARS = 6_000
        private const val MAX_FAILURES = 8
        private val ABOUT_EVIDENCE = Regex("VERIFIER_EVIDENCE|NO_VERIFIER_RUN_RECORDED|exitCode ?= ?NONE")
    }
}
