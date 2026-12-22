package com.suarez.coder.vps.core

import org.json.JSONObject
import java.io.File

/** Checks files, declarations and signatures the task spells out before the job may finish. */
internal class ContractLayer(
    private val contract: TaskContract,
    private val root: File,
    private val toolbox: CoreToolbox,
) : CoreLayer {
    override val id = "contract"
    override val cost = LayerCost.FREE
    private var asked: List<String> = emptyList()

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        val changed = toolbox.changedPaths()
        if (changed.isEmpty()) return emptyList()
        val gaps = contract.gaps(root, changed)
        // The same gap is raised once: a model that has seen it and still finishes has a reason.
        val fresh = gaps.filterNot { it in asked }
        asked = asked + fresh
        return fresh
    }
}

/**
 * Builds and tests the change itself before the job may finish, so "done and tested" never rests on the model's word.
 * A check the model already passed on the same files is not run again.
 */
internal class VerifyLayer(
    private val toolbox: CoreToolbox,
    private val affected: AffectedTests,
    private val host: CoreHost,
) : CoreLayer {
    override val id = "verify"
    override val cost = LayerCost.FREE
    private var lastFailures: List<String>? = null
    private var rejections = 0
    private var pass = 0

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        if (pass != session.passes) {
            pass = session.passes
            lastFailures = null
            rejections = 0
        }
        if (rejections >= MAX_REJECTIONS) return emptyList()
        val changed = toolbox.changedPaths()
        if (changed.isEmpty()) return emptyList()
        val plan = affected.plan(changed)
        val command = plan?.commandFor(session.work.passedNow.map { it.command })
        if (command == null) {
            val last = session.work.lastCheck
            // No test runner is known here, so the newest result of the model's own check is what counts.
            if (plan != null || last == null || last.passed || last.editSeq != session.work.editSeq) return emptyList()
            return reject(last.failures, "The last check failed: ${last.command.take(200)}")
        }
        host.checkpoint()
        host.emit("status", JSONObject().put("message", "Bitirmeden önce doğrulanıyor: ${command.take(240)}"))
        val run = toolbox.runForHarness(command, session)
        val check = run.check
        host.emit(
            "core_verify",
            JSONObject().put("turn", session.turns).put("command", command.take(600)).put("passed", check?.passed == true).put("exit", run.exitCode).put("failures", check?.failures.orEmpty().size),
        )
        if (check?.passed == true) return emptyList()
        // Too slow to run here, or nothing to run: the delivery gate and CI still look at the change.
        if (run.exitCode == TIMED_OUT || run.text.contains(NO_TESTS)) return emptyList()
        return reject(check?.failures.orEmpty(), "This check fails on your change: $command\n${run.text.takeLast(MAX_OUTPUT_CHARS)}")
    }

    private fun reject(
        failures: List<String>,
        message: String,
    ): List<String> {
        // The same failures after another round of work: the model can do no more about them.
        if (failures.isNotEmpty() && failures == lastFailures) return emptyList()
        lastFailures = failures
        rejections++
        return listOf("$message\nFix the cause. If a failure has nothing to do with your change, say so in the summary and call finish again.")
    }

    companion object {
        private const val MAX_REJECTIONS = 3
        private const val MAX_OUTPUT_CHARS = 8_000
        private const val TIMED_OUT = 124
        private const val NO_TESTS = "No tests found for given includes"
    }
}

/** Tells the model twice that the job's money or turns run out, so it lands the work instead of being cut off. */
internal class LandingLayer(
    private val limits: CoreLimits,
    private val spentUsd: (CoreSession) -> Double,
) : CoreLayer {
    override val id = "landing"
    override val cost = LayerCost.FREE
    private var stage = 0

    override suspend fun afterTurn(session: CoreSession): String {
        val money = if (limits.maxBudgetUsd > 0.0) spentUsd(session) / limits.maxBudgetUsd else 0.0
        val share = maxOf(money, session.turns.toDouble() / limits.maxTurns)
        return when {
            stage < 2 && share >= LAST_CALL -> {
                stage = 2
                "Almost all of this job's budget is used. Make the code compile, run one check and call finish now; work that is not finished is judged as it is."
            }
            stage < 1 && share >= FIRST_CALL -> {
                stage = 1
                "About ${(share * 100).toInt()}% of this job's budget is used. Close the open requirements first, run the check and call finish."
            }
            else -> ""
        }
    }

    companion object {
        private const val FIRST_CALL = 0.65
        private const val LAST_CALL = 0.88
    }
}

