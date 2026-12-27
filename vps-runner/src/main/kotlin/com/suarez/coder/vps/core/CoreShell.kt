package com.suarez.coder.vps.core

import com.suarez.coder.vps.SharedTmp
import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.harness.SurgicalCompileErrorCard
import com.suarez.coder.vps.verify.JUnitFailureReader
import java.io.File
import java.util.Locale

/**
 * Runs shell commands and tells the model the truth about builds. The exit code in the header is the one of the build,
 * even when a pipe hid it, and a failed build always comes with its compile errors and failing tests, wherever they
 * were in the output.
 */
internal class CoreShell(
    private val worktreeRoot: File,
    private val tools: VpsLocalTools,
    private val hangWatch: TestHangWatch = TestHangWatch(worktreeRoot),
    patienceMs: Long = LongCommands.PATIENCE_MS,
) {
    /** Result of one command. [check] is set when the command built or tested something, and not when it could not even start. */
    data class Run(
        val exitCode: Int,
        val text: String,
        val check: Check? = null,
    )

    data class Check(
        val kind: BuildCommands.Kind,
        val passed: Boolean,
        val failures: List<String>,
        /** See [CheckRun.passedClasses]. */
        val passedClasses: Set<String> = emptySet(),
    )

    private var checkNumber = 0
    private val ownTmp = File(worktreeRoot.canonicalFile, TreeState.LOG_DIR).path

    /** Those that build nothing and took too long to wait for. */
    val long = LongCommands(tools::runRawShell, tools::redactSensitiveText, patienceMs)

    /** With [mayGoOn] a command that takes long and builds nothing goes on behind the answer. */
    fun run(
        rawCommand: String,
        timeoutSec: Int?,
        mayGoOn: Boolean = false,
    ): Run {
        if (mayGoOn) long.control(rawCommand.trim(), timeoutSec) { run(it, timeoutSec, mayGoOn = true) }?.let { return it }
        val asked = BuildCommands.withoutNoDaemon(BuildCommands.withoutSudo(rawCommand.trim()))
        val command = if (rerunsSingleTasks) BuildCommands.withNarrowRerun(asked) else asked
        if (command.isEmpty()) return Run(2, "ERROR: command must not be empty.")
        VpsLocalTools.shellBlockReason(command, mayChangePackages = VpsLocalTools.speaksOfPackages(tools.userWords))?.let { return Run(126, "exit=126\nBLOCKED: $it") }
        tools.pathBlockReason(command)?.let {
            val moved = SharedTmp.moved(command, ownTmp)
            if (moved != command && tools.pathBlockReason(moved) == null) {
                val run = run(moved, timeoutSec, mayGoOn)
                return run.copy(text = run.text + "\n[harness] /tmp is \$TMPDIR (${TreeState.LOG_DIR}) here.")
            }
            return Run(126, "exit=126\nBLOCKED: $it\nEvery command starts in the worktree root. Use paths relative to it, without a cd.")
        }

        val kind = BuildCommands.kindOfLine(command)
        if (kind == null && mayGoOn) return long.run(command, (timeoutSec ?: LONG_TIMEOUT_SEC).coerceIn(5, MAX_LONG_TIMEOUT_SEC))
        val limit = (timeoutSec ?: if (kind != null) CHECK_TIMEOUT_SEC else DEFAULT_TIMEOUT_SEC).coerceIn(5, MAX_TIMEOUT_SEC)
        if (kind == null) return runPlain(command, limit)
        val run = runCheck(command, limit, kind)
        return if (command == asked) run else run.copy(text = run.text + "\n[harness] Ran the named tasks again with --rerun. --rerun-tasks builds every module again.")
    }

    /** The option `--rerun` came with Gradle 7.6. */
    private val rerunsSingleTasks: Boolean by lazy {
        val wrapper = readLines(File(worktreeRoot, "gradle/wrapper/gradle-wrapper.properties")).firstOrNull { it.startsWith("distributionUrl") }.orEmpty()
        val (major, minor) = GRADLE_VERSION.find(wrapper)?.destructured ?: return@lazy false
        major.toInt() > 7 || (major.toInt() == 7 && minor.toInt() >= 6)
    }

    private fun runPlain(
        command: String,
        timeoutSec: Int,
    ): Run {
        val started = System.nanoTime()
        val raw = tools.runRawShell(command, timeoutSec)
        return Run(raw.exitCode, "exit=${raw.exitCode} ${duration(started)}\n${clip(raw.output)}")
    }

    private fun runCheck(
        command: String,
        timeoutSec: Int,
        kind: BuildCommands.Kind,
    ): Run {
        val number = ++checkNumber
        val logPath = "${TreeState.LOG_DIR}/check-$number.log"
        val log = scratch(logPath)
        val statusFile = scratch("${TreeState.LOG_DIR}/check-$number.status")
        val startedMs = System.currentTimeMillis()
        val started = System.nanoTime()
        val wrapped = "__TP='${statusFile.path}'\n" + BuildCommands.STATUS_PRELUDE + BuildCommands.withLog(command, log.path)
        val (raw, hang) = hangWatch.during { tools.runRawShell(wrapped, timeoutSec) }
        val took = duration(started)

        val statuses = readLines(statusFile).let(BuildCommands::parseStatuses).filter { BuildCommands.kindOf(it.command) != null }
        val logged = readLines(log).joinToString("\n")
        val full = if (logged.isEmpty()) raw.output + "\n" + redirectedOutput(command, startedMs) else logged + "\n" + raw.output
        val buildCode =
            when {
                raw.exitCode == TIMED_OUT -> TIMED_OUT
                statuses.isEmpty() || statuses.any { it.code == BuildCommands.UNKNOWN } -> raw.exitCode
                else -> statuses.firstOrNull { it.code != 0 }?.code ?: 0
            }
        val passed = buildCode == 0 && !BUILD_FAILED.containsMatchIn(full)
        val shownCode = if (passed || buildCode != 0) buildCode else 1
        val failures = if (passed) emptyList() else listOfNotNull(hang?.let(::failureOf)) + failuresOf(full, startedMs)
        val shown = BuildCommands.withoutNoise(raw.output)
        val suites = if (kind == BuildCommands.Kind.TEST) runCatching { JUnitFailureReader.suites(worktreeRoot, startedMs - 1_000L) }.getOrDefault(emptyList()) else emptyList()

        val text =
            buildString {
                append("exit=").append(shownCode).append(' ').append(took)
                if (shownCode == TIMED_OUT) append(" (stopped after ${timeoutSec}s; pass a larger timeout_sec, max $MAX_TIMEOUT_SEC, or run a narrower task)")
                if (!passed && raw.exitCode == 0) append(" (the build failed; the last command of the line returned 0)")
                if (passed && raw.exitCode != 0) append(" (the build passed; a later command of the line returned ${raw.exitCode})")
                append('\n').append(clip(shown))
                append(if (passed) testsRan(suites) + BuildCommands.upToDateNote(shown) else failureDetails(shown, failures, full, log))
            }
        statusFile.delete()
        if (log.isFile && log.length() == 0L) log.delete()
        if (!passed && couldNotRun(shownCode, statuses.firstOrNull { it.code != 0 }?.command ?: command, full)) return Run(shownCode, text + "\n[harness] $NOT_RUN_NOTE")
        val good = suites.filter { it.failed == 0 }.mapTo(HashSet()) { "${it.task} ${it.testClass.substringAfterLast('.')}" }
        return Run(shownCode, text, Check(kind, passed, failures.map { it.line }, good))
    }

    /** The tool is not on this machine, or there was no test to run. That says nothing about the code, so it is no failed check. */
    private fun couldNotRun(
        exitCode: Int,
        command: String,
        output: String,
    ): Boolean = exitCode == NOT_FOUND || exitCode == NOT_EXECUTABLE || (exitCode == PYTEST_FOUND_NO_TEST && "pytest" in command) || TOOL_MISSING.containsMatchIn(output)

    /** One thing that failed. [line] names it; [at] is where in the project it happened and shifts with every edit. */
    private data class Failure(
        val line: String,
        val at: List<String> = emptyList(),
    )

    private fun failureOf(hang: TestHangWatch.Hang): Failure =
        Failure("A test hung: it had been waiting for ${hang.idleSec} s without doing anything, so it was ended", hang.waitsAt)

    /** Says which tests ran, because a build that passed prints nothing about them and models go looking for proof. */
    private fun testsRan(suites: List<JUnitFailureReader.Suite>): String {
        if (suites.isEmpty()) return ""
        val names = suites.map { it.testClass.substringAfterLast('.') }.distinct()
        val more = if (names.size > MAX_NAMED_CLASSES) " and ${names.size - MAX_NAMED_CLASSES} more classes" else ""
        return "\n[harness] ${suites.sumOf { it.tests }} tests ran and passed: ${names.take(MAX_NAMED_CLASSES).joinToString(", ")}$more"
    }

    /** What failed, without repeating lines the model already sees. */
    private fun failureDetails(
        shown: String,
        failures: List<Failure>,
        full: String,
        log: File,
    ): String {
        if (failures.isEmpty() && !log.isFile) return ""
        val missing =
            failures.filterNot { (line, at) ->
                shown.contains(line.substringBefore(": ").substringAfterLast('.')) && shown.contains(line.substringAfter(": ").take(60)) && at.all { it in shown }
            }
        return buildString {
            if (missing.isNotEmpty()) {
                append("\n[harness] What failed:\n")
                append(missing.joinToString("\n") { "- ${it.line}" + if (it.at.isEmpty()) "" else " (at ${it.at.joinToString(", ")})" })
            }
            if (failures.isNotEmpty()) {
                SurgicalCompileErrorCard.build(full, worktreeRoot, CARD_ON)?.let { append("\n[harness] ").append(it.trim()) }
                if (log.isFile) append("\n[harness] Full output: ").append(TreeState.LOG_DIR).append('/').append(log.name)
            }
        }
    }

    /** Failing tests from the JUnit reports of this run, then compiler errors from the output. */
    private fun failuresOf(
        output: String,
        startedMs: Long,
    ): List<Failure> {
        val rootPrefix = worktreeRoot.canonicalFile.path + "/"
        val tests =
            runCatching { JUnitFailureReader.read(worktreeRoot, startedMs - 1_000L) }
                .getOrDefault(emptyList())
                .map { Failure("${it.testClass}.${it.test}: ${it.message}", it.frames) }
        val compile =
            output.replace(RUST_ERROR, "$2: $1").lineSequence()
                .map { it.trim() }
                .filter { line -> COMPILE_ERROR.containsMatchIn(line) }
                .map { Failure(it.replace("file://", "").replace(rootPrefix, "").removePrefix("e: ").take(300)) }
                .distinct()
                .take(MAX_COMPILE_ERRORS)
                .toList()
        if (tests.isNotEmpty() || compile.isNotEmpty()) return compile + tests
        val generic = output.lineSequence().map { it.trim().replace(RUST_THREAD, "$1") }.filter { GENERIC_FAILURE.containsMatchIn(it) }.distinct().take(6).map { Failure(it.take(300)) }.toList()
        if (generic.isNotEmpty()) return generic
        // Gradle's own reason, e.g. a wrong task name or no matching test.
        val lines = output.lines()
        val why = lines.indexOfFirst { it.startsWith("* What went wrong:") }
        return if (why < 0) emptyList() else lines.drop(why + 1).takeWhile { it.isNotBlank() }.take(3).map { Failure(it.trim().take(300)) }
    }

    /** The text of a build whose output went to a file (`./gradlew test > out.log 2>&1`). */
    private fun redirectedOutput(
        command: String,
        startedMs: Long,
    ): String =
        BuildCommands.checksIn(command).mapNotNull { REDIRECT.find(it.text)?.groupValues?.get(1)?.trim('"', '\'') }
            .filter { it != "/dev/null" }
            .map { path -> path.replace("\$TMPDIR", TreeState.LOG_DIR).let { if (File(it).isAbsolute) File(it) else File(worktreeRoot, it) } }
            .filter { it.isFile && it.lastModified() >= startedMs - 1_000L && it.canonicalPath.startsWith(worktreeRoot.canonicalPath) }
            .joinToString("\n") { readLines(it).joinToString("\n") }

    private fun scratch(relative: String): File = File(worktreeRoot.canonicalFile, relative).apply { parentFile.mkdirs() }

    private fun readLines(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return runCatching { tools.redactSensitiveText(file.readText().takeLast(MAX_LOG_CHARS)).lines() }.getOrDefault(emptyList())
    }

    companion object {
        /**
         * For everything that is no build. Of 1,006 commands only two scripts of a model's own ran longer, and both tried out every
         * combination of something: 349 seconds in one job, 300 in the other.
         */
        const val DEFAULT_TIMEOUT_SEC = 120
        const val CHECK_TIMEOUT_SEC = 600

        /** Nobody waits for them, so they may take their time. */
        const val LONG_TIMEOUT_SEC = 900
        const val MAX_LONG_TIMEOUT_SEC = 1_800
        const val MAX_TIMEOUT_SEC = 900
        private const val TIMED_OUT = 124
        private const val NOT_EXECUTABLE = 126
        private const val NOT_FOUND = 127
        private const val PYTEST_FOUND_NO_TEST = 5
        private val TOOL_MISSING =
            Regex("""(?m)^\S*python[\d.]*: No module named pytest$|^error: .* is not installed for the (?:custom )?toolchain|^error: no such command: |^error: rustup could not choose a version""")
        private const val NOT_RUN_NOTE = "Nothing was tested: this machine has no such tool, or there was no test to run. That says nothing about the code."
        private const val HEAD_CHARS = 5_000
        private const val TAIL_CHARS = 11_000
        private const val MAX_LOG_CHARS = 2_000_000
        private const val MAX_COMPILE_ERRORS = 8
        private const val MAX_NAMED_CLASSES = 8
        private val CARD_ON = mapOf(SurgicalCompileErrorCard.ENV_FLAG to "on")
        private val GRADLE_VERSION = Regex("""/gradle-(\d+)\.(\d+)""")

        private val BUILD_FAILED = Regex("""(?m)^(?:BUILD FAILED\b|FAILURE: Build (?:failed|completed with))""")

        /** Compiler errors of Kotlin, Java, Rust and TypeScript with a file and a line. */
        private val COMPILE_ERROR =
            Regex("""^e: \S|^\S+\.(?:java|kts?|rs):\d+:(?:\d+:)? error\b|^error\[E\d+]|^\S+\.tsx?[:(]\d+.*\berror TS\d+|^\S+\.go:\d+:\d+: """)

        /** rustc names the place of an error one line below it. */
        private val RUST_ERROR = Regex("""(?m)^(error(?:\[E\d+])?: .+)\n\s*--> (\S+:\d+:\d+)$""")

        /** Newer versions of Rust print the number of the thread, which is another one in every run. */
        private val RUST_THREAD = Regex("""^(thread '.*') \(\d+\)(?= panicked)""")
        private val GENERIC_FAILURE = Regex("""^FAILED\b|^E\s{2,}\S|\bFAILED$|^\s*●\s|^--- FAIL|^test .* FAILED$|^thread '.*' panicked|^\S*Error: |^error: """)
        private val REDIRECT = Regex("""(?<![0-9&])(?:&|1)?>{1,2}\s*([^\s&|;<>]+)""")

        /** Keeps the start and, because errors come last, more of the end. */
        fun clip(output: String): String {
            val text = output.trimEnd()
            if (text.length <= HEAD_CHARS + TAIL_CHARS) return text
            val head = text.take(HEAD_CHARS).substringBeforeLast('\n')
            val tail = text.takeLast(TAIL_CHARS).substringAfter('\n')
            return "$head\n... [${text.length - head.length - tail.length} chars left out here] ...\n$tail"
        }

        private fun duration(startedNs: Long): String = String.format(Locale.ROOT, "time=%.1fs", (System.nanoTime() - startedNs) / 1_000_000_000.0)
    }
}
