package com.suarez.coder.vps.core

import org.json.JSONObject
import java.io.File

/** Shows the model at the start where the names of the task are in the code. */
internal class MapLayer(
    private val map: TaskMap,
    private val host: CoreHost,
) : CoreLayer {
    override val id = "map"
    override val cost = LayerCost.FREE

    override fun taskNote(task: String): String {
        val startedAt = System.nanoTime()
        val text = map.describe(task)
        val ms = (System.nanoTime() - startedAt) / 1_000_000
        if (text.isNotEmpty()) host.emit("task_map", JSONObject().put("chars", text.length).put("durationMs", ms).put("preview", text).put("message", "Görevdeki adların koddaki yerleri bulundu ($ms ms)"))
        return text
    }
}

/**
 * Keeps the job to what the task spells out: files, declarations and signatures are checked before it may finish, and
 * topics the task only names are left alone. Titles like "pricing, bridge hardening and atomic stores" sent the measured
 * jobs searching the code for work to invent. The rule stands right behind the task, because Ergo passed over it in the
 * system message.
 */
internal class ContractLayer(
    private val contract: TaskContract,
    private val root: File,
    private val toolbox: CoreToolbox,
) : CoreLayer {
    override val id = "contract"
    override val cost = LayerCost.FREE
    private var asked: List<String> = emptyList()

    override fun taskNote(task: String): String =
        if (contract.declarations.isEmpty() && contract.assertions.isEmpty()) {
            ""
        } else {
            "What counts is what the task spells out: its tests, assertions and declarations, and the behaviour its sentences describe. " +
                "A topic it only names, such as a word in its title, gets no search and no change; say in the finish summary that you left it out."
        }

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

/** Keeps the job from ending in the middle of a merge or rebase, which would deliver files with both sides of a conflict in them. */
internal class MergeLayer(
    private val tree: TreeState,
) : CoreLayer {
    override val id = "merge"
    override val cost = LayerCost.FREE
    private var named: List<String> = emptyList()

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        if (tree.isRebasing()) return listOf("A git rebase is not done yet. Solve what is left and run git rebase --continue, or take it back with git rebase --abort.")
        // Named once: a file may be about such marks.
        val fresh = tree.conflicted() - named.toSet()
        named = named + fresh
        return if (fresh.isEmpty()) emptyList() else listOf("Conflict markers are left in ${fresh.joinToString(", ")}. Keep what both sides wanted and remove the markers.")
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

    /** The newest failures of each build tool. */
    private val lastFailures = HashMap<String, List<String>>()
    private var rejections = 0
    private var pass = 0

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        if (pass != session.passes) {
            pass = session.passes
            lastFailures.clear()
            rejections = 0
        }
        if (rejections >= MAX_REJECTIONS) return emptyList()
        val changed = toolbox.changedPaths()
        if (changed.isEmpty()) return emptyList()
        var checked = false
        for (plan in affected.plans(changed)) {
            val command = open(plan, session)
            if (command != null) {
                val run = checkedRun(command, plan, changed, session)
                val check = run.check ?: continue
                // Too slow to run here, or nothing to run: the delivery gate and CI still look at the change.
                val failed = !check.passed && run.exitCode != TIMED_OUT && !run.text.contains(NO_TESTS)
                val open = if (failed) reject(plan.runner, check.failures, "This check fails on your change: $command\n${run.text.takeLast(MAX_OUTPUT_CHARS)}") else emptyList()
                if (open.isNotEmpty()) return open
            }
            checked = true
        }
        // Nothing here knows or has the tool that tests this change, so the newest result of the model's own check is what counts.
        val last = session.work.lastCheck
        if (checked || last == null || last.passed || last.editSeq != session.work.editSeq) return emptyList()
        return reject("own", last.failures, "The last check failed: ${last.command.take(200)}")
    }

    private suspend fun checkedRun(
        command: String,
        plan: AffectedTests.Plan,
        changed: List<String>,
        session: CoreSession,
    ): CoreShell.Run {
        val run = check(command, session)
        // One or two failures among tests that passed, in classes that have nothing to do with the changed files by name:
        // on a busy machine that is often a test that ran out of time, so it gets a second run of its own.
        val again = open(plan, session)
        val retry = run.check?.passed == false && again != null && again != command && seemsUnrelated(run.check.failures, changed)
        return if (retry && again != null) check(again, session) else run
    }

    /** What [plan] still has to run after everything that passed on the current files. */
    private fun open(
        plan: AffectedTests.Plan,
        session: CoreSession,
    ): String? = plan.commandFor(session.work.passedNow.map { it.command }, session.work.passedClassesNow)

    private suspend fun check(
        command: String,
        session: CoreSession,
    ): CoreShell.Run {
        host.checkpoint()
        host.emit("status", JSONObject().put("message", "Bitirmeden önce doğrulanıyor: ${command.take(240)}"))
        val run = toolbox.runForHarness(command, session)
        host.emit(
            "core_verify",
            JSONObject().put("turn", session.turns).put("command", command.take(600)).put("passed", run.check?.passed == true).put("exit", run.exitCode).put("failures", run.check?.failures.orEmpty().size),
        )
        return run
    }

    private fun seemsUnrelated(
        failures: List<String>,
        changed: List<String>,
    ): Boolean {
        val classes = failures.mapNotNull { TEST_FAILURE.find(it)?.groupValues?.get(1) }.distinct()
        if (classes.isEmpty() || classes.size > MAX_RETRIED_CLASSES || failures.any { !TEST_FAILURE.containsMatchIn(it) }) return false
        return classes.none { name -> changed.any { name.startsWith(it.substringAfterLast('/').substringBeforeLast('.')) } }
    }

    private fun reject(
        tool: String,
        failures: List<String>,
        message: String,
    ): List<String> {
        val before = lastFailures.put(tool, failures)
        // The same failures after another round of work: the model can do no more about them.
        if (failures.isNotEmpty() && failures == before) return emptyList()
        rejections++
        return listOf("$message\nFix the cause. If a failure has nothing to do with your change, say so in the summary and call finish again.")
    }

    companion object {
        private const val MAX_REJECTIONS = 6
        private const val MAX_OUTPUT_CHARS = 8_000
        private const val TIMED_OUT = 124
        private const val NO_TESTS = "No tests found for given includes"
        private const val MAX_RETRIED_CLASSES = 2

        /** `a.b.PriceTest.adds: message`; group 1 is the class. */
        private val TEST_FAILURE = Regex("""^(?:[\w$]+\.)*([A-Z]\w*)\.[^:/]+: """)
    }
}

