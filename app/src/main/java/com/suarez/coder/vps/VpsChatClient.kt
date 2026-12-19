package com.suarez.coder.vps

import com.suarez.coder.llm.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/** A conversational session on the VPS, as listed by `GET /v2/chat/sessions`. */
data class VpsChatSession(
    val id: String,
    val title: String? = null,
    val repo: String? = null,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/** One stored message of a session. [role] is `user`, `assistant`, `system` or `tool`. */
data class VpsChatMessage(
    val id: String,
    val role: String,
    val content: String,
    val createdAtMs: Long = 0L,
)

/** Response of `GET /v2/chat/sessions/{id}`. */
data class VpsChatSessionDetail(
    val session: VpsChatSession,
    val messages: List<VpsChatMessage> = emptyList(),
)

/** One typed event from the SSE stream of `POST /v2/chat/sessions/{id}/messages`. */
sealed interface VpsChatEvent {
    data class Thinking(
        val text: String,
    ) : VpsChatEvent

    /** [arguments] is the raw JSON text of the tool arguments. */
    data class ToolCall(
        val name: String,
        val arguments: String,
    ) : VpsChatEvent

    data class ToolResult(
        val name: String,
        val ok: Boolean,
        val output: String,
    ) : VpsChatEvent

    data class AssistantMessage(
        val text: String,
    ) : VpsChatEvent

    data class JobStarted(
        val jobId: String,
    ) : VpsChatEvent

    data class Error(
        val message: String,
    ) : VpsChatEvent

    /** Last event of a turn. The stream is complete after this event. */
    object Done : VpsChatEvent
}

/** Result of one message turn, built from the events of its stream. */
data class VpsChatTurnResponse(
    val sessionId: String,
    /** Text of the last `assistant_message` event, or null when the turn produced none. */
    val assistantMessage: String? = null,
    /** Id of the last `job_started` event, or null when the turn started no job. */
    val jobId: String? = null,
)

/**
 * Failure of a chat API call. [httpCode] is set for non-2xx responses and null for stream or
 * payload failures. A transport failure is thrown as the original [java.io.IOException].
 */
class VpsChatException(
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * HTTP + SSE client for the conversational `/v2/chat/sessions` API. Uses the same OkHttp and
 * Bearer token pattern as [AgentRoomClient]. Suspend functions run on [Dispatchers.IO].
 */
class VpsChatClient(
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
    /** Current value of the `browserStealthEnabled` setting, read on every [createSession] call. */
    private val browserStealthEnabled: () -> Boolean = { true },
) {
    private val cleanBaseUrl: String = baseUrl.trim().trimEnd('/')

    /**
     * `POST /v2/chat/sessions`. Blank [title] and [repo] are omitted from the body. The body always
     * carries `"browserStealth"` with the current setting (default true).
     */
    suspend fun createSession(
        title: String? = null,
        repo: String? = null,
    ): VpsChatSession =
        withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url(sessionsUrl())
                    .apiHeaders("application/json")
                    .post(VpsChatJson.createSessionBody(title, repo, browserStealthEnabled()).toRequestBody(JSON_MEDIA))
                    .build()
            val json = VpsChatJson.parseObject(execute(req).body)
            VpsChatJson.parseSession(json.optJSONObject("session") ?: json)
        }

    /** `GET /v2/chat/sessions`. */
    suspend fun listSessions(): List<VpsChatSession> =
        withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url(sessionsUrl())
                    .apiHeaders("application/json")
                    .get()
                    .build()
            VpsChatJson.parseSessionList(execute(req).body)
        }

    /** `GET /v2/chat/sessions/{sessionId}`. The id is percent-encoded as one path segment. */
    suspend fun getSession(sessionId: String): VpsChatSessionDetail =
        withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url(sessionUrl(sessionId))
                    .apiHeaders("application/json")
                    .get()
                    .build()
            VpsChatJson.parseSessionDetail(execute(req).body)
        }

    /**
     * `POST /v2/chat/sessions/{sessionId}/messages` with an SSE response. Each parsed event goes
     * to [onEvent] on an IO thread, in stream order. An `error` event is delivered to [onEvent]
     * and then thrown as [VpsChatException]. A stream that ends without `done` also throws.
     * Cancelling the coroutine cancels the HTTP call.
     */
    suspend fun sendMessage(
        sessionId: String,
        message: String,
        onEvent: (VpsChatEvent) -> Unit,
    ): VpsChatTurnResponse {
        require(message.isNotBlank()) { "message must not be blank" }
        val job = currentCoroutineContext()[Job]
        val req =
            Request
                .Builder()
                .url(sessionUrl(sessionId, "messages"))
                .apiHeaders("text/event-stream")
                .header("Cache-Control", "no-cache")
                .post(VpsChatJson.sendMessageBody(message).toRequestBody(JSON_MEDIA))
                .build()
        val call = sseHttp.newCall(req)
        val cancelHandle =
            job?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }

        return try {
            withContext(Dispatchers.IO) {
                call.execute().use { resp ->
                    val body = resp.body
                    if (!resp.isSuccessful) {
                        throw httpError(resp.code, body?.string().orEmpty())
                    }
                    if (body == null) throw VpsChatException("Chat stream had no body", httpCode = resp.code)

                    val events = mutableListOf<VpsChatEvent>()
                    var done = false
                    fun deliver(raw: AgentRoomSseEvent): Boolean {
                        val event = VpsChatJson.parseEvent(raw) ?: return false
                        events += event
                        onEvent(event)
                        if (event is VpsChatEvent.Error) throw VpsChatException("Chat stream error: ${event.message}")
                        return event == VpsChatEvent.Done
                    }

                    val reader = BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8))
                    val parser = AgentRoomSseParser()
                    while (!done) {
                        currentCoroutineContext().ensureActive()
                        val line = reader.readLine() ?: break
                        val raw = parser.acceptLine(line) ?: continue
                        done = deliver(raw)
                    }
                    if (!done) parser.finish()?.let { done = deliver(it) }
                    if (!done) throw VpsChatException("Chat stream ended before a done event")

                    VpsChatTurnResponse(
                        sessionId = sessionId,
                        assistantMessage = events.filterIsInstance<VpsChatEvent.AssistantMessage>().lastOrNull()?.text,
                        jobId = events.filterIsInstance<VpsChatEvent.JobStarted>().lastOrNull()?.jobId,
                    )
                }
            }
        } finally {
            cancelHandle?.dispose()
            if (!call.isCanceled()) call.cancel()
        }
    }

    private suspend fun execute(req: Request): Http.Result {
        val res = Http.execute(req, http)
        if (res.code !in 200..299) throw httpError(res.code, res.body)
        return res
    }

    private fun httpError(
        code: Int,
        body: String,
    ): VpsChatException = VpsChatException("Chat API error ($code): ${body.take(240)}", httpCode = code)

    private fun sessionsUrl(): HttpUrl = baseUrlBuilder().addPathSegment("sessions").build()

    private fun sessionUrl(
        sessionId: String,
        vararg more: String,
    ): HttpUrl {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        return baseUrlBuilder()
            .addPathSegment("sessions")
            .addPathSegment(sessionId)
            .apply { more.forEach(::addPathSegment) }
            .build()
    }

    private fun baseUrlBuilder(): HttpUrl.Builder =
        cleanBaseUrl
            .toHttpUrl()
            .newBuilder()
            .addPathSegment("v2")
            .addPathSegment("chat")

    private fun Request.Builder.apiHeaders(accept: String): Request.Builder =
        apply {
            header("Accept", accept)
            if (token.isNotBlank()) header("Authorization", "Bearer $token")
        }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}

