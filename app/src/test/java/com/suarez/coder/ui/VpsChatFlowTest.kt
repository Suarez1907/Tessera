package com.suarez.coder.ui

import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.mcp.McpRegistry
import com.suarez.coder.mcp.McpServerConfig
import java.io.File
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One chat with a runner that keeps conversations: every message is a job, and what is said during a job reaches it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VpsChatFlowTest : VpsChatTestBase() {
    @Test
    fun aMessageIsAJobOfTheChatAndOnlyWhatTheUserCaresForShows() {
        runner.script +=
            listOf(
                event("status", "message" to "İş başladı: o/r@main"),
                event("worktree", "message" to "Worktree hazır · main"),
                event("harness_mode", "message" to "Çekirdek harness aktif", "mode" to "core"),
                event("cache", "message" to "KV-cache · tur 1 · %81", "round" to 1, "cachePct" to 81),
                event("live", "call" to 1, "offset" to 0, "text" to "Önce koda"),
                event("assistant", "message" to "Önce koda bakıyorum.", "progress" to true),
                call(1, "read_file", "a.py"),
                result(1, "read_file", "a.py"),
                event("core_note", "message" to "The tests pass on your latest edits."),
                event("job_summary", "message" to "İş özeti · completed · 1 dosya"),
                event(
                    "completed",
                    "message" to "Teslimat tamamlandı",
                    "status" to "completed",
                    "terminal" to true,
                    "answer" to "Süzme eklendi.",
                    "ciStatus" to "GREEN",
                    "prUrl" to "https://github.com/o/r/pull/7",
                    "files" to JSONArray().put(JSONObject().put("path", "a.py").put("added", 3).put("removed", 0)),
                ),
            )
        vm.send("listeye süzme ekle")
        pump { !vm.running && said().size == 3 }

        val conversation = runner.created.single().getJSONObject("conversation")
        assertEquals(vm.currentSessionId, conversation.getString("id"))
        assertEquals("listeye süzme ekle", conversation.getString("message"))
        assertTrue(runner.liveAsked)
        assertEquals(listOf("U: listeye süzme ekle", "A: Önce koda bakıyorum.", "A: Süzme eklendi.\n\nPR: https://github.com/o/r/pull/7"), said())
        assertEquals(listOf("Okuma: a.py"), notices())
        assertEquals("GREEN", vm.messages.filterIsInstance<ChatMessage.Assistant>().last().delivery!!.ci)
        assertNull(vm.streamingText)
        assertEquals(7, vm.prForSession(vm.currentSessionId)!!.second)
    }

    @Test
    fun theRunnerGetsTheUsersServicesOnceAndNotAgain() {
        vm.settings.mcpServers = McpRegistry.serversToJson(listOf(McpServerConfig("Takvim", "https://mcp.example.com/mcp", authHeader = "Bearer k")))
        runner.has = ""
        vm.onInputChanged("takvimimde ne var?")
        pump { runner.shared.size == 1 }
        val service = runner.shared.single().getJSONArray("services").getJSONObject(0)
        assertEquals("https://mcp.example.com/mcp", service.getString("url"))
        assertEquals("Bearer k", service.getString("auth"))

        runner.script += listOf(answered("Toplantı var."))
        runner.script += listOf(answered("Yok."))
        vm.send("takvimimde ne var?")
        pump { !vm.running && said().size == 2 }
        vm.onInputChanged("yarın?")
        vm.send("yarın?")
        pump { !vm.running && said().size == 4 }
        assertEquals("the runner already has them", 1, runner.shared.size)
        vm.settings.mcpServers = ""
    }

    @Test
    fun aRunnerThatKnowsNoServicesIsSentNone() {
        vm.settings.mcpServers = McpRegistry.serversToJson(listOf(McpServerConfig("Takvim", "https://mcp.example.com/mcp")))
        runner.script += listOf(answered("Merhaba."))
        vm.onInputChanged("merhaba")
        pump { runner.warmed!!.size == 1 }
        vm.send("merhaba")
        pump { !vm.running && said().size == 2 }
        assertTrue(runner.shared.isEmpty())
        vm.settings.mcpServers = ""
    }

    @Test
    fun theRunnerGetsReadyWhileTheUserTypes() {
        runner.script += listOf(answered("Merhaba."))
        listOf("depo", "depoda ne", "depoda ne var?").forEach(vm::onInputChanged)
        pump { runner.warmed!!.size == 1 && vm.runnerReadiness.isThere(vm.runnerAddress) }
        val told = runner.warmed!!.single()
        assertEquals("o/r main", "${told.getString("repo")} ${told.getString("baseBranch")}")
        assertNull("what the phone would send tells nothing about the runner", vm.preview)

        val before = runner.healthChecks.get()
        vm.send("depoda ne var?")
        pump { !vm.running && said().size == 2 }
        assertEquals("nobody asks again whether the runner is there", before, runner.healthChecks.get())
    }

    @Test
    fun aRunnerThatCannotGetReadyIsAskedAsBefore() {
        runner.warmed = null
        runner.script += listOf(answered("Merhaba."))
        vm.onInputChanged("depoda ne var?")
        vm.send("depoda ne var?")
        pump { !vm.running && said().size == 2 }
        assertTrue(runner.healthChecks.get() > 0)
        assertFalse(vm.runnerReadiness.isThere(vm.runnerAddress))
    }

    @Test
    fun readinessIsOnlyBelievedForAMoment() {
        var now = 0L
        val readiness = RunnerReadiness { now }
        assertTrue(readiness.shouldAsk("a"))
        assertFalse("one question for a stretch of typing", readiness.shouldAsk("a"))
        readiness.answered("a")
        assertTrue(readiness.isThere("a"))
        assertFalse(readiness.isThere("b"))
        now += 60_000
        assertFalse(readiness.isThere("a"))
        assertTrue(readiness.shouldAsk("b"))
        readiness.answered("a")
        assertFalse("an answer of the old address says nothing about the new one", readiness.isThere("b"))
    }

    @Test
    fun theChatKeepsWhatTheAgentSaw() {
        val seen = result(1, "view_page", "index.html").also { it.second.put("picture", 1) }
        val lost = result(2, "view_page", "index.html").also { it.second.put("picture", 2) }
        runner.script += listOf(seen, lost, answered("Sayfa hazır."))
        vm.send("sayfa nasıl görünüyor?")
        pump { !vm.running && said().size == 2 }

        val (first, second) = vm.messages.mapNotNull { (it as? ChatMessage.Notice)?.step?.picture }.map { runBlocking { vm.loadSight(it) } }
        assertEquals("a picture", first!!.readText())
        assertNull("the runner does not have it any more", second)
        server.shutdown()
        assertEquals("it stays without the runner", first, runBlocking { vm.loadSight(vm.messages.firstNotNullOf { (it as? ChatMessage.Notice)?.step?.picture }) })
        vm.sessionStore.delete(vm.currentSessionId)
        assertFalse("it goes with its chat", first.exists())
    }

    @Test
    fun whatIsSaidDuringAJobReachesItAndStaysInTheChat() {
        runner.out = 1
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), call(2, "edit_file", "a.py"), result(2, "edit_file", "a.py"), answered("İkisi de tamam."))
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }

        // Longer than what used to count as a remark, and a wish of its own: it belongs to this conversation all the same.
        val wish = "README'ye de yeni seçeneği ekle, " + "örnek komutla birlikte ".repeat(10).trim()
        vm.send(wish)
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(listOf(wish), runner.heard.toList())
        assertEquals(listOf("U: listeye süzme ekle", "U: $wish", "A: İkisi de tamam."), said())
        assertEquals(listOf("Okuma: a.py", "Düzenleme: a.py"), notices())
        assertEquals(1, runner.created.size)
    }

    @Test
    fun whatIsSaidWhileTheJobIsBeingSetUpIsNotLost() {
        runner.accepting = false
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), answered("Tamam."))
        runner.out = 1
        vm.send("listeye süzme ekle")
        pump { vm.running }
        vm.send("bir de README")
        runner.accepting = true
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals("listeye süzme ekle", runner.created.single().getJSONObject("conversation").getString("message"))
        assertEquals(listOf("bir de README"), runner.heard.toList())
        assertEquals(listOf("U: listeye süzme ekle", "U: bir de README", "A: Tamam."), said())
    }

    @Test
    fun whatTheJobDidNotReadAnyMoreIsTheNextMessage() {
        runner.out = 1
        runner.script += listOf(call(1, "read_file", "a.py"), answered("Süzme eklendi.", "unreadMessages" to JSONArray().put("README'ye de yaz").put("örnekle")))
        runner.script += listOf(call(1, "edit_file", "README.md"), answered("README de güncel."))
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }
        vm.send("README'ye de yaz")
        vm.send("örnekle")
        pump { runner.heard.size == 2 }
        runner.out = Int.MAX_VALUE
        pump { !vm.running && runner.created.size == 2 && said().size == 4 }

        val next = runner.created.last().getJSONObject("conversation")
        assertEquals("README'ye de yaz\n\nörnekle", next.getString("message"))
        assertEquals("Süzme eklendi.", next.getJSONArray("history").getJSONObject(1).getString("text"))
        assertEquals(listOf("U: listeye süzme ekle", "A: Süzme eklendi.", "U: README'ye de yaz\n\nörnekle", "A: README de güncel."), said())
        assertFalse(vm.running)
    }

    @Test
    fun picturesReachTheRunnerAlsoDuringAJob() {
        val shot = File.createTempFile("shot", ".jpg").apply { writeText("x") }.path
        runner.out = 2
        val words = "Üstte kırmızı bir uyarı: Bağlantı yok"
        runner.script +=
            listOf(
                event("pictures", "count" to 1, "model" to "nova", "message" to "ergo görsel göremiyor; görseli ona nova anlattı", "words" to words),
                call(1, "read_file", "a.py"),
                answered("Uyarıyı düzelttim.", "unreadMessages" to JSONArray().put("(Ekran görüntüsüne bak.)")),
            )
        runner.script += listOf(answered("Bu da tamam."))

        vm.attachments += shot
        assertTrue(vm.send("bu uyarı neden çıkıyor?"))
        pump { notices().size == 2 }
        assertNull("a blind model has eyes on the runner", vm.visionWarning)
        vm.attachments += shot
        vm.send("")
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running && runner.created.size == 2 && said().size == 4 }

        assertEquals(1, runner.created.first().getJSONObject("conversation").getJSONArray("images").length())
        assertEquals(words, vm.messages.filterIsInstance<ChatMessage.Notice>().first().detail)
        assertEquals(listOf("(Ekran görüntüsüne bak.)") to listOf(1), runner.heard.toList() to runner.seen.toList())
        assertEquals("the job ended before it looked", 1, runner.created.last().getJSONObject("conversation").getJSONArray("images").length())
        assertEquals(listOf("U: bu uyarı neden çıkıyor?", "A: Uyarıyı düzelttim.", "U: (Ekran görüntüsüne bak.)", "A: Bu da tamam."), said())
        assertTrue(vm.attachments.isEmpty())
    }

    @Test
    fun aDocumentThatIsStillBeingReadKeepsTheDraft() {
        vm.docs += ChatViewModel.DocAttachment(id = 1, name = "a.pdf", busy = "okunuyor")
        assertFalse(vm.send("bunu özetle"))
        assertEquals(emptyList<String>(), said())
        vm.docs.clear()
    }

    @Test
    fun aStoppedJobDoesNotGoOnByItself() {
        runner.out = 1
        runner.script +=
            listOf(
                call(1, "run_shell", "sleep 60"),
                event("cancelled", "message" to "İş durduruldu.", "status" to "cancelled", "terminal" to true, "unreadMessages" to JSONArray().put("dur")),
            )
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }
        vm.send("dur")
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(1, runner.created.size)
        assertEquals(listOf("Komut: sleep 60 · başarısız", "İş durduruldu."), notices())
        assertEquals(listOf("U: listeye süzme ekle", "U: dur"), said())
    }

    @Test
    fun aGreetingIsAnsweredOnTheSpot() {
        // Neither Omni nor a phone that is offline and puts small messages by for later may come before it.
        vm.settings.tier0Classify = true
        for (omni in listOf(false, true)) {
            vm.settings.omniRouterEnabled = omni
            vm.send("merhaba")
            assertEquals("no job, no model, nothing to wait for", listOf("U: merhaba", "A: Merhaba! Ne yapalım?"), said().takeLast(2))
            assertFalse(vm.running)
        }
        assertEquals(4, vm.messages.size)
        assertEquals(emptyList<JSONObject>(), runner.created.toList())
    }

    @Test
    fun whatWasSaidOnThePhoneIsPartOfTheNextJobsConversation() {
        runner.script += listOf(answered("Süzme eklendi."))
        vm.send("merhaba")
        vm.send("listeye süzme ekle")
        pump { !vm.running && said().size == 4 }

        val job = runner.created.single()
        assertEquals("listeye süzme ekle", job.getJSONObject("conversation").getString("message"))
        assertTrue(job.toString(), job.toString().contains("Ne yapalım?"))
    }

    @Test
    fun aGreetingDuringAJobIsForTheJob() {
        runner.out = 1
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), answered("Tamam."))
        vm.send("listeye süzme ekle")
        pump { notices().isNotEmpty() }
        vm.send("teşekkürler")
        pump { runner.heard.isNotEmpty() }
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(listOf("teşekkürler"), runner.heard.toList())
    }

    /** With Omni on, talk and questions used to run in the old loop on the phone, beside the conversation of the chat. */
    @Test
    fun withOmniOnTheChatIsStillOneConversation() {
        vm.settings.omniRouterEnabled = true
        val said = listOf("Sence hangi veritabanı daha iyi olur?", "Listeler hangi dosyada tutuluyor, araştırır mısın?", "listeye süzme ekle")
        said.forEach { runner.script += listOf(answered("Cevap: $it")) }
        said.forEachIndexed { i, message ->
            vm.send(message)
            pump { !vm.running && said().size == 2 * (i + 1) }
        }

        assertEquals(said, runner.created.map { it.getJSONObject("conversation").getString("message") })
        assertEquals("one chat, one conversation", 1, runner.created.map { it.getJSONObject("conversation").getString("id") }.toSet().size)
        assertEquals("no routing chip for what is not routed anywhere", emptyList<ChatMessage>(), vm.messages.filterIsInstance<ChatMessage.RouteInfo>())
    }

    @Test
    fun onlyAWishNamedByTheUserLeavesTheConversation() {
        fun stays(message: String) =
            belongsToConversation(com.suarez.coder.bots.OmniBotDispatcher.route(message, vm.settings, emptyList(), "o/r", "main"))
        assertTrue(stays("Sence hangisi daha iyi?"))
        assertTrue(stays("@chat nasıl gidiyor"))
        assertTrue(stays("bu kütüphanenin son sürümünü araştır"))
        assertTrue(stays("giriş ekranına şifre alanı ekle"))
        for (elsewhere in listOf("sadece araştır, kod değiştirme", "@researcher bu kütüphaneyi incele", "@konsey hangisi?", "@review son değişiklik")) {
            assertFalse(elsewhere, stays(elsewhere))
        }
    }

    @Test
    fun aFixedVpsModeTalksToTheRunnerTheSameWay() {
        vm.settings.executionMode = ExecutionMode.VPS_PERSISTENT
        vm.refreshSettings()
        runner.script += listOf(answered("Listeler a.py'de."))
        vm.send("listeler nerede?")
        pump { !vm.running && said().size == 2 }

        assertEquals("listeler nerede?", runner.created.single().getJSONObject("conversation").getString("message"))
        assertEquals(listOf("U: listeler nerede?", "A: Listeler a.py'de."), said())
        assertEquals(emptyList<String>(), notices())
    }

    @Test
    fun aMessageDoesNotWaitForAPhoneThatIsStillLoadingItsModel() {
        var given: String? = "no answer yet"
        ChatViewModel.testNpuSemanticHintsOverride = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                given = null
            }
        }
        runner.script += listOf(answered("Bir liste uygulaması."))
        vm.send("Bu depo ne yapıyor?")
        pump { !vm.running && said().size == 2 }

        assertEquals(listOf("U: Bu depo ne yapıyor?", "A: Bir liste uygulaması."), said())
        assertFalse(runner.created.single().has("npuSemanticHints") || runner.created.single().has("npu_semantic_hints"))
        assertNull("nobody needs the search any more", given)
    }
}