/**
 * Cuts a whole Android test suite down to the tests that can see the change. Models like to end a job with every suite of
 * the repository, although `finish` runs the tests that matter. In the measured jobs the Android one took 5 to 15 minutes
 * and found nothing. A suite that the task asks for runs whole until it has passed once; after that only what changed since
 * can break it. Nothing is forbidden: the same command sent again runs as it is.
 */
internal class SuiteLayer(
    task: String,
    private val toolbox: CoreToolbox,
    private val affected: AffectedTests,
    private val host: CoreHost,
) : CoreLayer {
    override val id = "suite"
    override val cost = LayerCost.FREE
    private val askedFor = ASKED_FOR.containsMatchIn(task)
    private var runWhole = false
    private var lastCut: Pair<Set<String>, Int>? = null

    override suspend fun onCommand(
        command: String,
        session: CoreSession,
    ): CommandSwap? {
        if (runWhole) return null
        val changed = toolbox.changedPaths()
        val cut = affected.withoutWholeAndroidSuites(command, changed) ?: return null
        val passed = session.work.checks.any { it.passed && affected.withoutWholeAndroidSuites(it.command, changed)?.testClasses?.keys.orEmpty().containsAll(cut.testClasses.keys) }
        if (askedFor && !passed) return null
        val asked = cut.testClasses.keys to session.work.editSeq
        if (asked == lastCut) {
            runWhole = true
            return null
        }
        lastCut = asked
        host.emit("status", JSONObject().put("message", "Android test takımının tümü yerine değişikliği gören testler koşuluyor: ${cut.command.take(240)}"))
        val ran =
            cut.testClasses.entries.joinToString(" ") { (module, classes) ->
                if (classes.isEmpty()) "No test in $module mentions what you changed, so its tests were only compiled." else "Of $module only the tests that mention what you changed ran: ${classes.joinToString(", ")}."
            }
        val before = if (passed) "The whole suite passed earlier in this job. " else ""
        return CommandSwap(cut.command, "$before$ran The whole suite takes many minutes. Send the same command again if you need all of it.")
    }

    companion object {
        /** The task itself asks for the whole suite. */
        private val ASKED_FOR = Regex("""gradlew?\b(?![^\n]*--tests)[^\n]*UnitTest\b""")
    }
}