/**
 * Pure JSON and SSE mapping for the chat API. No network or Android dependency, so the wire
 * format can be tested directly.
 */
object VpsChatJson {
    /**
     * `{"title": ..., "repo": ..., "browserStealth": ...}` with blank or null title and repo left out.
     * [browserStealth] is written only when non-null, so callers that omit it keep the old body.
     */
    fun createSessionBody(
        title: String?,
        repo: String?,
        browserStealth: Boolean? = null,
    ): String {
        val json = JSONObject()
        title?.trim()?.takeIf { it.isNotEmpty() }?.let { json.put("title", it) }
        repo?.trim()?.takeIf { it.isNotEmpty() }?.let { json.put("repo", it) }
        browserStealth?.let { json.put("browserStealth", it) }
        return json.toString()
    }

    /** `{"message": ...}`. The text is sent unchanged. */
    fun sendMessageBody(message: String): String = JSONObject().put("message", message).toString()

    /** Accepts a bare array or `{"sessions": [...]}`. */
    fun parseSessionList(body: String): List<VpsChatSession> =
        parse {
            val array =
                if (body.trimStart().startsWith("[")) {
                    JSONArray(body)
                } else {
                    JSONObject(body).optJSONArray("sessions") ?: JSONArray()
                }
            (0 until array.length()).map { parseSession(array.getJSONObject(it)) }
        }

