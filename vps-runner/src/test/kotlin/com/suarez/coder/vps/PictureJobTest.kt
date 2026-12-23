package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.core.CoreLoop
import com.suarez.coder.vps.core.pictureOf
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** Messages of a chat with pictures. A worker that can see gets them as they are, any other one gets them in words. */
class PictureJobTest : CoreJobTestBase() {
    private val picture = Picture("image/png", "iVBORw0KGgoAAAANSUhEUg==")
    private var sent = 0

    private fun say(
        message: String,
        vararg bindings: VpsModelBinding,
        pictures: List<Picture> = listOf(picture),
        history: List<ConversationSpec.Turn> = emptyList(),
        during: (VpsJobRegistry.Job) -> Unit = {},
    ): VpsJobRegistry.Job {
        sent++
        return run(
            spec(*bindings, prompt = message)
                .copy(model = bindings.first().model, newBranch = "feat/chat-$sent", conversation = ConversationSpec("chat-1", message, history, pictures)),
            jobId = "job-$sent",
            during = during,
        )
    }

    private fun VpsJobRegistry.Job.end() = JSONObject(events.last().data)

    private fun lastMessage(request: JSONObject): Any = request.getJSONArray("messages").let { it.getJSONObject(it.length() - 1).get("content") }

    private fun JSONObject.hasPicture() = picture.data in toString()

    private val sees get() = binding("worker", "kimi-k3.1-pro")
    private val blind get() = binding("worker", "deepseek-v4-pro")

    @Test
    fun aWorkerThatSeesGetsThePictureAndStillHasItInTheNextMessage() {
        reply(text = "Düğme yazının üstüne biniyor.")
        val first = say("Burada ne yanlış?", sees)

        assertEquals(first.trace(), "completed", first.status)
        assertEquals("nobody else has to look at it", 1, requests.size)
        val parts = lastMessage(requests[0]) as JSONArray
        assertTrue(parts.toString(), parts.getJSONObject(0).getString("text").startsWith("Burada ne yanlış?"))
        assertEquals("data:image/png;base64,${picture.data}", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
        assertTrue("the job lets go of it", first.spec.conversation!!.pictures.isEmpty())

        reply(text = "Sağdaki.")
        val said = listOf(ConversationSpec.Turn(true, "Burada ne yanlış?"), ConversationSpec.Turn(false, "Düğme yazının üstüne biniyor."))
        val second = say("Hangi düğme?", sees, pictures = emptyList(), history = said)

        assertEquals(second.trace(), "completed", second.status)
        assertEquals("the conversation is repeated as it was", messages(requests[0]), messages(requests[1]).take(messages(requests[0]).size))
    }

    @Test
    fun aBlindWorkerReadsWhatAModelThatSeesWroteDown() {
        reply(text = "A screen with a button \"Kaydet\" that covers the text \"Ayarlar\".")
        reply(text = "\"Kaydet\" düğmesi başlığı kapatıyor.")

        val job = say("Burada ne yanlış?", blind, binding("critic", "grok-4-1-fast-reasoning"))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("grok-4-1-fast-reasoning", "deepseek-v4-pro"), requests.map { it.getString("model") })
        assertTrue("the eyes know what the user wants", requests[0].hasPicture() && "Burada ne yanlış?" in lastMessage(requests[0]).toString())
        assertFalse(requests[1].hasPicture())
        val asked = lastMessage(requests[1]) as String
        assertTrue(asked, asked.startsWith("Burada ne yanlış?") && "covers the text \"Ayarlar\"" in asked)
        val told = job.payloads("pictures").single()
        assertEquals("grok-4-1-fast-reasoning", told.getString("model"))
        assertTrue(told.getString("words"), "Kaydet" in told.getString("words"))
        assertTrue("what the eyes cost is on the bill", "\"role\":\"eyes\"" in job.end().getJSONArray("modelBreakdown").toString())
    }

    @Test
    fun withoutAnyModelThatSeesTheWorkerSaysSo() {
        reply(text = "Görseli göremiyorum, ekranda ne yazıyor?")

        val job = say("Burada ne yanlış?", blind)

        assertEquals(job.trace(), "completed", job.status)
        val asked = lastMessage(requests.single()).toString()
        assertTrue(asked, "attached a picture. You cannot see it" in asked && "ask for what you need to know" in asked)
        assertFalse(job.payloads("pictures").single().has("words"))
    }