/**
 * Shows the task again once the tests pass on the latest edits, and asks for the finish. In the first measured pack 70% of
 * a job's time went by after its first green test, mostly in throwaway tests, whole suites and diffs read once more, which
 * `finish` makes needless.
 */
internal class WrapUpLayer(
    private val contract: TaskContract,
    private val root: File,
    private val toolbox: CoreToolbox,
) : CoreLayer {
    override val id = "wrapup"
    override val cost = LayerCost.FREE
    private var checks = 0
    private var notes = 0
    private val told = HashSet<String>()

    override suspend fun afterTurn(session: CoreSession): String {
        val checked = session.work.checks.size > checks
        checks = session.work.checks.size
        // A finish that was turned down says itself what to do next.
        if (!checked || !session.work.green || session.work.lastCheck?.kind != BuildCommands.Kind.TEST || session.turnResults.any { it.call.name == CoreLoop.FINISH }) return ""
        val changed = toolbox.changedPaths()
        if (changed.all(AffectedTests::isTestPath)) return ""
        val open = contract.gaps(root, changed).filter(told::add)
        if (open.isNotEmpty()) return "The tests pass on your latest edits. Still open from the task:\n" + open.joinToString("\n") { "- $it" }
        if (notes >= MAX_NOTES) return ""
        notes++
        if (notes > 1) return "The tests pass on your latest edits. If no point of the task is open, call finish now: it runs the tests your change can affect by itself."
        val files = changed.take(MAX_FILES).joinToString(", ") + if (changed.size > MAX_FILES) " and ${changed.size - MAX_FILES} more" else ""
        return "The tests pass on your latest edits. Changed files: $files.\n${taskOf(session)}\n" +
            "If a point it spells out is open, work on it next; a topic it only names is none. If nothing is open, call finish in your next reply: it runs the tests of every module your change can affect " +
            "and sends you back with what fails. Throwaway tests, whole suites and another look at the diff before that only cost time."
    }

    /** The task in full, because by now it stands far back in the conversation. */
    private fun taskOf(session: CoreSession): String {
        if (session.task.length > MAX_TASK_CHARS) return "Go through the task at the top of this conversation point by point and compare it with your change."
        // "Yes, do that" says nothing without what stood before it.
        if (session.isContinued && session.task.length < MIN_TASK_CHARS) return "Go through what the user asked for in this chat point by point and compare it with your change."
        val later = session.messages.drop(session.taskAt + 1).filter { it.optString("role") == "user" }.map { it.optString("content") }.filter { it.startsWith(CoreLoop.USER_MESSAGE_PREFIX) }
        val text = (listOf(session.task.trim()) + later.map { "Later the user wrote: " + it.removePrefix(CoreLoop.USER_MESSAGE_PREFIX).trim() }).joinToString("\n\n")
        return "This is the task once more. Compare it with your change point by point.\n<task>\n$text\n</task>"
    }

    companion object {
        private const val MAX_NOTES = 3
        private const val MAX_FILES = 12
        private const val MAX_TASK_CHARS = 8_000
        private const val MIN_TASK_CHARS = 200
    }
}

