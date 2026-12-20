package com.suarez.coder.vps

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * E10: a best-effort Gradle compile started as soon as the job worktree is ready, so the first real `run_gradle`
 * finds warm Kotlin caches instead of paying the cold compile. It runs in its own process on a daemon thread and
 * never reports a failure. [cancel] kills it when the job ends; [awaitFinished] lets a real Gradle run wait for it,
 * so two builds never run at once in the same worktree.
 */
internal class GradlePrewarm(
    command: List<String>,
    workdir: File,
    private val timeoutMs: Long = PREWARM_TIMEOUT_MS,
    private val startProcess: (List<String>, File) -> Process = VpsLocalTools.Companion::startGradlePrewarmProcess,
) {
    @Volatile private var process: Process? = null

    @Volatile private var cancelled = false

    private val thread =
        Thread({ runCatching { compile(command, workdir) } }, "gradle-prewarm").apply { isDaemon = true }

    init {
        thread.start()
    }

    private fun compile(
        command: List<String>,
        workdir: File,
    ) {
        val started = startProcess(command, workdir)
        process = started
        // cancel() may have run before [process] was published: honour it here.
        if (cancelled) {
            started.destroyForcibly()
            return
        }
        if (!started.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) started.destroyForcibly()
    }

    /** Kills the compile if it is still running. Safe to call more than once and from any thread. */
    fun cancel() {
        cancelled = true
        process?.destroyForcibly()
    }

    /** Blocks until the compile finished, timed out or was cancelled. Never throws. */
    fun awaitFinished() {
        try {
            thread.join()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val PREWARM_TIMEOUT_MS = 8 * 60_000L
    }
}