    @Test
    fun aModelThatRefusesThePictureGoesOnWithWords() {
        replies += { JSONObject().put(STATUS, 400).put(ERROR, "This model does not support image input.") }
        reply(text = "An error: port 8080 is in use.")
        reply(text = "8080 portu dolu.")

        val job = say("Bu hata ne?", sees, binding("critic", "grok-4-1-fast-reasoning"))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("8080 portu dolu.", job.end().getString("answer"))
        assertEquals(listOf("kimi-k3.1-pro", "grok-4-1-fast-reasoning", "kimi-k3.1-pro"), requests.map { it.getString("model") })
        assertFalse(requests[2].hasPicture())
        assertTrue("port 8080 is in use" in lastMessage(requests[2]).toString())
    }

    @Test
    fun aPictureSentWhileTheJobRunsReachesTheWorkerToo() {
        lateinit var running: VpsJobRegistry.Job
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), before = { running.inbox.add(UserMessage("Şuna da bak.", listOf(picture))) })
        reply(text = "Baktım.")

        val job = say("hello() ne yapıyor?", sees, pictures = emptyList()) { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(requests[1].hasPicture() && "Şuna da bak." in lastMessage(requests[1]).toString())
    }

    /** The worker makes a picture, as a screenshot test would, and opens it. */
    private fun opensItsOwnPicture() {
        val file = Base64.getEncoder().encodeToString(pictureOf(30, 20))
        reply(call("run_shell", "command" to "echo $file | base64 -d > \$TMPDIR/shot.png"))
        reply(call("read_file", "path" to ".tessera/tmp/shot.png"))
    }

    @Test
    fun aWorkerThatSeesLooksAtItsOwnPictures() {
        opensItsOwnPicture()
        reply(text = "Solda kırmızı, sağda mavi.")

        val job = say("Ekran görüntüsü al ve bak", sees, pictures = emptyList())

        assertEquals(job.trace(), "completed", job.status)
        val parts = lastMessage(requests[2]) as JSONArray
        assertEquals("[harness] The picture you opened: .tessera/tmp/shot.png", parts.getJSONObject(0).getString("text"))
        assertTrue(parts.getJSONObject(1).getJSONObject("image_url").getString("url").startsWith("data:image/png;base64,"))
        assertFalse("the picture is in one place only", "base64," in requests[2].getJSONArray("messages").let { it.getJSONObject(it.length() - 2) }.toString())
    }

    @Test
    fun aBlindWorkerIsToldWhatItsOwnPictureShows() {
        opensItsOwnPicture()
        reply(text = "Left half red, right half blue.")
        reply(text = "Solda kırmızı, sağda mavi.")

        val job = say("Ekran görüntüsü al ve bak", blind, binding("critic", "grok-4-1-fast-reasoning"), pictures = emptyList())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("grok-4-1-fast-reasoning", requests[2].getString("model"))
        val question = lastMessage(requests[2]).toString()
        assertTrue(question, "The agent opened this picture" in question && "shot.png" in question && "Ekran görüntüsü al ve bak" in question)
        val told = lastMessage(requests[3]).toString()
        assertTrue(told, "The picture you opened: .tessera/tmp/shot.png" in told && "Left half red" in told && "The user attached" !in told)
        assertEquals("grok-4-1-fast-reasoning", job.payloads("pictures").single().getString("model"))
    }

    @Test
    fun aPictureThatComesWithTheLastReplyIsShownAndNotSpelledOut() {
        lateinit var running: VpsJobRegistry.Job
        reply(text = "Selam verir.", before = { running.inbox.add(UserMessage("Ya bu ekran?", listOf(picture))) })
        reply(text = "Ayarlar ekranı.")

        val job = say("hello() ne yapıyor?", sees, pictures = emptyList()) { running = it }

        assertEquals(job.trace(), "completed", job.status)
        val parts = lastMessage(requests[1]) as JSONArray
        assertEquals("${CoreLoop.USER_MESSAGE_PREFIX}Ya bu ekran?", parts.getJSONObject(0).getString("text"))
        assertEquals("data:image/png;base64,${picture.data}", parts.getJSONObject(1).getJSONObject("image_url").getString("url"))
    }
}