    /** Accepts a bare session object or `{"session": {...}}`. */
    fun parseSession(json: JSONObject): VpsChatSession {
        val id = json.optString("id").trim()
        if (id.isEmpty()) throw VpsChatException("Chat session has no id")
        return VpsChatSession(
            id = id,
            title = json.optNullableString("title"),
            repo = json.optNullableString("repo"),
            createdAtMs = json.optLong("createdAtMs", 0L).coerceAtLeast(0L),
            updatedAtMs = json.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
        )
    }

    /** Reads `{"session": {...}, "messages": [...]}`. A flat session object also works. */
    fun parseSessionDetail(body: String): VpsChatSessionDetail =
        parse {
            val json = JSONObject(body)
            val session = parseSession(json.optJSONObject("session") ?: json)
            val messages = json.optJSONArray("messages") ?: JSONArray()
            VpsChatSessionDetail(
                session = session,
                messages = (0 until messages.length()).map { parseMessage(messages.getJSONObject(it)) },
            )
        }

    fun parseMessage(json: JSONObject): VpsChatMessage =
        VpsChatMessage(
            id = json.optString("id").trim(),
            role = json.optString("role").trim(),
            content = json.optString("content"),
            createdAtMs = json.optLong("createdAtMs", 0L).coerceAtLeast(0L),
        )

    /**
     * Maps one SSE frame to a [VpsChatEvent]. Returns null for names outside the contract, so
     * new server events do not break older clients. Throws [VpsChatException] when the data of a
     * known event is not valid JSON. An `error` event whose data is plain text uses that text as
     * its message.
     */
    fun parseEvent(event: AgentRoomSseEvent): VpsChatEvent? =
        when (event.event) {
            "thinking" -> VpsChatEvent.Thinking(eventJson(event).optString("text"))
            "tool_call" -> {
                val json = eventJson(event)
                VpsChatEvent.ToolCall(
                    name = json.optString("name").trim(),
                    arguments = json.opt("arguments")?.toString() ?: "{}",
                )
            }
            "tool_result" -> {
                val json = eventJson(event)
                VpsChatEvent.ToolResult(
                    name = json.optString("name").trim(),
                    ok = json.optBoolean("ok", true),
                    output = json.optString("output"),
                )
            }
            "assistant_message" -> VpsChatEvent.AssistantMessage(eventJson(event).optString("text"))
            "job_started" -> {
                val jobId = eventJson(event).optString("jobId").trim()
                if (jobId.isEmpty()) throw VpsChatException("job_started event has no jobId")
                VpsChatEvent.JobStarted(jobId)
            }
            "error" -> {
                val message =
                    runCatching { JSONObject(event.data).optString("message") }
                        .getOrNull()
                        ?.takeIf { it.isNotEmpty() }
                        ?: event.data.ifEmpty { "unknown error" }
                VpsChatEvent.Error(message)
            }
            "done" -> VpsChatEvent.Done
            else -> null
        }

    private fun eventJson(event: AgentRoomSseEvent): JSONObject {
        if (event.data.isBlank()) return JSONObject()
        return parse { JSONObject(event.data) }
    }

    private inline fun <T> parse(block: () -> T): T =
        try {
            block()
        } catch (e: JSONException) {
            throw VpsChatException("Malformed chat API payload: ${e.message}", cause = e)
        }

    /** Parses a top-level JSON object body, mapping a JSON error to [VpsChatException]. */
    fun parseObject(body: String): JSONObject = parse { JSONObject(body) }

    private fun JSONObject.optNullableString(name: String): String? =
        if (!has(name) || isNull(name)) null else optString(name).trim().takeIf { it.isNotEmpty() }
}
