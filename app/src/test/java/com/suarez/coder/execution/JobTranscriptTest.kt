package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.WorkStep
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobTranscriptTest {
    private val chat = arrayListOf<ChatMessage>(ChatMessage.User("listeye süzme ekle"))
    private val transcript = JobTranscript(chat)

    private fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply { fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }

    private fun call(
        step: Int,
        tool: String,
        target: String,
    ) = transcript.take("tool_call", json("step" to step, "tool" to tool, "target" to target, "message" to "[1] $tool"))

    private fun result(
        step: Int,
        tool: String,
        target: String,
        vararg more: Pair<String, Any?>,
    ) = transcript.take("tool_result", json("step" to step, "tool" to tool, "target" to target, "message" to "tool_result", *more), "job-1")

    private fun end(vararg fields: Pair<String, Any?>): PersistentVpsRunnerClient.JobEvent {
        val data = json("message" to "Teslimat tamamlandı", "terminal" to true, *fields)
        return PersistentVpsRunnerClient.JobEvent(id = "9", type = "completed", data = data.toString(), json = data)
    }

    private fun steps() = chat.mapNotNull { (it as? ChatMessage.Notice)?.step }

    private fun details() = chat.mapNotNull { it as? ChatMessage.Notice }.map { it.detail }

    private val pr = "https://github.com/o/r/pull/2"
    private val delivered =
        arrayOf<Pair<String, Any?>>(
            "prUrl" to pr,
            "branch" to "feat/x",
            "files" to JSONArray().put(json("path" to "a.py", "added" to 7, "removed" to 1)),
            "checks" to JSONArray().put(json("command" to "pytest -q", "passed" to true)),
        )

    @Test
    fun everyStepIsOneRowThatEndsWithItsResult() {
        assertTrue(call(1, "read_file", "a.py"))
        assertTrue(call(2, "run_shell", "pytest -q"))
        assertEquals(listOf(WorkStep.State.RUNNING, WorkStep.State.RUNNING), steps().map { it.state })

        // The second of two parallel calls may be done first.
        assertTrue(result(2, "run_shell", "pytest -q", "exitCode" to 1, "failed" to true, "durationMs" to 900, "preview" to "collecting", "tail" to "1 failed"))
        assertTrue(result(1, "read_file", "a.py", "preview" to "1|import json"))
        call(3, "edit_file", "a.py")
        result(3, "edit_file", "a.py", "added" to 2, "removed" to 1, "diff" to "@@ -1 +1 @@\n-x\n+y", "preview" to "OK: edited a.py at line 1.")

        assertEquals(
            listOf("Okuma: a.py", "Komut: pytest -q · başarısız", "Düzenleme: a.py (+2 −1)"),
            chat.drop(1).map { (it as ChatMessage.Notice).text },
        )
        assertEquals(listOf(null, "…1 failed", "@@ -1 +1 @@\n-x\n+y"), details())
        assertEquals(listOf(WorkStep.State.DONE, WorkStep.State.FAILED, WorkStep.State.DONE), steps().map { it.state })
        assertEquals(900L, steps()[1].durationMs)
    }

    @Test
    fun aPictureTellsWhoReadItAndWhatWasRead() {
        transcript.take("pictures", json("count" to 1, "model" to "nova-2-lite", "words" to "Kırmızı bir uyarı", "durationMs" to 6_000, "message" to "ergo görsel göremiyor"))
        transcript.take("pictures", json("count" to 1, "message" to "ergo görsel göremiyor ve bu işte görebilen başka bir model yok"))

        assertEquals(listOf(WorkStep.State.DONE, WorkStep.State.FAILED), steps().map { it.state })
        assertEquals("Görseli okuyan: nova-2-lite", (chat[1] as ChatMessage.Notice).text)
        assertEquals(listOf("Kırmızı bir uyarı", "ergo görsel göremiyor ve bu işte görebilen başka bir model yok"), details())
    }

    @Test
    fun aStepKnowsWhereTheRunnerKeepsWhatTheAgentSaw() {
        result(1, "read_file", "out/shot.png", "picture" to 1)
        result(2, "view_page", "index.html", "picture" to 2, "preview" to "verify_web_ui OK")
        result(3, "read_file", "a.py")
        assertEquals(listOf("job-1/1", "job-1/2", null), steps().map { it.picture })
        assertEquals(listOf(WorkStep.Kind.LOOK, WorkStep.Kind.LOOK, WorkStep.Kind.READ), steps().map { it.kind })
        assertEquals(steps(), steps().map { WorkStep.from(it.toJson()) })
    }

    @Test
    fun aStepWhoseCallWasMissedStillShows() {
        result(4, "rg_search", "Depo", "preview" to "3 matches")
        assertEquals("Arama: Depo", (chat.last() as ChatMessage.Notice).text)
    }

    @Test
    fun theEndOfTheJobIsNoStepButItsOwnTestsAre() {
        call(5, "finish", "")
        transcript.take("contract_check", json("message" to "README'de seçenek anlatılmamış"))
        transcript.take("core_verify", json("command" to "pytest -q", "passed" to false, "failures" to 2, "exit" to 1))
        result(5, "finish", "", "preview" to "OK: Finished.")

        assertEquals(listOf(WorkStep.Kind.GAP, WorkStep.Kind.CHECK), steps().map { it.kind })
        assertEquals("2 test başarısız", details().last())
    }

    @Test
    fun anAnswerIsOnlyAMessage() {
        chat += ChatMessage.Assistant("Merhaba! Nasıl yardımcı olabilirim?")
        assertTrue(transcript.finish(end("answered" to true, "answer" to "Merhaba! Nasıl yardımcı olabilirim?", "prUrl" to null), "ergo"))

        val said = chat.filterIsInstance<ChatMessage.Assistant>().single()
        assertEquals("Merhaba! Nasıl yardımcı olabilirim?", said.text)
        assertEquals("ergo", said.model)
        assertNull(said.delivery)
    }

    @Test
    fun aDeliveryShowsBeforeCiEndsAndThenGetsItsVerdict() {
        call(1, "edit_file", "a.py")
        result(1, "edit_file", "a.py", "added" to 7, "removed" to 1)
        assertTrue(transcript.take("delivered", json("message" to "Süzme eklendi.", "ciStatus" to "PENDING", *delivered)))
        val first = chat.last() as ChatMessage.Assistant
        assertEquals("Süzme eklendi.\n\nPR: $pr", first.text)
        assertEquals("Süzme eklendi.", JobTranscript.wordsOf(first))
        assertEquals("PENDING", first.delivery!!.ci)
        assertEquals(2, first.delivery!!.prNumber)

        // Asked and answered while CI was running.
        chat += ChatMessage.User("kaç dosya değişti?")
        chat += ChatMessage.Assistant("Bir dosya.")
        assertTrue(transcript.finish(end("answer" to "Bir dosya.", "ciStatus" to "GREEN", "prUrl" to pr, "durationMs" to 61_000, "estimatedUsd" to 0.05), "ergo"))

        val said = chat.filterIsInstance<ChatMessage.Assistant>()
        assertEquals(listOf("Süzme eklendi.\n\nPR: $pr", "Bir dosya."), said.map { it.text })
        val done = said.first().delivery!!
        assertEquals("GREEN", done.ci)
        assertEquals("the files stay when the end does not repeat them", listOf("a.py"), done.files.map { it.path })
        assertEquals(0.05, done.costUsd, 0.0)
        assertEquals("ergo", said.first().model)
    }

    @Test
    fun onlyTheLastDeliveryToAPullRequestWaitsForCi() {
        transcript.take("delivered", json("message" to "Süzme eklendi.", "ciStatus" to "PENDING", *delivered))
        chat += ChatMessage.User("README'ye de yaz")
        transcript.take("delivered", json("message" to "README de güncel.", "ciStatus" to "PENDING", *delivered))
        assertEquals(listOf("", "PENDING"), chat.mapNotNull { (it as? ChatMessage.Assistant)?.delivery?.ci })

        transcript.finish(end("answer" to "README de güncel.", "ciStatus" to "FAILED", "failingChecks" to JSONArray().put("test"), *delivered), "")
        val last = chat.mapNotNull { (it as? ChatMessage.Assistant)?.delivery }
        assertEquals(listOf("", "FAILED"), last.map { it.ci })
        assertEquals(listOf("test"), last.last().failingChecks)
        assertEquals(2, chat.count { it is ChatMessage.Assistant })
    }

    @Test
    fun aChangeThatWasTakenBackClosesItsCards() {
        transcript.take("delivered", json("message" to "Süzme eklendi.", "ciStatus" to "PENDING", *delivered))
        chat += ChatMessage.User("vazgeçtim, geri al")
        chat += ChatMessage.Assistant("Geri aldım.")
        assertTrue(transcript.finish(end("answered" to true, "answer" to "Geri aldım.", "prUrl" to pr, "prClosed" to true), "ergo"))

        val said = chat.filterIsInstance<ChatMessage.Assistant>()
        assertEquals(listOf("Süzme eklendi.\n\nPR: $pr", "Geri aldım."), said.map { it.text })
        assertEquals(listOf(true, true), said.map { it.delivery!!.closed })
        assertFalse(said.first().delivery!!.isOpen)
        assertEquals(said.map { it.delivery }, said.map { Delivery.from(it.delivery!!.toJson()) })
    }

    @Test
    fun aDeliveryWithoutAnEarlierNoteShowsAtTheEnd() {
        assertTrue(transcript.finish(end("answer" to "Süzme eklendi.", "ciStatus" to "SKIPPED", *delivered), "ergo"))
        assertEquals("SKIPPED", (chat.last() as ChatMessage.Assistant).delivery!!.ci)
    }

    @Test
    fun whatAnOlderRunnerSendsIsLeftToTheCaller() {
        assertFalse(transcript.take("tool_call", json("tool" to "read_file", "message" to "[3] read_file")))
        assertFalse(transcript.take("cache", json("message" to "KV-cache")))
        assertFalse(transcript.take("tool_call", null))
        assertFalse(transcript.finish(end("summary" to "rapor"), "ergo"))
        assertEquals(1, chat.size)
    }

    @Test
    fun aStoppedJobLeavesNothingRunning() {
        call(1, "run_shell", "./gradlew test")
        transcript.abort()
        assertEquals(listOf(WorkStep.State.FAILED), steps().map { it.state })
    }

    @Test
    fun theNewsOfTheCodeStandWhereTheChatWasCut() {
        val news = json("message" to "Kod o ana döndü", "details" to JSONArray().put("PR #7: 2 değişiklik geri alındı").put(""), "failed" to false)
        assertFalse("nobody went back in this chat", transcript.take("code_back", news))

        val cut = ArrayList(ChatMark.cut(chat, 0, keepsCode = false) + ChatMessage.User("listeye sıralama ekle"))
        assertTrue(JobTranscript(cut).take("code_back", news))
        val mark = cut.first() as ChatMessage.Notice
        assertEquals("Sohbet buraya geri sarıldı · Kod o ana döndü" to "PR #7: 2 değişiklik geri alındı", mark.text to mark.detail)
        assertEquals(2, cut.size)
        assertTrue(JobTranscript(cut).take("code_back", json("message" to "Kod olduğu gibi kaldı: GitHub'a ulaşılamadı", "failed" to true)))
        assertTrue((cut.first() as ChatMessage.Notice).isError)
    }
}