/**
 * Reminds a model that looks up or edits one thing per reply that a reply can hold several calls. Every reply sends the
 * whole conversation again, so ten lookups in three replies are faster and cheaper than in ten.
 */
internal class BatchLayer : CoreLayer {
    override val id = "batch"
    override val cost = LayerCost.FREE
    private var lookups = 0
    private var edits = 0
    private var notes = 0

    override suspend fun afterTurn(session: CoreSession): String {
        val only = session.turnResults.singleOrNull()
        lookups = if (only?.call?.name in LOOKUPS) lookups + 1 else 0
        edits = if (only?.call?.name == "edit_file" && !only.text.startsWith("ERROR")) edits + 1 else 0
        if (notes >= MAX_NOTES || session.advisedAtTurn == session.turns) return ""
        val note =
            when {
                lookups >= MIN_LOOKUPS -> "Your last $lookups replies looked up one thing each. Name everything you still need to see and put those calls into one reply."
                edits >= MIN_EDITS -> "Your last $edits replies made one edit each. Send all the edits you already know in one reply; they are applied in order, also within one file."
                else -> return ""
            }
        lookups = 0
        edits = 0
        notes++
        return note
    }

    companion object {
        private const val MIN_LOOKUPS = 4
        private const val MIN_EDITS = 3
        private const val MAX_NOTES = 4
        private val LOOKUPS = setOf("read_file", "rg_search")
    }
}

/** Speaks up when edit after edit leaves the same failure standing. It never stops the job. */
internal class StuckLayer : CoreLayer {
    override val id = "stuck"
    override val cost = LayerCost.FREE
    private var noted: List<String>? = null

    override suspend fun afterTurn(session: CoreSession): String {
        val streak = session.work.sameFailureStreak()
        val failures = session.work.lastCheck?.failures.orEmpty()
        if (streak < MIN_STREAK || failures == noted) return ""
        noted = failures
        return "The same failure has survived $streak different edits: ${failures.first().take(200)}. The cause is probably somewhere else. " +
            "Read the failing test and every function it calls once more, name two other possible causes, and prove the likelier one with a small experiment before the next edit."
    }

    companion object {
        private const val MIN_STREAK = 3
    }
}

/**
 * Remembers the last state of the files that passed a check. When a limit cuts the job off while the code does not build,
 * that state is put back: working code with part of the task beats code that does not compile.
 */
internal class CheckpointLayer(
    private val toolbox: CoreToolbox,
    private val affected: AffectedTests,
    private val host: CoreHost,
) : CoreLayer {
    override val id = "checkpoint"
    override val cost = LayerCost.FREE
    private var savedTree: String? = null
    private var savedAt = -1

    override suspend fun afterTurn(session: CoreSession): String {
        if (session.work.green && session.work.editSeq != savedAt) {
            savedTree = toolbox.tree.snapshot()
            savedAt = session.work.editSeq
        }
        return ""
    }

    override suspend fun onForcedStop(
        session: CoreSession,
        stop: CoreStop,
    ) {
        val tree = savedTree ?: return
        if (session.work.editSeq == savedAt || session.work.green) return
        val command = affected.plan(toolbox.changedPaths())?.commandFor(emptyList()) ?: return
        val run = toolbox.runForHarness(command, session)
        // Code that builds stays, even with a failing test: it is further along than the saved state.
        val broken = run.check?.passed == false && run.check.failures.any { COMPILE_FAILURE.containsMatchIn(it) }
        if (!broken) return
        val restored = toolbox.tree.restore(tree) ?: return
        toolbox.sync(session)
        host.emit(
            "core_checkpoint_restored",
            JSONObject().put("stop", stop.wire).put("files", restored.size).put("message", "Kod derlenmiyordu; son çalışan hale dönüldü (${restored.size} dosya)"),
        )
    }

    companion object {
        private val COMPILE_FAILURE = Regex("""\.\w{1,4}:\d+""")
    }
}
