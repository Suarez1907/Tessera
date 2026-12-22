package com.suarez.coder.vps.llm

import com.suarez.coder.llm.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSource
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * Sends a streaming chat-completions request and reads the SSE body line by line.
 *
 * Each line calls [onActivity] (the idle breaker's heartbeat), so slow output counts as progress. A stalled stream
 * fails through the read timeout or the watchdog. A 2xx `text/event-stream` answer is returned as the rebuilt
 * non-streaming JSON in [Http.Result.body], so the caller parses it as before. Any other body (an error, or a
 * provider that ignored `stream`) is returned unchanged.
 */
object OpenAiSseReader {
    /** What the reader itself puts an end to. */
    data class Limits(
        /**
         * An answer that has only been thinking for this many characters is cut there and returned with the thoughts so far.
         * Small models can think for minutes about a step that needed one more look at a file.
         */
        val maxThinkingChars: Int = Int.MAX_VALUE,
        /** Some servers send keep-alive lines while a request is stuck. Those count as progress only this long after the last data. */
        val maxSilenceMs: Long = 300_000L,
    )

    suspend fun read(
        request: Request,
        client: OkHttpClient,
        limits: Limits = Limits(),
        onActivity: () -> Unit = {},
    ): Http.Result =
        withContext(Dispatchers.IO) {
            val call = client.newCall(request)
            val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    val contentType = resp.header("Content-Type")
                    val isSse = contentType?.contains("text/event-stream", ignoreCase = true) == true
                    val body =
                        if (resp.code in 200..299 && isSse) {
                            readSse(resp.body?.source(), limits, onActivity)
                        } else {
                            readWhole(resp.body?.source())
                        }
                    Http.Result(
                        code = resp.code,
                        body = body,
                        contentType = contentType,
                        retryAfter = resp.header("Retry-After"),
                        location = resp.header("Location"),
                        etag = resp.header("ETag"),
                        mcpSessionId = resp.header("Mcp-Session-Id"),
                        rateLimitHeaders =
                            Http.RATE_LIMIT_HEADERS
                                .mapNotNull { name -> resp.header(name)?.let { name.lowercase() to it } }
                                .toMap(),
                    )
                }
            } finally {
                cancelHook?.dispose()
            }
        }

    /** Reads every `data:` event and returns the rebuilt chat-completions JSON text. */
    private fun readSse(
        source: BufferedSource?,
        limits: Limits,
        onActivity: () -> Unit,
    ): String {
        val acc = OpenAiStreamAccumulator()
        if (source == null) return JSONObject().toString()
        var lastDataNs = System.nanoTime()
        while (true) {
            val line = source.readUtf8Line() ?: break
            onActivity()
            val trimmed = line.trim()
            val silentMs = (System.nanoTime() - lastDataNs) / 1_000_000L
            if (!trimmed.startsWith("data:")) {
                if (silentMs > limits.maxSilenceMs) throw SocketTimeoutException("no data for ${silentMs / 1000} s, only keep-alive lines")
                continue
            }
            lastDataNs = System.nanoTime()
            val payload = trimmed.removePrefix("data:").trim()
            if (payload == "[DONE]") break
            val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue
            chunk.optJSONObject("error")?.let { err ->
                throw IOException("LLM stream error: ${err.optString("message").take(200)}")
            }
            acc.add(chunk)
            if (acc.thinkingChars > limits.maxThinkingChars) {
                acc.cutOff()
                break
            }
        }
        return acc.toChatCompletion().toString()
    }

    private fun readWhole(source: BufferedSource?): String {
        if (source == null) return ""
        if (source.request(Http.MAX_BODY_BYTES + 1)) {
            throw IOException("Response body exceeds the ${Http.MAX_BODY_BYTES / (1024 * 1024)} MB limit")
        }
        return source.readUtf8()
    }
}
