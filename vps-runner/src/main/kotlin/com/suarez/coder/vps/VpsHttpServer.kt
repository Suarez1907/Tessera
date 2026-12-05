package com.suarez.coder.vps

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.Executors

/**
 * JDK 17 yerleşik `com.sun.net.httpserver.HttpServer` üzerinde `/v2/jobs*` HTTP + SSE sunucusu.
 * Ağır framework (Ktor/Spring/Netty) yok; iş motoru coroutine/thread pool üzerinde koşar.
 *
 * Sözleşme `PersistentVpsRunnerClient` ile birebir uyumludur:
 *  - `GET  /health`, `/v2/health`, `/v2/jobs/health`
 *        → `{"ok":true,"mode":"vps_persistent","engine":"kotlin_core","version":4,"activeJobs":N,"installedTools":[...]}`
 *  - `POST /v2/jobs`                      → `{"jobId":...,"status":"queued","branch":...}` (`baseBranch=main` OK; `newBranch=main/master` → 400)
 *  - `GET  /v2/jobs/{id}/events`          → `id: N\nevent: ...\ndata: ...\n\n` + `Last-Event-ID` replay + `: keepalive`
 *  - `POST /v2/jobs/{id}/control`         → `pause` / `resume` / `cancel`
 */
class VpsHttpServer(
    private val requestedPort: Int = DEFAULT_PORT,
    private val host: String = DEFAULT_HOST,
    private val token: String = "",
    private val engine: VpsJobEngine,
    private val keepAliveMs: Long = 10_000L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val envProvider: (String) -> String? = System::getenv,
) {
    val registry = VpsJobRegistry()

    private var server: HttpServer? = null
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "vps-http").apply { isDaemon = false }
    }

    /** Gerçekte bağlanılan port (port 0 istenmişse OS'un atadığı port). */
    val port: Int get() = server?.address?.port ?: requestedPort

    fun start() {
        VpsToolkitProbe.installedTools()
        val s = HttpServer.create(InetSocketAddress(host, requestedPort), 0)
        s.createContext("/health") { exchange -> handleHealthAlias(exchange) }
        s.createContext("/v2/health") { exchange -> handleHealthAlias(exchange) }
        s.createContext("/v2/jobs") { exchange -> handleSafely(exchange) }
        s.executor = executor
        s.start()
        server = s
    }

    fun stop() {
        server?.stop(0)
        server = null
        executor.shutdownNow()
        scope.cancel()
    }

    private fun handleSafely(exchange: HttpExchange) {
        try {
            route(exchange)
        } catch (_: IOException) {
            // İstemci koptu (SSE kapatma / 5G handoff): sessizce temizle.
        } catch (t: Throwable) {
            runCatching { sendJson(exchange, 500, JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName)) }
        } finally {
            exchange.close()
        }
    }

    private fun route(exchange: HttpExchange) {
        val path = exchange.requestURI.path.trimEnd('/')
        if (!authorized(exchange)) {
            sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "Geçersiz veya eksik Bearer token"))
            return
        }
        when {
            path == "/v2/jobs/health" && exchange.requestMethod == "GET" -> health(exchange)
            path == "/v2/jobs" && exchange.requestMethod == "POST" -> createJob(exchange)
            else -> {
                val events = EVENTS_PATH.matchEntire(path)
                val control = CONTROL_PATH.matchEntire(path)
                when {
                    events != null && exchange.requestMethod == "GET" ->
                        streamEvents(exchange, decode(events.groupValues[1]))
                    control != null && exchange.requestMethod == "POST" ->
                        control(exchange, decode(control.groupValues[1]))
                    else -> sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta: $path"))
                }
            }
        }
    }

    private fun authorized(exchange: HttpExchange): Boolean {
        if (token.isBlank()) return true
        return exchange.requestHeaders.getFirst("Authorization") == "Bearer $token"
    }

    private fun handleHealthAlias(exchange: HttpExchange) {
        try {
            if (!authorized(exchange)) {
                sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "Geçersiz veya eksik Bearer token"))
                return
            }
            if (exchange.requestMethod != "GET") {
                sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta"))
                return
            }
            health(exchange)
        } catch (_: IOException) {
        } catch (t: Throwable) {
            runCatching { sendJson(exchange, 500, JSONObject().put("ok", false).put("error", t.message ?: t.javaClass.simpleName)) }
        } finally {
            exchange.close()
        }
    }

    private fun health(exchange: HttpExchange) {
        val tools = org.json.JSONArray()
        VpsToolkitProbe.installedTools().forEach { tools.put(it) }
        sendJson(
            exchange, 200,
            JSONObject()
                .put("ok", true)
                .put("mode", "vps_persistent")
                .put("engine", "kotlin_core")
                .put("version", 4)
                .put("activeJobs", registry.activeJobCount())
                .put("installedTools", tools),
        )
    }

    private fun createJob(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val obj = runCatching { JSONObject(body) }.getOrNull()
        if (obj == null) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Geçersiz JSON gövdesi"))
            return
        }
        val jobId = "job-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val spec = VpsJobSpec.fromJson(obj, jobId, envProvider)
        if (spec.repo.isBlank()) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "repo alanı zorunlu"))
            return
        }
        // Kırmızı çizgi: main'e doğrudan yazılamaz; ancak main'den güvenli feat/evo/fix dalına
        // branching + Draft PR serbesttir (baseBranch=main kabul). newBranch main/master olamaz.
        if (isMain(spec.newBranch) || isMaster(spec.newBranch)) {
            sendJson(
                exchange, 400,
                JSONObject().put("ok", false).put("error", "KIRMIZI ÇİZGİ: main/master dalına doğrudan iş açılamaz (blockMain=true, allowAutoMerge=false)"),
            )
            return
        }
        val job = registry.create(spec, jobId)
        job.coroutine = scope.launch {
            job.status = "running"
            job.emit("status", JSONObject().put("message", "İş başladı: ${spec.repo}@${spec.baseBranch} → ${spec.newBranch}"))
            val ctx = VpsJobContext(job, registry)
            try {
                engine.run(ctx)
                registry.finish(job, "completed", JSONObject().put("summary", "İş tamamlandı."))
            } catch (ce: CancellationException) {
                registry.finish(job, "cancelled", JSONObject().put("message", "İş iptal edildi."))
            } catch (t: Throwable) {
                val safeMsg = VpsLocalTools.maskSecret(t.message ?: t.javaClass.simpleName, spec.githubToken)
                registry.finish(job, "error", JSONObject().put("message", safeMsg))
            } finally {
                spec.wipeSecrets()
            }
        }
        sendJson(exchange, 200, JSONObject().put("jobId", jobId).put("status", job.status).put("branch", spec.newBranch))
    }

    private fun streamEvents(exchange: HttpExchange, jobId: String) {
        val job = registry.jobs[jobId]
        if (job == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı: $jobId"))
            return
        }
        var lastId = exchange.requestHeaders.getFirst("Last-Event-ID")?.trim()?.toLongOrNull() ?: 0L
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-cache")
        exchange.responseHeaders.add("Connection", "keep-alive")
        exchange.responseHeaders.add("X-Accel-Buffering", "no")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody.bufferedWriter(Charsets.UTF_8)
        try {
            while (true) {
                val batch: List<VpsJobRegistry.StoredEvent>
                synchronized(job.monitor) {
                    // Tek bekleme: keepalive periyodunda uyanıp boş tura düşer (yorum satırı gönderilir).
                    if (job.events.none { it.id > lastId } && !job.terminal) {
                        job.monitor.wait(keepAliveMs)
                    }
                    batch = job.events.filter { it.id > lastId }
                }
                if (batch.isEmpty()) {
                    if (job.terminal) break
                    out.write(": keepalive\n\n")
                    out.flush()
                    continue
                }
                for (evt in batch) {
                    out.write("id: ${evt.id}\nevent: ${evt.type}\ndata: ${evt.data}\n\n")
                    lastId = evt.id
                }
                out.flush()
                if (batch.any { it.terminal }) break
            }
        } catch (_: IOException) {
            // İstemci düştü; Last-Event-ID ile yeniden bağlanacak.
        } finally {
            runCatching { out.close() }
        }
    }

    private fun control(exchange: HttpExchange, jobId: String) {
        val job = registry.jobs[jobId]
        if (job == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı: $jobId"))
            return
        }
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val action = runCatching { JSONObject(body).optString("action") }.getOrNull().orEmpty()
        val outcome = registry.control(job, action)
        val code = when {
            outcome.ok -> 200
            action.isBlank() || action.trim().lowercase() !in setOf("pause", "resume", "cancel") -> 400
            else -> 409
        }
        sendJson(
            exchange, code,
            JSONObject()
                .put("ok", outcome.ok)
                .put("action", action)
                .put("status", outcome.status)
                .put("message", outcome.message),
        )
    }

    private fun sendJson(exchange: HttpExchange, code: Int, obj: JSONObject) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun decode(raw: String): String = URLDecoder.decode(raw, "UTF-8")

    private fun isMain(branch: String): Boolean {
        val b = branch.trim().removePrefix("refs/heads/")
        return b.equals("main", ignoreCase = true)
    }

    private fun isMaster(branch: String): Boolean {
        val b = branch.trim().removePrefix("refs/heads/")
        return b.equals("master", ignoreCase = true)
    }

    companion object {
        const val DEFAULT_PORT = 8788
        const val DEFAULT_HOST = "0.0.0.0"
        private val EVENTS_PATH = Regex("^/v2/jobs/([^/]+)/events$")
        private val CONTROL_PATH = Regex("^/v2/jobs/([^/]+)/control$")
    }
}
