package com.suarez.coder.vps.llm

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.ProtocolException
import java.util.Base64

class AwsEventStreamTest {
    companion object {
        /** One frame, as https://docs.aws.amazon.com/AmazonS3/latest/API/RESTSelectObjectAppendix.html describes it. The checksums are left empty. */
        fun frame(
            payload: String,
            vararg headers: Pair<String, String>,
        ): ByteArray {
            val head = Buffer()
            for ((name, value) in headers) {
                head.writeByte(name.length).writeUtf8(name).writeByte(7)
                head.writeShort(value.length).writeUtf8(value)
            }
            // One header of a fixed length, which nobody asks for.
            head.writeByte(5).writeUtf8(":date").writeByte(8).writeLong(1L)
            val body = Buffer().writeUtf8(payload)
            val frame = Buffer().writeInt((16 + head.size + body.size).toInt()).writeInt(head.size.toInt()).writeInt(0)
            frame.writeAll(head)
            frame.writeAll(body)
            return frame.writeInt(0).readByteArray()
        }

        /** [event] the way Bedrock sends an event of a Claude stream. */
        fun packed(event: String): ByteArray = frame("""{"bytes":"${Base64.getEncoder().encodeToString(event.toByteArray())}","p":"abc"}""", ":event-type" to "chunk", ":message-type" to "event")
    }

    @Test
    fun framesAreReadOneAfterAnother() {
        val source =
            Buffer()
                .write(packed("""{"type":"message_start","message":{"id":"ş"}}"""))
                .write(frame("""{"contentBlockIndex":0}""", ":event-type" to "contentBlockStop"))
        assertEquals("ş", AwsEventStream.next(source)!!.getJSONObject("message").getString("id"))
        assertEquals("contentBlockStop", AwsEventStream.next(source)!!.getString("type"))
        assertNull(AwsEventStream.next(source))
    }

    /** The end of an answer as `converse-stream` of Bedrock sent it. */
    @Test
    fun realFramesAreRead() {
        val recorded =
            "AAAAtwAAAFHbqWoPCzpldmVudC10eXBlBwALbWVzc2FnZVN0b3ANOmNvbnRlbnQtdHlwZQcAEGFwcGxpY2F0aW9uL2pzb24NOm1lc3NhZ2UtdHlwZQcABWV2ZW50eyJwIjoiYWJjZGVmZ2hpamts" +
                "bW5vcHFyc3R1dnd4eXpBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZWjAxIiwic3RvcFJlYXNvbiI6ImVuZF90dXJuIn3gYYGd" to
                "AAAA7QAAAE4kArCQCzpldmVudC10eXBlBwAIbWV0YWRhdGENOmNvbnRlbnQtdHlwZQcAEGFwcGxpY2F0aW9uL2pzb24NOm1lc3NhZ2UtdHlwZQcABWV2ZW50eyJtZXRyaWNzIjp7ImxhdGVuY3lN" +
                "cyI6NTIxM30sInAiOiJhYmNkZWZnaGlqa2xtbm9wcXIiLCJ1c2FnZSI6eyJpbnB1dFRva2VucyI6MTIwLCJvdXRwdXRUb2tlbnMiOjE1NjksInNlcnZlclRvb2xVc2FnZSI6e30sInRvdGFsVG9r" +
                "ZW5zIjoxNjg5fX0ZOe9/"
        val source = Buffer().write(Base64.getDecoder().decode(recorded.first)).write(Base64.getDecoder().decode(recorded.second))
        val stop = AwsEventStream.next(source)!!
        assertEquals("messageStop end_turn", "${stop.getString("type")} ${stop.getString("stopReason")}")
        assertEquals(1_569, AwsEventStream.next(source)!!.getJSONObject("usage").getInt("outputTokens"))
        assertNull(AwsEventStream.next(source))
    }

    @Test
    fun aFailureInTheStreamIsAnError() {
        val source =
            Buffer()
                .write(frame("""{"message":"Too many tokens"}""", ":exception-type" to "throttlingException", ":message-type" to "exception"))
                .write(frame("", ":error-code" to "InternalError", ":error-message" to "Try again"))
        val first = AwsEventStream.next(source)!!.getJSONObject("error")
        assertEquals("throttlingException: Too many tokens", "${first.getString("type")}: ${first.getString("message")}")
        assertEquals("Try again", AwsEventStream.next(source)!!.getJSONObject("error").getString("message"))
    }

    @Test
    fun somethingElseThanFramesIsNoticed() {
        assertThrows(ProtocolException::class.java) { AwsEventStream.next(Buffer().writeUtf8("<html>502 Bad Gateway</html>")) }
    }
}
