package com.suarez.coder.vps.llm

import okio.Buffer
import okio.BufferedSource
import org.json.JSONObject
import java.net.ProtocolException
import java.util.Base64

/**
 * The binary framing AWS puts around the events of a streamed answer. A frame is its length, the length of its headers, a
 * checksum of the two, the headers, a JSON payload and a checksum of everything. TLS guards the bytes, so neither checksum is
 * looked at.
 */
internal object AwsEventStream {
    const val CONTENT_TYPE = "application/vnd.amazon.eventstream"

    private const val FRAME_OVERHEAD = 16
    private const val MAX_FRAME_BYTES = 32 * 1024 * 1024
    private const val STRING_HEADER = 7
    private const val BYTES_HEADER = 6

    /** Bytes that follow a header of each type; the two types with a length of their own are not listed. */
    private val HEADER_BYTES = mapOf(0 to 0, 1 to 0, 2 to 1, 3 to 2, 4 to 4, 5 to 8, 8 to 8, 9 to 16)

    /**
     * The next event, or null at the end of the stream. An event of the model itself arrives packed into `bytes` and comes
     * back unpacked; any other one gets its kind as `type`. A failure reads `{"error":{"type":…,"message":…}}`.
     */
    fun next(source: BufferedSource): JSONObject? {
        if (source.exhausted()) return null
        val total = source.readInt()
        val headersLength = source.readInt()
        if (total !in FRAME_OVERHEAD..MAX_FRAME_BYTES || headersLength !in 0..total - FRAME_OVERHEAD) throw ProtocolException("broken event frame")
        source.skip(4)
        val headers = headersOf(source, headersLength.toLong())
        val payload = runCatching { JSONObject(source.readUtf8((total - headersLength - FRAME_OVERHEAD).toLong())) }.getOrElse { JSONObject() }
        source.skip(4)
        (headers[":exception-type"] ?: headers[":error-code"])?.let { kind ->
            val message = payload.optString("message").ifEmpty { headers[":error-message"].orEmpty() }
            return JSONObject().put("error", JSONObject().put("type", kind).put("message", message))
        }
        val packed = payload.optString("bytes")
        if (packed.isNotEmpty()) return JSONObject(String(Base64.getDecoder().decode(packed)))
        return payload.put("type", headers[":event-type"].orEmpty())
    }

    private fun headersOf(
        source: BufferedSource,
        length: Long,
    ): Map<String, String> {
        val block = Buffer().also { source.readFully(it, length) }
        val headers = HashMap<String, String>()
        while (!block.exhausted()) {
            val name = block.readUtf8((block.readByte().toInt() and 0xFF).toLong())
            when (val type = block.readByte().toInt()) {
                STRING_HEADER -> headers[name] = block.readUtf8((block.readShort().toInt() and 0xFFFF).toLong())
                BYTES_HEADER -> block.skip((block.readShort().toInt() and 0xFFFF).toLong())
                else -> block.skip((HEADER_BYTES[type] ?: throw ProtocolException("unknown header type $type in an event frame")).toLong())
            }
        }
        return headers
    }
}
