package com.suarez.coder.vps.core

import com.suarez.coder.vps.verify.JUnitFailureReader
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Ends a test that hangs. Gradle prints nothing while a test runs, so a deadlock looks like slow work until the command's
 * time limit stops it, up to 15 minutes later and without a hint. This looks at the test processes that belong to the
 * worktree: one that has used no processor time for two minutes waits for something that will not come. Its stack is read
 * and the process is ended. Gradle then reports the failure, and the model learns which line waits.
 *
 * It reads `/proc`, so it works on Linux only. Elsewhere, and whenever something here fails, the time limit does the job.
 */
internal class TestHangWatch(
    private val root: File,
    private val idleLimitMs: Long = 120_000L,
    private val pollMs: Long = 5_000L,
    private val workerClass: String = "GradleWorkerMain",
) {
    /** [waitsAt] are the project's own lines on the stack of the waiting test, innermost first. */
    data class Hang(
        val idleSec: Long,
        val waitsAt: List<String>,
    )

    private class Worker(
        var ticks: Long,
        var busyAt: Long,
    )

    private var hang: Hang? = null

    /** Runs [command] and watches the tests it starts. */
    fun <T> during(command: () -> T): Pair<T, Hang?> {
        if (!PROC.isDirectory) return command() to null
        val watcher = Thread(::watch, "test-hang-watch").apply { isDaemon = true }
        watcher.start()
        val result =
            try {
                command()
            } finally {
                watcher.interrupt()
                watcher.join(JOIN_MS)
            }
        return result to hang
    }

    private fun watch() {
        val workers = HashMap<Long, Worker>()
        try {
            while (hang == null) {
                Thread.sleep(pollMs)
                val now = System.nanoTime() / 1_000_000
                val alive = testProcesses()
                workers.keys.retainAll(alive.toSet())
                for (pid in alive) {
                    val ticks = ticksOf(pid) ?: continue
                    val worker = workers.getOrPut(pid) { Worker(ticks, now) }
                    // An idle JVM still uses a tick now and then.
                    if (ticks - worker.ticks > pollMs * BUSY_TICKS_PER_SEC / 1_000) worker.busyAt = now
                    worker.ticks = ticks
                    if (now - worker.busyAt < idleLimitMs) continue
                    hang = Hang((now - worker.busyAt) / 1_000, waitingLines(pid))
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                    return
                }
            }
        } catch (_: InterruptedException) {
            // The command is done.
        } catch (_: Exception) {
            // Without a look at the processes the time limit still ends the command.
        }
    }

    /** Test processes that run in this worktree, so those of another job on the machine are never touched. */
    private fun testProcesses(): List<Long> {
        val prefix = root.canonicalPath + File.separator
        return PROC.list().orEmpty().mapNotNull { it.toLongOrNull() }.filter { pid ->
            runCatching {
                File(PROC, "$pid/cmdline").readText().contains(workerClass) && (File(PROC, "$pid/cwd").canonicalPath + File.separator).startsWith(prefix)
            }.getOrDefault(false)
        }
    }

    /** Processor time used so far, in hundredths of a second. */
    private fun ticksOf(pid: Long): Long? =
        runCatching {
            // The command name stands in parentheses and may hold spaces.
            val fields = File(PROC, "$pid/stat").readText().substringAfterLast(')').trim().split(' ')
            fields[USER_TIME].toLong() + fields[SYSTEM_TIME].toLong()
        }.getOrNull()

    private fun waitingLines(pid: Long): List<String> {
        val stack = threadDump(pid).split("\n\n")
        // The thread that runs the test comes first; code it started elsewhere may be what really waits.
        return stack.sortedByDescending { it.startsWith("\"Test worker\"") || it.startsWith("\"main\"") }.flatMap { JUnitFailureReader.projectFrames(it) }.distinct().take(MAX_LINES)
    }

    private fun threadDump(pid: Long): String =
        runCatching {
            val own = File(System.getProperty("java.home"), "bin/jstack")
            val process = ProcessBuilder(if (own.canExecute()) own.path else "jstack", "$pid").redirectErrorStream(true).start()
            process.outputStream.close()
            val reader = process.inputStream.bufferedReader()
            val text = StringBuilder()
            val pump = Thread { runCatching { reader.forEachLine { text.append(it).append('\n') } } }.apply { isDaemon = true }
            pump.start()
            if (!process.waitFor(DUMP_SEC, TimeUnit.SECONDS)) process.destroyForcibly()
            pump.join(JOIN_MS)
            text.toString()
        }.getOrDefault("")

    companion object {
        private val PROC = File("/proc")
        private const val BUSY_TICKS_PER_SEC = 2L

        /** Positions in `/proc/<pid>/stat` after the command name. */
        private const val USER_TIME = 11
        private const val SYSTEM_TIME = 12
        private const val DUMP_SEC = 10L
        private const val JOIN_MS = 2_000L
        private const val MAX_LINES = 6
    }
}
