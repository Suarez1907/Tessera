package com.suarez.coder.vps.core

import com.suarez.coder.vps.harness.HarnessFlagOverrides
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchitectLayerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy {
        CoreTestRepo(tmp.newFolder("wt").canonicalFile).apply {
            write("a.txt", "one\n")
            commit()
        }
    }
    private val host = ScriptedHost().apply { answer = CoreReply("Change a.txt first.", JSONObject(), costUsd = 0.05) }

    private fun layer(
        limits: CoreLimits = CoreLimits(),
        isQuestion: Boolean = false,
    ) = ArchitectLayer(host, repo.toolbox, limits, { "DIFF OF $it" }, isQuestion)

    /** One reply of the worker: [calls] with what they gave back. */
    private suspend fun turn(
        layer: ArchitectLayer,
        session: CoreSession,
        vararg calls: Pair<CoreToolCall, String>,
    ): String {
        session.turns++
        session.messages += ScriptedHost.reply(*calls.map { it.first }.toTypedArray())().rawMessage
        session.turnResults = calls.map { CoreToolResult(it.first, it.second) }
        val note = layer.afterTurn(session)
        calls.forEach { (call, text) -> session.messages += JSONObject().put("role", "tool").put("tool_call_id", call.id).put("name", call.name).put("content", text) }
        return note
    }

    private fun read(name: String) = ScriptedHost.call("read_file", "path" to name) to "FILE $name\n1|text of $name"

    private fun CoreSession.failedCheck(failure: String) {
        repo.call(this, "write_file", "path" to "a.txt", "content" to "try ${work.editSeq}\n")
        work.recordCheck(CheckRun("./gradlew test", BuildCommands.Kind.TEST, passed = false, editSeq = work.editSeq, failures = listOf(failure)))
    }

    @Test
    fun aWorkerThatIsStillReadingGetsOnePlanFromWhatItHasRead() =
        runBlocking {
            val layer = layer()
            val session = CoreSession("sys", "Make it two", "The names are in a.txt")
            for (n in 1..5) assertEquals("", turn(layer, session, read("f$n.kt")))
            assertEquals(0, host.questions.size)

            val note = turn(layer, session, read("f6.kt"), ScriptedHost.call("read_file", "path" to "gone.kt") to "ERROR: gone.kt does not exist.")
            assertTrue(note, note.contains("Change a.txt first."))
            val brief = host.questions.single()
            assertTrue(brief, brief.contains("Make it two\n\nThe names are in a.txt"))
            assertTrue(brief, brief.indexOf("text of f1.kt") in 1 until brief.indexOf("text of f6.kt"))
            assertFalse(brief, brief.contains("gone.kt"))
            assertEquals(0.05, session.costUsd, 1e-9)
            assertEquals("plan", host.events.last { it.first == "core_architect" }.second.getString("purpose"))

            for (n in 7..20) assertEquals("one plan is enough", "", turn(layer, session, read("f$n.kt")))
        }

    @Test
    fun aJobThatStartsAtOnceNeverAsks() =
        runBlocking {
            val layer = layer()
            val session = repo.session()
            turn(layer, session, read("a.txt"))
            repo.call(session, "write_file", "path" to "a.txt", "content" to "two\n")
            for (n in 1..20) assertEquals("", turn(layer, session, read("f$n.kt")))
            assertEquals(0, host.questions.size)
        }

    @Test
    fun aFailureThatOutlivesTwoEditsIsAskedAboutTwiceAtMost() =
        runBlocking {
            val layer = layer()
            val session = repo.session()
            val shell = ScriptedHost.call("run_shell", "command" to "./gradlew test") to "exit=1\nexpected 2 but was 1"
            session.failedCheck("PriceTest > two")
            assertEquals("", turn(layer, session, shell))
            session.failedCheck("PriceTest > two")
            assertTrue(turn(layer, session, shell).contains("Change a.txt first."))
            val brief = host.questions.single()
            for (part in listOf("DIFF OF [a.txt]", "PriceTest > two", "expected 2 but was 1")) assertTrue(brief, brief.contains(part))

            session.failedCheck("PriceTest > two")
            assertEquals("one failure after the advice is not yet a dead end", "", turn(layer, session, shell))
            // Four checks in a row that fail in different ways count as well.
            for (n in 1..2) session.failedCheck("other $n").also { assertEquals("", turn(layer, session, shell)) }
            session.failedCheck("other 3")
            assertTrue(turn(layer, session, shell).isNotEmpty())
            for (n in 1..8) session.failedCheck("PriceTest > two").also { assertEquals("", turn(layer, session, shell)) }
            assertEquals(2, host.questions.size)
        }

    @Test
    fun withoutAnAnswerTheWorkerGoesOnAlone() =
        runBlocking {
            host.answer = null
            val layer = layer()
            val session = repo.session()
            for (n in 1..8) assertEquals("", turn(layer, session, read("f$n.kt")))
            assertEquals(1, host.questions.size)
        }

    @Test
    fun aQuestionOrAnAlmostSpentBudgetNeedsNoArchitect() =
        runBlocking {
            for (layer in listOf(layer(isQuestion = true), layer(CoreLimits(maxBudgetUsd = 1.0)))) {
                val session = repo.session().apply { costUsd = 0.7 }
                for (n in 1..8) assertEquals("", turn(layer, session, read("f$n.kt")))
            }
            assertEquals(0, host.questions.size)
        }

    @Test
    fun itIsOnOnlyForACheapWorkerWithAModelBesideIt() {
        fun isOn(
            cheapWorker: Boolean,
            vararg flags: Pair<String, Boolean>,
        ): Boolean {
            val switches = LayerSwitches(HarnessFlagOverrides(flags.toMap()), { null }, cheapWorker)
            return layer().let { switches.isOn(it.id, it.cost, it.onByDefault) }
        }
        assertFalse(isOn(cheapWorker = true))
        assertTrue("a model can plan for itself when asked to", isOn(cheapWorker = true, "TESSERA_CORE_ARCHITECT" to true))
        host.architect = "smart-1"
        assertTrue(isOn(cheapWorker = true))
        assertFalse(isOn(cheapWorker = false))
        assertFalse(isOn(cheapWorker = true, "TESSERA_CORE_ARCHITECT" to false))
    }
}
