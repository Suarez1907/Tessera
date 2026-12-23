package com.suarez.coder.execution

import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatConversationTest {
    private val server = MockWebServer()

    @After
    fun stop() = server.shutdown()

    private fun client() = PersistentVpsRunnerClient(server.url("/").toString().trimEnd('/'), "tok", http = OkHttpClient())

    private fun answer(
        code: Int,
        body: String,
    ) = server.enqueue(MockResponse().setResponseCode(code).setBody(body))

    private val conversation = PersistentVpsRunnerClient.Conversation("c1", "devam et")
    private val request = PersistentVpsRunnerClient.CreateJobRequest(repo = "o/r", baseBranch = "main", prompt = "devam et", conversation = conversation)

    @Test
    fun theChatIsToldAsTheUserSawIt() {
        val chat =
            listOf(
                ChatMessage.User("merhaba"),
                ChatMessage.Assistant("Merhaba!"),
                ChatMessage.User("listeye süzme ekle"),
                ChatMessage.Assistant("Önce koda bakıyorum."),
                ChatMessage.Notice("Okuma: a.py"),
                ChatMessage.Assistant("Süzme eklendi."),
                ChatMessage.User("  README'ye de yaz "),
                ChatMessage.RouteInfo("vps", "", "", false),
            )
        val told = ChatConversation.of("m1x-ab12", chat)!!

        assertEquals("README'ye de yaz", told.message)
        assertEquals(
            listOf(true to "merhaba", false to "Merhaba!", true to "listeye süzme ekle", false to "Süzme eklendi."),
            told.history.map { it.fromUser to it.text },
        )
        val json = told.toJson()
        assertEquals("assistant", json.getJSONArray("history").getJSONObject(3).getString("role"))
        assertEquals("m1x-ab12", json.getString("id"))
    }

    @Test
    fun aChatWithoutAMessageOrAUsableIdStandsAlone() {
        assertNull(ChatConversation.of("c1", listOf(ChatMessage.Assistant("Merhaba!"))))
        assertNull(ChatConversation.of("c1", listOf(ChatMessage.User("  "))))
        assertNull(ChatConversation.of("../c1", listOf(ChatMessage.User("merhaba"))))
    }

    @Test
    fun aMessageGoesToTheJobThatAlreadyWorksOnTheChat() {
        answer(409, """{"ok":false,"jobId":"job-old","error":"busy"}""")
        answer(200, """{"ok":true}""")

        assertEquals("job-old", runBlocking { ChatConversation.start(client(), request) }.jobId)
        assertEquals("devam et", JSONObject(server.takeRequest().body.readUtf8()).getJSONObject("conversation").getString("message"))
        val message = server.takeRequest()
        assertEquals("/v2/jobs/job-old/messages", message.path)
        assertEquals("devam et", JSONObject(message.body.readUtf8()).getString("text"))
    }

    @Test
    fun picturesGoAlong() {
        val shot = File.createTempFile("shot", ".jpg").apply { writeBytes(byteArrayOf(-1, -40, 5)) }
        val chat =
            listOf(
                ChatMessage.User("bu ne?", listOf("/old.jpg")),
                ChatMessage.Assistant("Bir düğme."),
                ChatMessage.User("bunu düzelt", listOf(shot.path, "/gone.jpg")),
            )
        val told = ChatConversation.of("c1", chat)!!
        assertEquals("the runner knows a message by its words alone", "bu ne?" to 1, told.history.first().let { it.text to it.pictures })
        assertEquals(1, told.toJson().getJSONArray("history").getJSONObject(0).getInt("images"))
        answer(409, """{"ok":false,"jobId":"job-old","error":"busy"}""")
        answer(200, """{"ok":true}""")

        runBlocking { ChatConversation.start(client(), request.copy(conversation = told)) }

        val images = listOf(server.takeRequest(), server.takeRequest()).map { JSONObject(it.body.readUtf8()) }.map { (it.optJSONObject("conversation") ?: it).getJSONArray("images") }
        for (sent in images) {
            assertEquals("a file that is gone is left out", 1, sent.length())
            assertEquals("image/jpeg", sent.getJSONObject(0).getString("mime"))
            assertEquals("/9gF", sent.getJSONObject(0).getString("data"))
        }
        shot.delete()
    }

    private val chat = listOf(ChatMessage.User("süzme ekle"), ChatMessage.Assistant("Oldu."), ChatMessage.User("sırala"), ChatMessage.Assistant("Bu da oldu."), ChatMessage.User("geri kalan"))

    @Test
    fun theRunnerLearnsWhereTheTalkWasCut() {
        val back = ChatMark.cut(chat, 2, keepsCode = false)
        val cut = ChatConversation.goneBack("c1", back)!!
        assertEquals("" to 2, cut.message to cut.history.size)
        assertEquals(2 to false, cut.toJson().getJSONObject("wentBack").let { it.getInt("at") to it.getBoolean("keepsCode") })

        // The mark stays in the chat, and with it the place.
        val later = back + ChatMessage.User("README'ye de yaz") + ChatMessage.Assistant("Yazdım.") + ChatMessage.User("teşekkürler")
        val told = ChatConversation.of("c1", later)!!
        assertEquals("teşekkürler" to 4, told.message to told.history.size)
        assertEquals(PersistentVpsRunnerClient.Conversation.WentBack(2, keepsCode = false), told.wentBack)
        val talk = ChatConversation.goneBack("c1", ChatMark.cut(chat, 0, keepsCode = true))!!
        assertEquals(PersistentVpsRunnerClient.Conversation.WentBack(0, keepsCode = true), talk.wentBack)
        assertNull(ChatConversation.of("c1", chat)!!.wentBack)
        assertNull(ChatConversation.goneBack("../c1", back))
    }

    @Test
    fun aPlaceBeforeTheOldestTurnThatIsSentIsNoPlace() {
        val talk = (1..30).flatMap { listOf(ChatMessage.User("soru $it"), ChatMessage.Assistant("yanıt $it")) }
        val back = ChatMark.cut(chat, 2, keepsCode = false)
        assertNull(ChatConversation.of("c1", back + talk + ChatMessage.User("son"))!!.wentBack)
        val near = ChatConversation.of("c1", back + talk.take(40) + ChatMessage.User("son"))!!
        assertEquals("the place counts from the first turn that is sent", 40 to 0, near.history.size to near.wentBack!!.at)
    }

    @Test
    fun theRunnerLearnsWhichChatThisOneCameFrom() {
        val split = ChatMark.splitOff(chat, 2, "c1") + ChatMessage.User("tarihe göre sırala")
        val told = ChatConversation.of("c2", split)!!
        assertEquals("c1" to 2, told.splitFrom to told.history.size)
        assertEquals("c1", told.toJson().getString("splitFrom"))
        assertNull(told.wentBack)
    }

    @Test
    fun aJobThatStillWorksIsStoppedBeforeTheCodeGoesBack() {
        answer(409, """{"ok":false,"jobId":"job-old","error":"busy"}""")
        answer(200, """{"ok":true,"status":"cancelled"}""")
        answer(200, """{"jobId":"job-back","status":"queued"}""")
        val back = request.copy(prompt = "Kodu geri al.", conversation = ChatConversation.goneBack("c1", ChatMark.cut(chat, 2, keepsCode = false)))

        assertEquals("job-back", runBlocking { ChatConversation.goBack(client(), back) }.jobId)
        val asked = server.takeRequest()
        assertEquals("/v2/jobs/go-back", asked.path)
        assertEquals(2, JSONObject(asked.body.readUtf8()).getJSONObject("conversation").getJSONObject("wentBack").getInt("at"))
        assertEquals("/v2/jobs/job-old/control", server.takeRequest().path)
        assertEquals("/v2/jobs/go-back", server.takeRequest().path)
    }

    @Test
    fun aRunnerThatCannotGoBackSaysSo() {
        answer(404, """{"error":"not found"}""")
        val refused = runCatching { runBlocking { ChatConversation.goBack(client(), request) } }.exceptionOrNull()
        assertEquals(404, (refused as PersistentVpsRunnerClient.PersistentRunnerException).code)
    }

    @Test
    fun aJobThatIsEndingIsWaitedFor() {
        answer(409, """{"ok":false,"jobId":"job-old","error":"busy"}""")
        answer(409, """{"ok":false,"error":"İş artık mesaj almıyor"}""")
        answer(200, """{"jobId":"job-new","status":"queued"}""")

        assertEquals("job-new", runBlocking { ChatConversation.start(client(), request) }.jobId)
    }

    @Test
    fun otherRefusalsReachTheCaller() {
        answer(422, """{"ok":false,"error":"repo"}""")
        val refused = runCatching { runBlocking { ChatConversation.start(client(), request) } }.exceptionOrNull()
        assertTrue(refused is PersistentVpsRunnerClient.PersistentRunnerException)
        assertEquals(1, server.requestCount)
    }
}
