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
        assertEquals("bu ne?\n[1 görsel ekliydi]", told.history.first().text)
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
