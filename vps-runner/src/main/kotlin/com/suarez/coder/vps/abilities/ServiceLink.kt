package com.suarez.coder.vps.abilities

import com.suarez.coder.vps.VpsLocalTools
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** An MCP server that the user connected: one at an address, or one that this machine starts. */
data class ServiceConfig(
    val name: String,
    val url: String = "",
    /** The value of the Authorization header. */
    val auth: String = "",
    /** More headers, for servers that take their key in one of their own. */
    val headers: Map<String, String> = emptyMap(),
    val command: String = "",
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    /** Only tools that change nothing are offered. */
    val readOnly: Boolean = true,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("name", name)
            .put("url", url)
            .put("auth", auth)
            .put("headers", JSONObject(headers))
            .put("command", command)
            .put("args", JSONArray(args))
            .put("env", JSONObject(env))
            .put("readOnly", readOnly)

    companion object {
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,39}")

        fun fromJson(o: JSONObject): ServiceConfig? {
            val args = o.optJSONArray("args")
            val config =
                ServiceConfig(
                    name = o.optString("name").trim(),
                    url = o.optString("url").trim(),
                    auth = o.optString("auth").trim(),
                    headers = texts(o.optJSONObject("headers")),
                    command = o.optString("command").trim(),
                    args = (0 until (args?.length() ?: 0)).map { args!!.optString(it) },
                    env = texts(o.optJSONObject("env")),
                    readOnly = o.optBoolean("readOnly", true),
                )
            val isWeb = config.url.startsWith("https://") || config.url.startsWith("http://")
            return config.takeIf { NAME.matches(it.name) && (isWeb || it.command.isNotEmpty()) }
        }

        private fun texts(o: JSONObject?): Map<String, String> = o?.keySet().orEmpty().associateWith { o!!.optString(it) }
    }
}

/** What a service said when it refused a request. */
open class ServiceException(
    message: String,
) : IOException(message)

/** The request never reached the service, so it can be sent again without doing anything twice. */
internal class NotTakenException(
    message: String,
) : ServiceException(message)

/** A running connection to an MCP server. */
internal interface ServiceLink : AutoCloseable {
    /** The `result` of the answer. Throws when there is none in time or when the server refuses. */
    fun request(
        method: String,
        params: JSONObject,
        timeoutSec: Long,
    ): JSONObject

    fun notify(method: String)

    val isOpen: Boolean

    companion object {
        private const val PROTOCOL = "2025-06-18"
        private const val HELLO_SEC = 75L

        /** Connects and introduces itself. A server that npx has to download first takes its time. */
        fun open(
            config: ServiceConfig,
            http: OkHttpClient,
            environment: () -> Map<String, String>,
            workdir: File,
        ): ServiceLink {
            val link = if (config.command.isEmpty()) WebLink(config, http) else ProcessLink(config, environment(), workdir)
            try {
                val hello = JSONObject().put("protocolVersion", PROTOCOL).put("capabilities", JSONObject()).put("clientInfo", JSONObject().put("name", "tessera").put("version", "1"))
                val answer = link.request("initialize", hello, HELLO_SEC)
                (link as? WebLink)?.protocol = answer.optString("protocolVersion").ifEmpty { PROTOCOL }
                link.notify("notifications/initialized")
                return link
            } catch (e: Exception) {
                link.close()
                throw e
            }
        }

        fun message(
            method: String,
            params: JSONObject?,
            id: Int?,
        ): JSONObject = JSONObject().put("jsonrpc", "2.0").put("method", method).putOpt("params", params).putOpt("id", id)

        fun resultOf(answer: JSONObject): JSONObject {
            answer.optJSONObject("error")?.let { throw ServiceException(it.optString("message").ifBlank { it.toString() }) }
            return answer.optJSONObject("result") ?: JSONObject()
        }
    }
}

/** Streamable HTTP: every request is a POST, and the answer comes as JSON or as a stream of events. */
private class WebLink(
    private val config: ServiceConfig,
    private val http: OkHttpClient,
) : ServiceLink {
    private val ids = AtomicInteger()

    @Volatile var protocol = ""

    @Volatile private var session = ""

    @Volatile override var isOpen = true
        private set

    override fun request(
        method: String,
        params: JSONObject,
        timeoutSec: Long,
    ): JSONObject {
        val id = ids.incrementAndGet()
        val client = http.newBuilder().callTimeout(timeoutSec, TimeUnit.SECONDS).readTimeout(timeoutSec, TimeUnit.SECONDS).build()
        client.newCall(post(ServiceLink.message(method, params, id))).execute().use { response ->
            response.header("Mcp-Session-Id")?.let { session = it }
            if (!response.isSuccessful) {
                // The server forgot the session, or it is a new one: the next call starts again.
                val why = "HTTP ${response.code} ${response.peekBody(MAX_ERROR_BYTES).string().trim()}".trim()
                if (response.code != 404 && response.code != 400) throw ServiceException(why)
                isOpen = false
                throw NotTakenException(why)
            }
            val body = response.body ?: throw ServiceException("empty answer")
            if (body.contentType()?.subtype != "event-stream") return ServiceLink.resultOf(JSONObject(body.string()))
            val data = StringBuilder()
            while (true) {
                val line = body.source().readUtf8Line()
                if (line != null && line.startsWith("data:")) data.append(line.substring(5).trimStart()).append('\n')
                if (line.isNullOrEmpty()) {
                    val message = data.toString().trim().takeIf { it.startsWith("{") }?.let(::JSONObject)
                    data.clear()
                    if (message != null && message.optInt("id") == id && (message.has("result") || message.has("error"))) return ServiceLink.resultOf(message)
                }
                if (line == null) throw ServiceException("the answer broke off")
            }
        }
    }

    override fun notify(method: String) {
        http.newCall(post(ServiceLink.message(method, null, null))).execute().close()
    }

    private fun post(message: JSONObject): Request {
        val builder = Request.Builder().url(config.url).post(message.toString().toRequestBody(JSON)).header("Accept", "application/json, text/event-stream")
        for ((name, value) in config.headers) builder.header(name, value)
        if (config.auth.isNotEmpty()) builder.header("Authorization", config.auth)
        if (session.isNotEmpty()) builder.header("Mcp-Session-Id", session)
        if (protocol.isNotEmpty()) builder.header("MCP-Protocol-Version", protocol)
        return builder.build()
    }

    override fun close() {
        isOpen = false
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        const val MAX_ERROR_BYTES = 400L
    }
}

