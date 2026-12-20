package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Live Agent Room HTTP + SSE client. Reuses the same OkHttp + Bearer token pattern as
 * [com.suarez.coder.execution.PersistentVpsRunnerClient].
 */
class AgentRoomClient(
    baseUrl: String,
    private val token: String = "",
    private val http: OkHttpClient = Http.client,
    private val sseHttp: OkHttpClient =
        http
            .newBuilder()
            .readTimeout(65_000L, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build(),
) {
    private var cleanBaseUrl: String = baseUrl.trim().trimEnd('/')
    private val requestHttp = http.newBuilder()
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun currentBaseUrl(): String = cleanBaseUrl

    fun updateBaseUrl(url: String) {
        cleanBaseUrl = url.trim().trimEnd('/')
    }

    suspend fun fetchStatus(): AgentRoomStatusResponse =
        withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/rooms/status")
                    .header("Accept", "application/json")
                    .withAuth()
                    .get()
                    .build()
            val res = Http.execute(req, requestHttp)
            if (res.code !in 200..299) throw AgentRoomException(res.code, res.body)
            AgentRoomJson.parseStatus(res.body)
        }

    suspend fun fetchMessages(
        room: String,
        limit: Int = 50,
    ): AgentRoomMessagesResponse =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(room.trim(), "UTF-8")
            val url = "$cleanBaseUrl/v2/rooms/$encoded/messages?limit=${limit.coerceIn(1, 200)}"
            val req =
                Request
                    .Builder()
                    .url(url)
                    .header("Accept", "application/json")
                    .withAuth()
                    .get()
                    .build()
            val res = Http.execute(req, requestHttp)
            if (res.code !in 200..299) throw AgentRoomException(res.code, res.body)
            AgentRoomJson.parseMessages(res.body)
        }

    suspend fun sendMessage(
        room: String,
        sender: String,
        body: String,
    ): AgentRoomMessage =
        withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(room.trim(), "UTF-8")
            val payload =
                JSONObject()
                    .put("sender", sender.trim())
                    .put("role", "user")
                    .put("body", body)
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/rooms/$encoded/messages")
                    .header("Accept", "application/json")
                    .withAuth()
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()
            val res = Http.execute(req, requestHttp)
            if (res.code !in 200..299) throw AgentRoomException(res.code, res.body)
            val json = JSONObject(res.body)
            AgentRoomJson.parseMessage(json.optJSONObject("message") ?: json)
        }

    /**
     * Opens `GET /v2/rooms/{room}/events?tail=20` as SSE and streams parsed messages.
     * The caller is responsible for cancellation (coroutine scope).
     */
    suspend fun streamEvents(
        room: String,
        tail: Int = 20,
        onMessage: suspend (AgentRoomMessage) -> Unit,
        onEvent: suspend (AgentRoomSseEvent) -> Unit = {},
        onError: suspend (Throwable) -> Unit = {},
        onConnected: suspend () -> Unit = {},
    ) {
        val encoded = URLEncoder.encode(room.trim(), "UTF-8")
        val url = "$cleanBaseUrl/v2/rooms/$encoded/events?tail=${tail.coerceIn(0, 200)}"
        val req =
            Request
                .Builder()
                .url(url)
                .header("Accept", "text/event-stream")
                .header("Cache-Control", "no-cache")
                .withAuth()
                .get()
                .build()

        val call = sseHttp.newCall(req)
        try {
            coroutineScope {
                try {
                    async(Dispatchers.IO) {
                        call.execute().use { resp ->
                            if (!resp.isSuccessful) {
                                val body = resp.body?.string().orEmpty()
                                throw AgentRoomException(resp.code, body)
                            }
                            onConnected()
                            val stream = resp.body?.byteStream() ?: return@use
                            val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
                            val parser = AgentRoomSseParser()
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val line = reader.readLine() ?: break
                                val event = parser.acceptLine(line)
                                if (event != null) {
                                    onEvent(event)
                                    AgentRoomJson.parseSseMessage(event)?.let { onMessage(it) }
                                }
                            }
                            parser.finish()?.let { event ->
                                onEvent(event)
                                AgentRoomJson.parseSseMessage(event)?.let { onMessage(it) }
                            }
                        }
                    }.await()
                } finally {
                    call.cancel()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ioe: IOException) {
            // Caller cancelled: the call.cancel() in finally surfaces as "Socket closed". Treat it as cancellation.
            currentCoroutineContext().ensureActive()
            onError(ioe)
            throw ioe
        } catch (ae: AgentRoomException) {
            onError(ae)
            throw ae
        }
    }

    private fun Request.Builder.withAuth(): Request.Builder =
        apply {
            if (token.isNotBlank()) header("Authorization", "Bearer $token")
        }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

class AgentRoomException(
    val code: Int,
    val body: String,
) : Exception("Agent Room API error ($code): ${body.take(240)}")