/** Tells the model twice that the job's money or turns run out, so it lands the work instead of being cut off. */
internal class LandingLayer(
    private val limits: CoreLimits,
    private val readOnly: Boolean = false,
    /** In a chat the money may go into a question, which ends with an answer and not with a build. */
    private val talk: Boolean = false,
    private val spentUsd: (CoreSession) -> Double,
) : CoreLayer {
    override val id = "landing"
    override val cost = LayerCost.FREE
    private var stage = 0

    override suspend fun afterTurn(session: CoreSession): String {
        val money = if (limits.maxBudgetUsd > 0.0) spentUsd(session) / limits.maxBudgetUsd else 0.0
        val share = maxOf(money, session.turns.toDouble() / limits.maxTurns)
        val mayBeAsked = talk && session.work.editSeq == 0
        return when {
            stage < 2 && share >= LAST_CALL -> {
                stage = 2
                "Almost all of this job's budget is used. " +
                    if (readOnly) {
                        "Call finish now with the answer from what you have read, and say what you could not look up."
                    } else if (mayBeAsked) {
                        "If the user asked a question, answer it now from what you have read, and say what you could not look up. If they asked for a change, make its most important part now, run one check and call finish."
                    } else {
                        "Make the code compile, run one check and call finish now; work that is not finished is judged as it is."
                    }
            }
            stage < 1 && share >= FIRST_CALL -> {
                stage = 1
                "About ${(share * 100).toInt()}% of this job's budget is used. " +
                    if (readOnly) {
                        "Look up only what the answer still needs, then call finish with it."
                    } else if (mayBeAsked) {
                        "If the user asked a question, look up only what the answer still needs. If they asked for a change, start with it now."
                    } else {
                        "Close the open requirements first, run the check and call finish."
                    }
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
 * Speaks up when reply after reply only reads. On a task with many parts a model likes to read for all of them before it
 * changes anything, and then the money runs out, or the long history is shortened, before the first edit. It names what
 * the task spells out as the place to start, and speaks up earlier when there is such a thing. It never stops the job and
 * never forbids a read.
 */
internal class StartLayer(
    private val contract: TaskContract,
    private val root: File,
    /** In a chat the reading may be for a question, so the note has a way out for that. */
    private val talk: Boolean = false,
) : CoreLayer {
    override val id = "start"
    override val cost = LayerCost.FREE
    private var editSeq = 0
    private var changedAt = 0
    private var siteLooks = 0
    private var noteAt = EARLY_NOTE
    private var notes = 0

    override suspend fun afterTurn(session: CoreSession): String {
        if (session.work.editSeq != editSeq) {
            editSeq = session.work.editSeq
            changedAt = session.turns
            siteLooks = session.work.siteLooks
            noteAt = EARLY_NOTE
        }
        val reading = session.turns - changedAt
        // After a green test the question is whether to finish, and that is asked elsewhere.
        if (reading < noteAt || notes >= MAX_NOTES || session.work.green || session.advisedAtTurn == session.turns) return ""
        val open = contract.notYetThere(root)
        if (open.isEmpty() && reading < FIRST_NOTE) return ""
        noteAt = reading + NEXT_NOTE
        notes++
        session.advisedAtTurn = session.turns
        if (talk && open.isEmpty() && (session.work.siteLooks - siteLooks) * 2 >= reading) {
            return "You have looked at things outside the repository for $reading replies, and the user has seen none of it. If they asked where something is or whether it can be done, answer now: what you found and at which address, " +
                "with an example, what you did not find, and what you would do next. If they asked you to build it, write the code for the part that works, test it, and look for the rest after that."
        }
        val start =
            if (open.isEmpty()) {
                (if (talk) "If the user asked a question, answer it now from what you have read. If they asked for a change: " else "") +
                    "Take the part you know enough about, first of all the one the task's tests check: make its edits in your next reply and test them."
            } else {
                "The task spells out ${open.take(MAX_NAMED).joinToString(", ")}, and that is not in the code yet. Write it in your next reply, together with the code that uses it, and test it."
            }
        return "You have looked around for $reading replies without changing a file. $start Read for the other parts when you get to them."
    }

    companion object {
        private const val MAX_NAMED = 3
        private const val EARLY_NOTE = 8
        private const val FIRST_NOTE = 12
        private const val NEXT_NOTE = 8
        private const val MAX_NOTES = 5
    }
}

/**
 * Reminds a model that looks up or edits one thing per reply that a reply can hold several calls. Every reply sends the
 * whole conversation again, so ten lookups in three replies are faster and cheaper than in ten.
 */
internal class BatchLayer(
    private val readOnly: Boolean = false,
) : CoreLayer {
    override val id = "batch"
    override val cost = LayerCost.FREE
    private var lookups = 0
    private var edits = 0
    private var notes = 0

    override suspend fun afterTurn(session: CoreSession): String {
        val only = session.turnResults.singleOrNull()
        lookups = if (only?.call?.name in CoreLoop.LOOKUPS) lookups + 1 else 0
        edits = if (only?.text?.startsWith("OK: edited") == true) edits + 1 else 0
        if (notes >= MAX_NOTES || session.advisedAtTurn == session.turns) return ""
        val note =
            when {
                lookups >= MIN_LOOKUPS ->
                    "Your last $lookups replies looked up one thing each. Name what the ${if (readOnly) "answer" else "next edit"} still needs and put those calls into one reply."
                edits >= MIN_EDITS -> "Your last $edits replies made one edit each. Put all changes you already know into one reply: one edit_file call per file, with every place of that file in edits."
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
    }
}

/**
 * Reminds the worker of the user's language when a line between its calls is English and [task] is not. The rule stands in
 * the system message, but now and then a model starts in English and then keeps to its own lines.
 */
internal class LanguageLayer(
    private val task: String,
) : CoreLayer {
    override val id = "language"
    override val cost = LayerCost.FREE
    private var left = if (isEnglish(task)) 0 else MAX_NOTES

    override suspend fun afterTurn(session: CoreSession): String {
        if (left == 0) return ""
        val said = session.messages.lastOrNull { it.optString("role") == "assistant" }?.opt("content") as? String ?: return ""
        if (!isEnglish(said)) return ""
        left--
        return if (TURKISH.containsMatchIn(task)) IN_TURKISH else IN_ENGLISH
    }

    companion object {
        /** A note holds for a line or two with a small model, and costs forty tokens. */
        private const val MAX_NOTES = 6
        private val TURKISH = Regex("[ğışĞİŞ]")
        private const val IN_ENGLISH = "What you just wrote is English. The user reads every line of yours, so write in the language of their message from now on, the finish summary too."

        // A model goes on in the language that it has just read.
        private const val IN_TURKISH = "Son yazdığın satır İngilizce. Kullanıcı Türkçe yazıyor ve her satırını okuyor. Bundan sonra araç çağrılarından önceki kısa notları ve bitiş özetini de Türkçe yaz."
        private const val MIN_WORDS = 3
        private const val ONE_IN = 6
        private val CODE = Regex("```.*?(```|$)|`[^`]*`|\\S*[/_.]\\S+", RegexOption.DOT_MATCHES_ALL)
        private val WORD = Regex("[\\p{L}']+")
        private val COMMON = "a all and are at be but can for from have i i'll i'm in is it let let's me my need no not now of on or so that the then there this to we will with you".split(" ").toSet()

        /** By the small words, which names and commands do not have. */
        fun isEnglish(text: String): Boolean {
            val words = WORD.findAll(CODE.replace(text, " ")).map { it.value.lowercase() }.toList()
            val small = words.count { it in COMMON }
            return small >= MIN_WORDS && small * ONE_IN >= words.size
        }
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
        // Code that builds stays, even with a failing test: it is further along than the saved state.
        val broken =
            affected.plans(toolbox.changedPaths()).mapNotNull { it.commandFor(emptyList()) }.any { command ->
                toolbox.runForHarness(command, session).check?.let { !it.passed && it.failures.any(::isCompileFailure) } == true
            }
        if (!broken) return
        val restored = toolbox.tree.restore(tree) ?: return
        toolbox.sync(session)
        host.emit(
            "core_checkpoint_restored",
            JSONObject().put("stop", stop.wire).put("files", restored.size).put("message", "Kod derlenmiyordu; son çalışan hale dönüldü (${restored.size} dosya)"),
        )
    }

    companion object {
        private val PLACE = Regex("""\.\w{1,4}:\d+""")

        /** A compiler names a place in a file. So does a Rust test that failed, but that one has been compiled. */
        private fun isCompileFailure(line: String): Boolean = PLACE.containsMatchIn(line) && " panicked at " !in line
    }
}
