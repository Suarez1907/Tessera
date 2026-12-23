package com.suarez.coder.ui

import com.suarez.coder.execution.ChatMark
import com.suarez.coder.llm.ChatMessage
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
import java.io.File

/** The user goes back to an earlier message, or goes on from there in a new chat. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoingBackFlowTest : VpsChatTestBase() {
    private fun change(
        answer: String,
        file: String,
    ) = listOf(
        call(1, "edit_file", file),
        result(1, "edit_file", file),
        event(
            "completed",
            "message" to "Teslimat tamamlandı",
            "status" to "completed",
            "terminal" to true,
            "answer" to answer,
            "prUrl" to "https://github.com/o/r/pull/7",
            "files" to JSONArray().put(JSONObject().put("path", file).put("added", 3).put("removed", 0)),
        ),
    )

    private fun codeBack(
        news: String,
        vararg details: String,
    ) = event("code_back", "message" to news, "details" to JSONArray(details.toList()), "failed" to false)

    private fun say(text: String) {
        val before = said().size
        assertTrue(vm.send(text))
        pump { !vm.running && said().size == before + 2 }
    }

    private fun users() = vm.messages.filterIsInstance<ChatMessage.User>().map { it.text }

    private fun mark() = vm.messages.last { ChatMark.isMark(it) } as ChatMessage.Notice

    private fun conversationOf(request: JSONObject) = request.getJSONObject("conversation")

    @Test
    fun theCodeGoesBackWithTheChat() {
        runner.script += change("Süzme eklendi.", "a.py")
        runner.script += change("Sıralama eklendi.", "b.py")
        val news = "Kod o ana döndü · PR #7: 1 değişiklik geri alındı"
        runner.script += listOf(codeBack(news, "sıralama ekle"), answered(news))
        runner.script += listOf(answered("Tamam."))
        say("süzme ekle")
        say("sıralama ekle")
        val chat = vm.currentSessionId

        vm.goBackTo(turn = 1)
        pump { !vm.running && runner.wentBack.size == 1 && vm.sessionStore.getMeta(chat)?.vpsJobId == null }

        val told = conversationOf(runner.wentBack.single())
        assertEquals(chat, told.getString("id"))
        assertEquals(listOf("süzme ekle", "Süzme eklendi.\n\nPR: https://github.com/o/r/pull/7"), told.getJSONArray("history").let { h -> List(h.length()) { h.getJSONObject(it).getString("text") } })
        assertEquals(2 to false, told.getJSONObject("wentBack").let { it.getInt("at") to it.getBoolean("keepsCode") })
        assertEquals(listOf("süzme ekle"), users())
        assertEquals("the news stand at the mark and nowhere else", 2, said().size)
        assertEquals("Sohbet buraya geri sarıldı · $news" to "sıralama ekle", mark().text to mark().detail)
        assertEquals("sıralama ekle", vm.returnedDraft)
        assertEquals(mark(), vm.sessionStore.load(chat).last { ChatMark.isMark(it) })

        say("tarihe göre sırala")
        val next = conversationOf(runner.created.last())
        assertEquals("tarihe göre sırala" to 2, next.getString("message") to next.getJSONObject("wentBack").getInt("at"))
        assertEquals(listOf("süzme ekle", "tarihe göre sırala"), users())
    }

    @Test
    fun theCodeCanStayWhileTheTalkGoesBack() {
        runner.script += change("Süzme eklendi.", "a.py")
        runner.script += listOf(answered("Tamam."))
        say("süzme ekle")

        vm.goBackTo(turn = 0, withCode = false)
        pump { users().isEmpty() }
        assertEquals(listOf("Sohbet buraya geri sarıldı · Kod olduğu gibi duruyor"), notices())
        assertFalse(vm.running)

        say("README'ye de yaz")
        assertTrue(runner.wentBack.isEmpty())
        assertEquals(0 to true, conversationOf(runner.created.last()).getJSONObject("wentBack").let { it.getInt("at") to it.getBoolean("keepsCode") })
    }

    @Test
    fun whatCameWithTheMessageReturnsToTheComposer() {
        val shot = File.createTempFile("shot", ".jpg").apply { writeText("x") }.path
        runner.script += listOf(answered("Bir tablo."))
        runner.script += listOf(answered("Bir düğme."))
        vm.attachments += shot
        vm.docs += ChatViewModel.DocAttachment(id = 1, name = "not.txt", text = "ilk satır\nikinci")
        say("bunlar ne?")
        assertTrue(vm.attachments.isEmpty() && vm.docs.isEmpty())

        vm.goBackTo(turn = 0)
        pump { users().isEmpty() }
        assertEquals("bunlar ne?", vm.returnedDraft)
        assertEquals(listOf(shot), vm.attachments.toList())
        assertEquals(listOf("not.txt" to "ilk satır\nikinci"), vm.docs.map { it.name to it.text })
        assertTrue("an answer changes nothing that could go back", runner.wentBack.isEmpty())
        assertEquals(listOf("Sohbet buraya geri sarıldı"), notices())

        vm.returnedDraft = null
        vm.docs.clear()
        say("")
        vm.goBackTo(turn = 0)
        pump { users().isEmpty() }
        assertNull("the user wrote no words", vm.returnedDraft)
        assertEquals(listOf(shot), vm.attachments.toList())
    }

    @Test
    fun aRunningJobIsStoppedFirst() {
        runner.out = 2
        runner.script +=
            listOf(call(1, "edit_file", "a.py"), result(1, "edit_file", "a.py"), event("cancelled", "message" to "İş durduruldu.", "status" to "cancelled", "terminal" to true))
        runner.script += listOf(codeBack("Kod o ana döndü"), answered("Kod o ana döndü"))
        // The runner needs a moment to let go of the chat.
        runner.refusals += 409 to """{"ok":false,"jobId":"job-1","error":"busy"}"""
        vm.send("süzme ekle")
        pump { notices() == listOf("Düzenleme: a.py") }

        vm.goBackTo(turn = 0)
        assertFalse("nothing is said into a chat that is being cut", vm.send("bir de sırala"))
        pump { !vm.running && runner.wentBack.size == 2 }

        assertEquals(listOf("job-1", "job-1"), runner.stopped.toList())
        assertEquals(emptyList<String>(), said())
        assertEquals(listOf("Sohbet buraya geri sarıldı · Kod o ana döndü"), notices())
        assertEquals("süzme ekle", vm.returnedDraft)
        assertTrue(vm.send("bir de sırala"))
    }

    @Test
    fun whatIsSaidWhileTheCodeGoesBackIsTheNextMessage() {
        vm.settings.autoMergeOnGreenCi = true
        val wish = "tarihe göre süz, " + "en yeni en üstte olsun ".repeat(15).trim()
        runner.script += change("Süzme eklendi.", "a.py")
        runner.script += listOf(codeBack("Kod o ana döndü"), answered("Kod o ana döndü", "unreadMessages" to JSONArray().put(wish)))
        runner.script += listOf(answered("Oldu."))
        vm.send("süzme ekle")
        pump { !vm.running && said().size == 2 }

        runner.accepting = false
        vm.goBackTo(turn = 0)
        assertEquals(true to TAKING_CODE_BACK, vm.running to vm.status)
        assertTrue(vm.send(wish))
        runner.accepting = true
        pump { !vm.running && said().size == 2 }

        assertEquals(listOf("U: $wish", "A: Oldu."), said())
        assertEquals(wish, conversationOf(runner.created.last()).getString("message"))
        assertEquals("Sohbet buraya geri sarıldı · Kod o ana döndü", notices().first())
        assertTrue(vm.pendingChatPrompts.isEmpty())
    }

    @Test
    fun whenTheRunnerCannotTakeTheCodeBackTheChatSaysSo() {
        runner.script += change("Süzme eklendi.", "a.py")
        runner.script += change("Yine eklendi.", "a.py")
        runner.refusals += 404 to """{"error":"not found"}"""
        runner.refusals += 422 to """{"error":"repo"}"""
        say("süzme ekle")
        vm.goBackTo(turn = 0)
        pump { !vm.running && mark().isError }
        assertTrue(mark().text, mark().text.contains("sunucudaki işçi eski"))

        say("süzme ekle")
        vm.goBackTo(turn = 0)
        pump { !vm.running && mark().isError }
        assertTrue("the next message still says it to the runner", mark().text.contains("sıradaki mesajınla birlikte geri alınacak"))
        assertNull(vm.runError)
        assertEquals(1, vm.messages.count { ChatMark.isMark(it) })
    }

    @Test
    fun aNewChatGoesOnFromAnEarlierMessage() {
        runner.script += change("Süzme eklendi.", "a.py")
        runner.script += change("Sıralama eklendi.", "b.py")
        runner.script += listOf(codeBack("Kod o anki hâliyle geldi: 1 dosya, henüz teslim edilmedi"), answered("Tamam."))
        say("süzme ekle")
        say("sıralama ekle")
        val source = vm.currentSessionId
        val before = said()

        vm.splitAt(turn = 1)
        pump { vm.currentSessionId != source && vm.returnedDraft != null && users().isNotEmpty() }
        assertEquals("sıralama ekle", vm.returnedDraft)
        assertEquals(before.take(2), said())
        assertEquals("Yeni sohbet buradan başlıyor · Öncekisi olduğu gibi duruyor", mark().text)
        assertNull("that pull request belongs to the other chat", vm.lastDelivery())
        assertEquals("↳ süzme ekle", vm.sessions.first { it.id == vm.currentSessionId }.title)

        say("tarihe göre sırala")
        val told = conversationOf(runner.created.last())
        assertEquals(source, told.getString("splitFrom"))
        assertFalse(told.has("wentBack"))
        assertEquals("Yeni sohbet buradan başlıyor · Kod o anki hâliyle geldi: 1 dosya, henüz teslim edilmedi", mark().text)
        assertTrue(runner.wentBack.isEmpty())

        vm.openSession(source)
        pump { users().size == 2 }
        assertEquals(before, said())
    }

    @Test
    fun aSplitLeavesTheRunningJobAlone() {
        runner.out = 2
        runner.script += listOf(call(1, "edit_file", "a.py"), result(1, "edit_file", "a.py"), answered("Oldu."))
        vm.send("süzme ekle")
        pump { notices() == listOf("Düzenleme: a.py") }
        val source = vm.currentSessionId

        vm.splitAt(turn = 0)
        pump { vm.currentSessionId != source && vm.returnedDraft != null }
        assertEquals("süzme ekle" to false, vm.returnedDraft to vm.running)
        vm.openSession(source)
        assertTrue(vm.running)
        runner.out = Int.MAX_VALUE
        pump { !vm.running }

        assertEquals(listOf("U: süzme ekle", "A: Oldu."), said())
        assertTrue(runner.stopped.isEmpty())
    }

    @Test
    fun aJobThatTheAppFoundAgainStaysInSightAfterALookAtAnotherChat() {
        runner.out = 2
        runner.script += listOf(call(1, "read_file", "a.py"), result(1, "read_file", "a.py"), answered("Oldu."))
        vm.messages += ChatMessage.User("süzme ekle")
        vm.save(now = true)
        val chat = vm.currentSessionId
        pump { vm.sessionStore.load(chat).isNotEmpty() }
        vm.reconnectActiveVpsJob(chat, "job-1", null)
        pump { notices().isNotEmpty() }

        vm.newChat()
        assertFalse(vm.running)
        vm.openSession(chat)
        assertTrue("it is still at work", vm.running)
        assertEquals("job-1", vm.activeVpsJobId)
        assertEquals(listOf("Okuma: a.py"), notices())
        runner.out = Int.MAX_VALUE
        pump { !vm.running }
        assertEquals(listOf("U: süzme ekle", "A: Oldu."), said())
    }
}
