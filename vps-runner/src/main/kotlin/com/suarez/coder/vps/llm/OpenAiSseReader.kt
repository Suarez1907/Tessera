package com.suarez.coder.vps.llm

import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Sends a streaming request and reads its answer event by event: SSE lines, or the frames of [AwsEventStream].
 *
 * Whatever arrives calls [onActivity] (the idle breaker's heartbeat), so slow output counts as progress. A stalled stream
 * fails through the read timeout or the watchdog. A streamed 2xx answer is returned as the rebuilt non-streaming
 * chat-completions JSON in [Http.Result.body], so the caller parses it as before. Any other body (an error, or a
 * provider that ignored `stream`) is returned unchanged. A server that fails after its 200 went out reports that inside
 * the stream; the result then has the status it would have sent. Cancelling the caller closes the connection at once.
 */
internal object OpenAiSseReader {
    /** What the reader itself puts an end to. */
    data class Limits(
        /**
         * An answer that has only been thinking for this many characters is cut there and returned with the thoughts so far.
         * Small models can think for minutes about a step that needed one more look at a file.
         */
        val maxThinkingChars: Int = Int.MAX_VALUE,
        /** Some servers send keep-alive lines while a request is stuck. Those count as progress only this long after the last data. */
        val maxSilenceMs: Long = 300_000L,
        /** The end of any answer. At its highest effort a model can think for half an hour, and says little more than that it still does. */
        val maxTotalMs: Long = 3_600_000L,
    )

    suspend fun read(
        request: Request,
        client: OkHttpClient,
        limits: Limits = Limits(),
        /** Sees the reply after each piece of it. */
        onPiece: (OpenAiStreamAccumulator) -> Unit = {},
        format: StreamFormat = StreamFormat.ChatCompletions,
        onActivity: () -> Unit = {},
    ): Http.Result =
        coroutineScope {
            val call = client.newCall(request)
            // Reading blocks its thread, so only closing the connection ends it. The error that causes is nobody's failure.
            val answer = async(Dispatchers.IO) { runCatching { call.execute().use { result(it, limits, onPiece, onActivity, format) } } }
            try {
                answer.await().getOrThrow()
            } catch (e: CancellationException) {
                call.cancel()
                throw e
            }
        }

    private fun result(
        resp: Response,
        limits: Limits,
        onPiece: (OpenAiStreamAccumulator) -> Unit,
        onActivity: () -> Unit,
        format: StreamFormat,
    ): Http.Result {
        val contentType = resp.header("Content-Type")
        val source = resp.body?.source()
        val framed = contentType?.contains(AwsEventStream.CONTENT_TYPE, ignoreCase = true) == true
        val streamed = framed || contentType?.contains("text/event-stream", ignoreCase = true) == true
        val (code, body) =
            if (resp.code in 200..299 && streamed && source != null) {
                Reading(source, limits, onPiece, onActivity, format).answer(resp.code) { if (framed) AwsEventStream.next(source) else nextSseEvent() }
            } else {
                resp.code to readWhole(source)
            }
        return Http.Result(
            code = code,
            body = body,
            contentType = contentType,
            retryAfter = resp.header("Retry-After"),
            location = resp.header("Location"),
            etag = resp.header("ETag"),
            mcpSessionId = resp.header("Mcp-Session-Id"),
            rateLimitHeaders = Http.RATE_LIMIT_HEADERS.mapNotNull { name -> resp.header(name)?.let { name.lowercase() to it } }.toMap(),
        )
    }

    /** One stream while it is read. */
    private class Reading(
        private val source: BufferedSource,
        private val limits: Limits,
        private val onPiece: (OpenAiStreamAccumulator) -> Unit,
        private val onActivity: () -> Unit,
        private val format: StreamFormat,
    ) {
        private val startedNs = System.nanoTime()
        private var lastNewsNs = startedNs

        /** Reads every event and returns the status with the rebuilt chat-completions JSON text. */
        fun answer(
            code: Int,
            next: Reading.() -> JSONObject?,
        ): Pair<Int, String> {
            val acc = OpenAiStreamAccumulator()
            while (true) {
                val event = next() ?: break
                event.opt("error")?.takeIf { it is JSONObject || it is String }?.let { return statusOf(it) to event.toString() }
                val chunk = format.chunkOf(event)
                heard(isNews = chunk != null)
                if (chunk == null) continue
                acc.add(chunk)
                onPiece(acc)
                if (acc.thinkingChars > limits.maxThinkingChars) {
                    acc.cutOff()
                    break
                }
            }
            if (acc.isUnanswered) throw EOFException("the stream ended without an answer")
            return code to format.answer(acc).toString()
        }

        /** The next `data:` line that holds JSON, or null at the end of the stream. */
        fun nextSseEvent(): JSONObject? {
            while (true) {
                val line = source.readUtf8Line()?.trim() ?: return null
                if (!line.startsWith("data:")) {
                    heard(isNews = false)
                    continue
                }
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") return null
                runCatching { JSONObject(payload) }.getOrNull()?.let { return it }
                heard(isNews = true)
            }
        }

        private fun heard(isNews: Boolean) {
            onActivity()
            val now = System.nanoTime()
            if (isNews) lastNewsNs = now
            val silentMs = (now - lastNewsNs) / 1_000_000L
            if (silentMs > limits.maxSilenceMs) throw SocketTimeoutException("no data for ${silentMs / 1000} s, only keep-alive lines")
            val totalMs = (now - startedNs) / 1_000_000L
            if (totalMs > limits.maxTotalMs) throw SocketTimeoutException("no end of the answer after ${totalMs / 1000} s")
        }
    }

    /** The HTTP status that fits an [error] in a stream: the one it names, else what its words say. */
    private fun statusOf(error: Any): Int {
        val named = (error as? JSONObject)?.let { fields -> listOf("code", "status", "status_code").map { fields.optInt(it) }.firstOrNull { it in 400..599 } }
        val words = error.toString()
        return when {
            named != null -> named
            RATE_LIMITED.containsMatchIn(words) -> 429
            BAD_REQUEST.containsMatchIn(words) -> 400
            else -> 500
        }
    }

    private val RATE_LIMITED = Regex("""rate.?limit|too many requests|quota""", RegexOption.IGNORE_CASE)
    private val BAD_REQUEST = Regex("""invalid.?request|bad.?request|context.?length|validation.?exception""", RegexOption.IGNORE_CASE)

    private fun readWhole(source: BufferedSource?): String {
        if (source == null) return ""
        if (source.request(Http.MAX_BODY_BYTES + 1)) {
            throw IOException("Response body exceeds the ${Http.MAX_BODY_BYTES / (1024 * 1024)} MB limit")
        }
        return source.readUtf8()
    }
}
