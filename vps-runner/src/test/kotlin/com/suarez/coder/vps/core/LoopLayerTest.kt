package com.suarez.coder.vps.core

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LoopLayerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val host = ScriptedHost()
    private val layer = LoopLayer(host)
    private val session = CoreSession("system", "task")

    /** One turn as the loop plays it: the reply, the layer, then the tool result in the conversation. */
    private suspend fun turn(
        command: String,
        result: String,
        tool: String = "run_shell",
    ): String {
        layer.beforeCall(session)
        session.turns++
        val call = CoreToolCall("c${session.turns}", tool, JSONObject().put("command", command))
        session.messages += JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(JSONObject().put("id", call.id)))
        session.turnResults = listOf(CoreToolResult(call, result))
        val note = layer.afterTurn(session)
        session.messages += JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result)
        return note
    }

    private fun lines(range: IntRange) = "exit=0 time=0.1s\n" + range.joinToString("\n") { "src/A.kt:$it:val line$it = $it" }

    private fun roles() = session.messages.map { it.getString("role") }

    @Test
    fun aSearchThatBringsNothingNewIsPointedOutOnce() =
        runBlocking {
            assertEquals("", turn("grep -n val src/A.kt", lines(1..20)))
            // The same lines come back, whatever the command looks like and whichever tool shows them.
            val notes = (1..6).map { turn("grep -n val src/A.kt | head -$it; echo PART$it", lines(1..it) + "\nPART$it") }
            assertEquals(listOf(false, false, false, true, false, false), notes.map { it.isNotEmpty() })
            assertTrue(notes[3], notes[3].contains("almost nothing you had not already seen") && notes[3].contains("make the first edit"))
        }

    @Test
    fun turnsThatTeachOrChangeSomethingAreLeftAlone() =
        runBlocking {
            assertTrue((1..12).all { turn("sed -n ${it}0,${it}9p src/A.kt", lines(it * 10..it * 10 + 9)).isEmpty() })
            turn("grep -n val src/A.kt", lines(10..19))
            // An edit starts the count again, also when its own answer says nothing new.
            val notes =
                (1..8).map {
                    if (it % 3 == 0) session.work.recordEdit("src/A.kt", "tree$it")
                    turn("grep -n val src/A.kt", lines(10..19))
                }
            assertTrue(notes.all { it.isEmpty() })
            assertEquals(0, host.events.size)
        }

    @Test
    fun aLoopThatGoesOnIsCutFromTheEnd() =
        runBlocking {
            turn("grep -n val src/A.kt", lines(1..20))
            val before = session.messages.map { it.toString() }
            session.contextTokens = 9_000
            session.countedMessages = session.messages.size
            repeat(3) { turn("grep -n val src/A.kt; echo PART$it", lines(1..20)) }
            session.addUserMessage("Please keep the tests small.")
            repeat(5) { turn("grep -rn val src; echo PART$it", lines(1..20)) }
            layer.beforeCall(session)

            assertEquals("the beginning keeps its bytes", before, session.messages.take(before.size).map { it.toString() })
            assertEquals(listOf("user", "user"), roles().drop(before.size))
            assertEquals("Please keep the tests small.", session.messages[before.size].getString("content"))
            val note = session.messages.last().getString("content")
            assertTrue(note, note.contains("- run_shell: grep -n val src/A.kt; echo PART0"))
            assertTrue(note, note.contains("- run_shell: grep -rn val src; echo PART0"))
            assertEquals("the size is counted again from the messages", 0L, session.contextTokens)
            assertEquals(listOf("core_rewind"), host.events.map { it.first })

            // The count starts again, and what was seen stays seen.
            val notes = (1..4).map { turn("grep -n val src/A.kt", lines(1..20)) }
            assertEquals(listOf(false, false, false, true), notes.map { it.isNotEmpty() })
        }

    /** Seen with a real model: seven replies with the same three calls, each of them with 9,000 tokens of results. */
    @Test
    fun aModelThatMakesTheSameCallsOverAndOverIsTakenOutOfItEarly() =
        runBlocking {
            turn("same", lines(1..20), tool = "read_file")
            val before = session.messages.size
            repeat(3) { turn("same", CoreLoop.SAME_AGAIN, tool = "read_file") }
            layer.beforeCall(session)
            assertEquals(1, host.events.count { it.first == "core_rewind" })
            assertEquals(before + 1, session.messages.size)
            // Waiting for a command that runs elsewhere looks the same, and is right.
            repeat(4) { turn("", "still running", tool = "run_on_colab") }
            layer.beforeCall(session)
            assertEquals(1, host.events.count { it.first == "core_rewind" })
        }

    @Test
    fun inAChatTheAdviceKnowsThatItMayBeAQuestion() =
        runBlocking {
            val inChat = LoopLayer(host, talk = true)
            session.turnResults = listOf(CoreToolResult(CoreToolCall("c", "read_file", JSONObject()), CoreLoop.SAME_AGAIN))
            val note = (1..4).map { inChat.afterTurn(session) }.last()
            assertTrue(note, "answer it now" in note && "another example" !in note)
            assertEquals(1, session.standstills)
            session.work.siteLooks = 1
            val ofASite = LoopLayer(host, talk = true).let { layer -> (1..4).map { layer.afterTurn(session) }.last() }
            assertTrue(ofASite, "open another example" in ofASite && "answer it now" in ofASite)
        }

    @Test
    fun afterAShorteningOldLinesAreNewAgain() =
        runBlocking {
            turn("cat src/A.kt", lines(1..20))
            repeat(3) { turn("cat src/A.kt", lines(1..20)) }
            session.compactions++
            assertEquals("", turn("cat src/A.kt", lines(1..20)))
            assertTrue((1..3).all { turn("cat src/A.kt", lines(1..20)).isEmpty() })
        }

    @Test
    fun theAdviceFitsWhatTheModelIsStuckOn() =
        runBlocking {
            val failed = (1..4).map { turn("", "ERROR: src/A.kt not changed: old_string is not in the file", tool = "edit_file") }
            assertTrue(failed.last(), failed.last().contains("copy two or three of them exactly"))
            session.work.recordEdit("src/A.kt", "tree")
            turn("sed -n 1,20p src/A.kt", lines(1..20))
            session.work.recordCheck(CheckRun("./gradlew test", BuildCommands.Kind.TEST, true, session.work.editSeq, emptyList()))
            val tested = (1..4).map { turn("./gradlew test", "exit=0 time=9s\nBUILD SUCCESSFUL in 9s") }
            assertTrue(tested.last(), tested.last().contains("call finish"))
        }

    @Test
    fun theLoopSendsAShorterConversationAndGoesOn() =
        runBlocking {
            val repo = CoreTestRepo(tmp.newFolder("wt").canonicalFile)
            repo.write("src/A.kt", (1..30).joinToString("\n") { "val line$it = $it" })
            repo.commit()
            val look = (1..9).map { n -> ScriptedHost.reply(ScriptedHost.call("run_shell", "command" to "grep -n val src/A.kt | cat; echo PART$n")) }
            val end = ScriptedHost.reply(ScriptedHost.call("finish", "summary" to "ok"))
            val scripted = ScriptedHost(*(look + end).toTypedArray())
            val looped = repo.session()
            val outcome = CoreLoop(repo.toolbox, listOf(LoopLayer(scripted)), CoreLimits(maxTurns = 20, maxBudgetUsd = 0.0), scripted).run(looped)
            assertEquals(CoreStop.FINISHED, outcome.stop)
            // system, task and the first look with its result stay; the eight that repeated it became one message.
            assertEquals(listOf(2, 4, 6, 8, 10, 12, 14, 16, 18, 5), scripted.requests.map { it.size })
            assertEquals(scripted.requests[1], scripted.requests[9].take(4))
            assertTrue(scripted.requests[5].last().contains("[harness] Your last 4 replies"))
            assertFalse(scripted.requests[9].last().contains("PART1;"))
            assertEquals(1, scripted.events.count { it.first == "core_rewind" })
        }
}
