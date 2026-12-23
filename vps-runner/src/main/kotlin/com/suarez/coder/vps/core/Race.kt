package com.suarez.coder.vps.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select

/**
 * Several workers do the same job, each in a copy of the worktree, and the first good result counts. How long a model takes
 * differs a lot from one try to the next, and so does whether it gets there at all.
 *
 * Runner 1 is the main conversation, the one the user talks to. An answer it gives stands. Another runner can only win with
 * finished work that changed something and passed its last check.
 */
internal class Race(
    /** The runners by number. */
    private val runners: Map<Int, suspend () -> Lap>,
    /** Hears of every runner that is out: its number and why. */
    private val onOut: (Int, String) -> Unit = { _, _ -> },
    /** True for an error that ends the whole job and not just one runner. */
    private val endsJob: (Throwable) -> Boolean,
) {
    /** What a runner has to show. [red] is true when the last check on its final files failed. */
    class Lap(
        val outcome: CoreOutcome,
        val red: Boolean,
    )

    class Result(
        val winner: Int,
        val outcome: CoreOutcome,
    )

    private val onlyMain = CompletableDeferred<Unit>()

    /** From here on the main conversation runs alone, because the user has steered it. */
    fun leaveMainAlone() {
        onlyMain.complete(Unit)
    }

    /** Returns once there is a winner and nobody else is running any more. Without a winner the main conversation's end counts. */
    suspend fun run(): Result =
        coroutineScope {
            val running = runners.mapValues { (_, work) -> async { runCatching { work() } } }.toMutableMap()
            var end: kotlin.Result<Lap>? = null
            while (running.isNotEmpty()) {
                val (runner, lap) =
                    select {
                        running.forEach { (number, one) -> one.onAwait { number to it } }
                        if (running.size > 1 && MAIN in running) onlyMain.onAwait { NOBODY to null }
                    }
                if (lap == null) {
                    running.keys.filter { it != MAIN }.forEach { number ->
                        running.remove(number)?.cancelAndJoin()
                        onOut(number, "user_message")
                    }
                    continue
                }
                running -= runner
                lap.exceptionOrNull()?.let { if (endsJob(it)) throw it }
                val shown = lap.getOrNull()
                if (shown != null && wins(runner, shown)) {
                    running.values.forEach { it.cancelAndJoin() }
                    return@coroutineScope Result(runner, shown.outcome)
                }
                if (runner == MAIN) end = lap
                onOut(runner, shown?.let { if (it.red) "red" else it.outcome.stop.wire } ?: lap.exceptionOrNull()!!.javaClass.simpleName)
            }
            Result(MAIN, end!!.getOrThrow().outcome)
        }

    private fun wins(
        runner: Int,
        lap: Lap,
    ): Boolean =
        when (lap.outcome.stop) {
            CoreStop.ANSWERED -> runner == MAIN
            CoreStop.FINISHED -> !lap.red && (runner == MAIN || lap.outcome.changedFiles.isNotEmpty())
            else -> false
        }

    companion object {
        const val MAIN = 1
        const val MAX_RUNNERS = 3
        private const val NOBODY = 0
    }
}