/** A server that runs as a process here and speaks over its input and output, one message in each line. */
private class ProcessLink(
    config: ServiceConfig,
    environment: Map<String, String>,
    workdir: File,
) : ServiceLink {
    private val ids = AtomicInteger()
    private val waiting = ConcurrentHashMap<Int, CompletableFuture<JSONObject>>()
    private val lastErrors = ArrayDeque<String>()
    private val process: Process

    init {
        workdir.mkdirs()
        val builder = ProcessBuilder(listOf(config.command) + config.args).directory(workdir)
        // Keys of this machine are not for a program from elsewhere. What it may have stands in its own settings.
        builder.environment().keys.removeAll(VpsLocalTools::isSecretEnvName)
        builder.environment().putAll(environment)
        builder.environment().putAll(config.env)
        process = builder.start()
        thread(isDaemon = true, name = "service-${config.name}") { read() }
        thread(isDaemon = true, name = "service-${config.name}-errors") {
            runCatching {
                process.errorStream.bufferedReader().forEachLine { line ->
                    synchronized(lastErrors) {
                        lastErrors.addLast(line.take(MAX_ERROR_LINE))
                        while (lastErrors.size > MAX_ERROR_LINES) lastErrors.removeFirst()
                    }
                }
            }
        }
    }

    /** A program that is about to end closes its output first. Nobody would answer a request from then on. */
    @Volatile private var hasEnded = false

    override val isOpen: Boolean get() = !hasEnded && process.isAlive

    private fun read() {
        runCatching {
            process.inputStream.bufferedReader().forEachLine { line ->
                val message = line.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return@forEachLine
                if (message.has("method")) answer(message) else waiting.remove(message.optInt("id"))?.complete(message)
            }
        }
        hasEnded = true
        // What it said about its end may still be on the way.
        runCatching { process.waitFor(1, TimeUnit.SECONDS) }
        val why = ServiceException("the program ended. ${errors()}".trim())
        waiting.values.forEach { it.completeExceptionally(why) }
    }

    /** Servers may ask back. Nothing is offered to them, but an answer keeps them from waiting. */
    private fun answer(message: JSONObject) {
        if (!message.has("id")) return
        val reply = JSONObject().put("jsonrpc", "2.0").put("id", message.get("id"))
        if (message.optString("method") == "ping") reply.put("result", JSONObject()) else reply.put("error", JSONObject().put("code", -32_601).put("message", "not supported"))
        runCatching { write(reply) }
    }

    override fun request(
        method: String,
        params: JSONObject,
        timeoutSec: Long,
    ): JSONObject {
        val id = ids.incrementAndGet()
        val answer = CompletableFuture<JSONObject>()
        waiting[id] = answer
        try {
            if (hasEnded) throw NotTakenException("the program ended. ${errors()}".trim())
            write(ServiceLink.message(method, params, id))
            return ServiceLink.resultOf(answer.get(timeoutSec, TimeUnit.SECONDS))
        } catch (_: TimeoutException) {
            throw ServiceException("no answer within $timeoutSec s. ${errors()}".trim())
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: ServiceException) {
            throw e
        } catch (_: IOException) {
            throw NotTakenException("the program ended. ${errors()}".trim())
        } finally {
            waiting.remove(id)
        }
    }

    override fun notify(method: String) = write(ServiceLink.message(method, null, null))

    @Synchronized
    private fun write(message: JSONObject) {
        process.outputStream.write((message.toString() + "\n").toByteArray())
        process.outputStream.flush()
    }

    private fun errors(): String = synchronized(lastErrors) { lastErrors.joinToString("\n") }

    override fun close() {
        process.descendants().forEach { it.destroy() }
        process.destroy()
        if (!runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)) process.destroyForcibly()
    }

    private companion object {
        const val MAX_ERROR_LINES = 8
        const val MAX_ERROR_LINE = 300
    }
}
