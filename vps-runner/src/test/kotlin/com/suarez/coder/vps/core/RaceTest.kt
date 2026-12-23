package com.suarez.coder.vps.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RaceTest {
    private val out = ArrayList<String>()
    private val stopped = ArrayList<Int>()

    private fun lap(
        stop: CoreStop = CoreStop.FINISHED,
        by: String = "",
        changed: List<String> = listOf("A.kt"),
        red: Boolean = false,
    ) = Race.Lap(CoreOutcome(stop, by, 1, 1, changed, 0.0, !red), red)

    /** Runs until it is stopped. */
    private fun slow(number: Int): suspend () -> Race.Lap =
        {
            try {
                awaitCancellation()
            } finally {
                stopped += number
            }
        }

    private fun race(vararg runners: Pair<Int, suspend () -> Race.Lap>) = Race(mapOf(*runners), { number, why -> out += "$number $why" }) { it is IllegalStateException }

    @Test
    fun theFirstGoodResultWinsAndTheOthersAreStopped() =
        runBlocking {
            val result = race(1 to slow(1), 2 to { lap(by = "two") }, 3 to slow(3)).run()

            assertEquals(2, result.winner)
            assertEquals("two", result.outcome.summary)
            assertEquals(listOf(1, 3), stopped.sorted())
        }

    @Test
    fun onlyFinishedAndCheckedWorkWinsAgainstTheMainConversation() =
        runBlocking {
            val main = CompletableDeferred<Unit>()
            val race =
                Race(
                    mapOf(
                        1 to { main.await(); lap(CoreStop.ANSWERED, "Which of the two do you mean?", changed = emptyList()) },
                        2 to { lap(red = true) },
                        3 to { lap(CoreStop.ANSWERED, changed = emptyList()) },
                    ),
                    { number, why -> out += "$number $why"; if (out.size == 2) main.complete(Unit) },
                ) { false }

            val result = race.run()

            assertEquals(1, result.winner)
            assertEquals("Which of the two do you mean?", result.outcome.summary)
            assertEquals(listOf("2 red", "3 answered"), out.sorted())
        }

    @Test
    fun aMainConversationThatGotStuckIsSavedByAnother() =
        runBlocking {
            val stuck = CompletableDeferred<Unit>()
            val race =
                Race(
                    mapOf(1 to { lap(CoreStop.TURNS) }, 2 to { stuck.await(); lap(by = "two") }),
                    { number, why -> out += "$number $why"; stuck.complete(Unit) },
                ) { false }

            assertEquals(2, race.run().winner)
            assertEquals(listOf("1 max_turns"), out)
        }

    @Test
    fun withoutAWinnerTheMainConversationsEndCounts() =
        runBlocking {
            assertEquals(CoreStop.TURNS, race(1 to { lap(CoreStop.TURNS) }, 2 to { throw IOException("HTTP 503") }).run().outcome.stop)
            assertTrue(out.toString(), "2 IOException" in out)
            val error = runCatching { race(1 to { throw IOException("HTTP 401") }, 2 to { lap(CoreStop.EMPTY) }).run() }.exceptionOrNull()
            assertEquals("HTTP 401", error?.message)
        }

    @Test
    fun aJobThatIsStoppedStopsEveryone() =
        runBlocking {
            val error = runCatching { race(1 to slow(1), 2 to { error("the budget is spent") }, 3 to slow(3)).run() }.exceptionOrNull()

            assertEquals("the budget is spent", error?.message)
            assertEquals(listOf(1, 3), stopped.sorted())
        }

    @Test
    fun whenTheUserSpeaksOnlyTheMainConversationGoesOn() =
        runBlocking {
            lateinit var race: Race
            val alone = CompletableDeferred<Unit>()
            race =
                Race(
                    mapOf(1 to { race.leaveMainAlone(); alone.await(); lap(by = "one") }, 2 to slow(2), 3 to slow(3)),
                    { number, why -> out += "$number $why"; if (out.size == 2) alone.complete(Unit) },
                ) { false }

            val result = race.run()

            assertEquals("one", result.outcome.summary)
            assertEquals(listOf(2, 3), stopped.sorted())
            assertEquals(listOf("2 user_message", "3 user_message"), out.sorted())
        }
}
