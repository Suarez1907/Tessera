package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Commands that take long and build nothing: a crawler, a download, a server. The model gets what there is after
 * [patienceMs] and goes on with its work, and it is told when the command ends. Waiting for one such command took 15 of the
 * 17 minutes of a job, while there was enough else to do.
 *
 * `wait %1`, `kill %1` and a `&` at the end mean here what they mean in a shell, so the tool needs no more parameters.
 */
internal class LongCommands(
    private val runShell: (command: String, timeoutSec: Int, onOutput: (String) -> Unit) -> VpsLocalTools.CommandResult,
    private val redact: (String) -> String = { it },
    private val patienceMs: Long = PATIENCE_MS,
) {
    private inner class Running(
        val command: String,
        timeoutSec: Int,
    ) {
        private val startedNs = System.nanoTime()
        private val output = StringBuilder()
        private val ended = CountDownLatch(1)

        /** Open while something runs that the command did not put behind itself with `&`. */
        private val front = CountDownLatch(1)

        /** Null while it runs. */
        @Volatile var result: VpsLocalTools.CommandResult? = null
            private set

        /** The model knows its number from then on. */
        var number = 0

        /** The model was asked once what is to become of it. */
        var isAskedAbout = false

        @Volatile private var tookMs = 0L

        private val thread =
            Thread({
                val done =
                    try {
                        runShell(if (BEHIND.containsMatchIn(command)) WATCH + command else command, timeoutSec, ::hear).let { it.copy(output = it.output.replace(FRONT_IS_OVER, "")) }
                    } catch (_: InterruptedException) {
                        VpsLocalTools.CommandResult(KILLED, redact(sofar()))
                    } catch (e: Exception) {
                        VpsLocalTools.CommandResult(1, e.message ?: e.javaClass.simpleName)
                    }
                tookMs = elapsedMs()
                result = done
                ended.countDown()
                front.countDown()
            }, "long-command").apply {
                isDaemon = true
                start()
            }

        private fun elapsedMs() = (System.nanoTime() - startedNs) / 1_000_000

        private fun hear(text: String) =
            synchronized(output) {
                output.append(text)
                if (front.count > 0 && FRONT_IS_OVER in output) front.countDown()
                if (output.length > 2 * MAX_SOFAR) output.delete(0, output.length - MAX_SOFAR)
            }

        private fun sofar(): String = synchronized(output) { output.toString().replace(FRONT_IS_OVER, "") }

        /** False when more than [ms] go by. */
        fun awaitFront(ms: Long): Boolean = front.await(ms, TimeUnit.MILLISECONDS)

        fun awaitEnd(ms: Long): Boolean = ended.await(ms, TimeUnit.MILLISECONDS)

        fun kill() {
            thread.interrupt()
            ended.await(KILL_MS, TimeUnit.MILLISECONDS)
        }

        fun run(): CoreShell.Run {
            val end = result ?: return CoreShell.Run(STILL_RUNNING, stillRuns())
            return CoreShell.Run(end.exitCode, "exit=${end.exitCode} ${String.format(Locale.ROOT, "time=%.1fs", tookMs / 1_000.0)}\n${CoreShell.clip(end.output)}")
        }

        private fun stillRuns(): String {
            val shown = redact(sofar()).trimEnd().takeLast(SHOWN_CHARS)
            return "still running after ${elapsedMs() / 1_000} s as %$number. It goes on, and you are told by itself when it ends. Do now whatever does not need its result. " +
                "`wait %$number` only once nothing else is left to do; `kill %$number` ends it.\n" + if (shown.isBlank()) "No output yet." else "Output so far:\n$shown"
        }
    }

    /** Those that the model was given a number of, and has not seen the end of. */
    private val known = LinkedHashMap<Int, Running>()
    private var last = 0

    /** Runs [command], and returns before its end when that takes long. */
    fun run(
        command: String,
        timeoutSec: Int,
    ): CoreShell.Run {
        val running = Running(command, timeoutSec)
        try {
            if (known.values.count { it.result == null } >= MAX_RUNNING) {
                running.awaitEnd(timeoutSec * 1_000L + KILL_MS)
            } else if (running.awaitFront(patienceMs)) {
                running.awaitEnd(START_MS)
            }
        } catch (e: InterruptedException) {
            running.kill()
            throw e
        }
        if (running.result == null) {
            running.number = ++last
            known[last] = running
        }
        return running.run()
    }

    /** Does what `wait %1` and `kill %1` say. Null when [command] is something else. */
    fun control(
        command: String,
        timeoutSec: Int?,
        then: (String) -> CoreShell.Run,
    ): CoreShell.Run? {
        val (verb, number, rest) = CONTROL.matchEntire(command)?.destructured ?: return null
        if (verb == "kill" && number.isEmpty()) return null
        // A bare `wait` means all of them in a shell. The first one is enough to go on.
        val running = if (number.isEmpty()) known.values.firstOrNull() else known[number.toInt()]
        if (running == null) {
            val text = if (number.isEmpty()) "exit=0\nNo command runs." else "exit=0\n%$number does not run any more."
            return if (rest.isBlank()) CoreShell.Run(0, text) else then(rest)
        }
        if (verb == "kill") running.kill() else running.awaitEnd((timeoutSec ?: WAIT_SEC).coerceIn(1, CoreShell.MAX_TIMEOUT_SEC) * 1_000L)
        val run = running.run()
        if (running.result == null) return run
        known -= running.number
        if (rest.isBlank()) return run
        val next = then(rest)
        return next.copy(text = "%${running.number}: ${run.text}\n\n${next.text}")
    }

    /** What ended since the model looked last. */
    fun news(): List<String> {
        val over = known.values.filter { it.result != null }
        known -= over.map { it.number }.toSet()
        return over.map { "%${it.number} (`${it.command.lineSequence().first().take(COMMAND_CHARS)}`) has ended: ${it.run().text}" }
    }

    /** What still runs when the model wants to finish. Each command is named once. */
    fun open(): List<String> {
        val asked = known.values.filter { it.result == null && !it.isAskedAbout }
        asked.forEach { it.isAskedAbout = true }
        return asked.map { "%${it.number} (`${it.command.lineSequence().first().take(COMMAND_CHARS)}`) still runs. If the work needs what it does, run `wait %${it.number}`. If not, finish again, and it is ended." }
    }

    /** Ends everything that still runs. False when nothing did. */
    fun endAll(): Boolean {
        val open = known.values.filter { it.result == null }
        open.forEach { it.kill() }
        known.clear()
        return open.isNotEmpty()
    }

    companion object {
        const val STILL_RUNNING = -1
        const val PATIENCE_MS = 30_000L

        /** Enough to see that a server did not start. */
        private const val START_MS = 1_500L

        /** Stands for a `&` that puts a command behind, and not for `&&`, `2>&1` or `&>`. */
        private val BEHIND = Regex("""(?<![&|<>])&(?![&>])""")
        private const val FRONT_IS_OVER = "\n<only what runs behind is left>\n"

        /** The shell says when it is through, and lives as long as what it put behind. So that is known, heard and ended like any other command. */
        private val WATCH =
            """trap '__s=${'$'}?; printf "\n%s\n" "${FRONT_IS_OVER.trim()}"; for __j in ${'$'}(jobs -p); do wait "${'$'}__j"; __r=${'$'}?; [ "${'$'}__s" = 0 ] && [ "${'$'}__r" -lt 128 ] && __s=${'$'}__r; done; exit "${'$'}__s"' EXIT""" + "\n"
        private const val KILLED = 137
        private const val KILL_MS = 3_000L
        private const val WAIT_SEC = 300
        private const val MAX_RUNNING = 4
        private const val MAX_SOFAR = 16_000
        private const val SHOWN_CHARS = 3_000
        private const val COMMAND_CHARS = 100
        private val CONTROL = Regex("""(wait|kill)(?:\s+%(\d{1,6}))?(?:\s+\d?>&?[^\s;&|]+)*\s*(?:(?:;|&&|\n)\s*(.+))?""", RegexOption.DOT_MATCHES_ALL)
    }
}
