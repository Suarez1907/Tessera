package com.suarez.coder.vps.critic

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

    /** Always renders a block: missing evidence is itself a mandatory approval blocker. */
    fun renderPromptBlock(): String {
        val evidence = latest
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
    }
}
