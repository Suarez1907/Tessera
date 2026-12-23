package com.suarez.coder.vps.llm

import com.suarez.coder.vps.budget.TokenEstimator
import com.suarez.coder.vps.conversation.ConversationSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class UserMessageTest {
    private val data = "iVBORw0KGgo".repeat(40_000)
    private val picture = Picture("image/png", data)

    private fun message(said: UserMessage) = JSONObject().put("role", "user").put("content", said.content())

    @Test
    fun onlyRealPicturesAreTakenFromARequest() {
        fun image(
            mime: String,
            data: String,
        ) = JSONObject().put("mime", mime).put("data", data)
        val images = JSONArray(listOf(image("image/jpeg", "/9j/4AAQ"), image("text/html", "PGI+"), image("image/png", "not base64!"), image("image/png", ""))).put("image")
        val spec = ConversationSpec.fromJson(JSONObject().put("id", "chat-1").put("message", "bak").put("images", images))!!

        assertEquals(listOf(Picture("image/jpeg", "/9j/4AAQ")), spec.pictures)
        assertEquals(10, Picture.listFrom(JSONArray(List(12) { image("image/png", "AAAA") })).size)
        assertEquals(emptyList<Picture>(), Picture.listFrom(null))
    }

    @Test
    fun aMessageCanBeTakenApartAgain() {
        val said = UserMessage("bak", listOf(picture))

        assertEquals("plain text stays plain", "bak", UserMessage("bak").content())
        assertEquals(said, PictureParts.read(message(said)))
        assertEquals(UserMessage("bak"), PictureParts.read(message(UserMessage("bak"))))
    }

    @Test
    fun wordsTakeThePlaceOfAPicture() {
        val plain = message(UserMessage("bak"))
        val pictured = message(UserMessage("bak", listOf(picture)))

        assertSame(plain, PictureParts.inWords(plain))
        assertEquals("bak\n\nIt shows a cat.", PictureParts.inWords(pictured, "It shows a cat.").getString("content"))
        assertTrue("the original keeps it", data in pictured.toString())
    }

    @Test
    fun aPictureCountsAsWhatAModelReadsOfIt() {
        val pictured = message(UserMessage("bak", listOf(picture, picture)))

        assertTrue(pictured.toString().length > 800_000)
        assertTrue(PictureParts.lengthOf(pictured) in 2 * PictureParts.ESTIMATED_CHARS..2 * PictureParts.ESTIMATED_CHARS + 300)
        assertTrue(TokenEstimator.messagesChars(listOf(pictured)) in 2 * PictureParts.ESTIMATED_CHARS..2 * PictureParts.ESTIMATED_CHARS + 100)
        assertEquals(JSONObject().put("role", "user").put("content", "bak").toString().length.toLong(), PictureParts.lengthOf(message(UserMessage("bak"))))
    }
}
