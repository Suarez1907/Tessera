package com.suarez.coder.execution

import com.suarez.coder.llm.Http
import kotlinx.coroutines.delay
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Build, cloud-tool and snapshot entry points. GitHub Actions is the default.
 * The hot sandbox is optional and falls back without blocking the user.
 */
data class ExecResult(
    val backendId: String,
    val ok: Boolean,
    val output: String,
    val artifacts: List<String> = emptyList(),
    val notice: String? = null,
    val elapsedMs: Long? = null,
)

interface ExecutionBackend {
    val id: String
    suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult
    suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String): ExecResult
    suspend fun captureVisualSnapshots(repo: String, branch: String): ExecResult
}

class GitHubActionsBackend(
    private val dispatch: suspend (String, String, String) -> String = { repo, branch, command ->
        "GitHub Actions: $repo@$branch · $command"
    },
) : ExecutionBackend {
    override val id = "github"

    override suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult =
        ExecResult(id, true, dispatch(repo, branch, command))

    override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String): ExecResult =
        ExecResult(id, true, dispatch("", "", "run_cloud_tool $tool $scriptPath $outputDir"))

    override suspend fun captureVisualSnapshots(repo: String, branch: String): ExecResult =
        ExecResult(id, true, dispatch(repo, branch, "visual-snapshots"))
}

data class SandboxResponse(val code: Int, val body: String, val elapsedMs: Long = 0)

fun interface SandboxHttp {
    suspend fun request(method: String, url: String, token: String, body: String?, timeoutMs: Long): SandboxResponse
}

class HotSandboxBackend(
    private val baseUrl: String,
    private val token: String,
    private val http: SandboxHttp,
    private val fallback: ExecutionBackend,
    private val wakeUrl: String = "",
    private val wakePollIntervalMs: Long = WAKE_POLL_INTERVAL_MS,
    private val wakeMaxWaitMs: Long = WAKE_MAX_WAIT_MS,
    private val onUrlUpdated: (String) -> Unit = {},
) : ExecutionBackend {
    override val id = "sandbox"
    private var activeBaseUrl: String = baseUrl

    data class Health(val ok: Boolean, val elapsedMs: Long)

    suspend fun health(): Health = runCatching {
        val res = http.request("GET", endpoint("/health"), token, null, 2_000)
        Health(res.code in 200..299, res.elapsedMs)
    }.getOrDefault(Health(false, 2_000))

    suspend fun pingLabel(): String {
        val h = ensureAwakeAndHealthy()
        return if (h.ok) "Bağlantıyı Test Et · ${h.elapsedMs} ms" else "Erişilemedi · GitHub Actions"
    }

    override suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult =
        remote("build", """{"repo":"$repo","branch":"$branch","command":${json(command)}}""") {
            fallback.runBuildAndTest(repo, branch, command)
        }

    override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String): ExecResult =
        remote("tool", """{"tool":${json(tool)},"script":${json(scriptPath)},"output":${json(outputDir)}}""") {
            fallback.runCloudTool(tool, scriptPath, outputDir)
        }

    override suspend fun captureVisualSnapshots(repo: String, branch: String): ExecResult =
        remote("snapshots", """{"repo":"$repo","branch":"$branch","kind":"snapshots"}""") {
            fallback.captureVisualSnapshots(repo, branch)
        }

    /**
     * Kısa VPS araması (uyandırma YOK, 4 sn bütçe): soğuk VPS'i uyandırmaya çalışmaz, erişilemezse null döner
     * ki çağıran GitHub API'ye düşsün. [path] verilirse sembol sorgusu o dosyaya sınırlanır.
     */
    suspend fun searchCode(repo: String, query: String): ExecResult? =
        shortRemote("/v1/search", """{"repo":${json(repo)},"query":${json(query)}}""")

    /** Sıcak VPS sembol sorgusu (uyandırma YOK, 4 sn bütçe). Erişilemezse null. */
    suspend fun querySymbols(repo: String, symbol: String, path: String? = null): ExecResult? =
        shortRemote("/v1/symbols", """{"repo":${json(repo)},"symbol":${json(symbol)}""" +
            (path?.let { ""","path":${json(it)}""" } ?: "") + "}")

    /** Release APK derlemesi: uyandırma + 240 sn bütçe. Erişilemezse null (GitHub Actions fallback). */
    suspend fun buildApk(repo: String, branch: String): ExecResult? =
        longRemote("/v1/apk", """{"repo":${json(repo)},"branch":${json(branch)},"command":"gradlew assembleRelease"}""", APK_TIMEOUT_MS)

    /** lint/codemod/mutation gibi araç işleri: uyandırma + uzun bütçe. Erişilemezse null. */
    suspend fun runJob(kind: String, args: String): ExecResult? =
        longRemote("/v1/jobs", """{"kind":${json(kind)},"args":${json(args)}}""", JOB_TIMEOUT_MS)

    /**
     * Hızlı ön kontrol: değişen dosya içeriklerini ve derleme/test komutunu tek JSON gövdede /v1/jobs'a yollar.
     * VPS yanıt verirse (geçti veya hata buldu) ExecResult döner; uyandırılamaz/erişilemezse null (GitHub Actions fallback).
     */
    suspend fun runQuickCheck(repo: String, branch: String, command: String, files: Map<String, String>): ExecResult? {
        val filesJson = files.entries.joinToString(",") { (k, v) -> "${json(k)}:${json(v)}" }
        val payload = """{"kind":"quickcheck","repo":${json(repo)},"branch":${json(branch)},"command":${json(command)},"files":{$filesJson}}"""
        return longRemote("/v1/jobs", payload, JOB_TIMEOUT_MS)
    }

    private suspend fun shortRemote(path: String, payload: String): ExecResult? {
        if (!health().ok) return null
        val res = runCatching { http.request("POST", endpoint(path), token, payload, SHORT_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return ExecResult(id, true, res.body.ifBlank { path }, elapsedMs = res.elapsedMs)
    }

    private suspend fun longRemote(path: String, payload: String, timeoutMs: Long): ExecResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val res = runCatching { http.request("POST", endpoint(path), token, payload, timeoutMs) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return ExecResult(id, true, res.body.ifBlank { path }, elapsedMs = h.elapsedMs)
    }

    private suspend fun ensureAwakeAndHealthy(): Health {
        var h = health()
        if (!h.ok && wakeUrl.isNotBlank()) {
            val wakeRes = runCatching {
                http.request("POST", wakeUrl.trim(), token, "{}", WAKE_TIMEOUT_MS)
            }.getOrNull()
            wakeRes?.body?.let(::parseWakeUrl)?.let {
                activeBaseUrl = it
                onUrlUpdated(it)
            }
            val deadline = System.currentTimeMillis() + wakeMaxWaitMs
            while (!h.ok) {
                h = health()
                if (h.ok) break
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                delay(minOf(wakePollIntervalMs, remaining))
            }
        }
        return h
    }

    private suspend fun remote(kind: String, payload: String, fallbackCall: suspend () -> ExecResult): ExecResult {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) {
            val fb = fallbackCall()
            return fb.copy(notice = FAILOVER)
        }
        val res = runCatching { http.request("POST", endpoint("/v1/jobs"), token, payload, JOB_TIMEOUT_MS) }.getOrNull()
        if (res == null || res.code !in 200..299) {
            val fb = fallbackCall()
            return fb.copy(notice = FAILOVER)
        }
        return ExecResult(id, true, res.body.ifBlank { kind }, elapsedMs = h.elapsedMs)
    }

    private fun endpoint(path: String) = activeBaseUrl.trimEnd('/') + path

    private fun parseWakeUrl(body: String): String? = runCatching {
        JSONObject(body).optString("url", "").trim().takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    companion object {
        const val FAILOVER = "Sıcak sandbox erişilemedi; GitHub Actions kullanılıyor."
        const val SHORT_TIMEOUT_MS = 4_000L
        const val APK_TIMEOUT_MS = 240_000L
        const val JOB_TIMEOUT_MS = 180_000L
        const val WAKE_TIMEOUT_MS = 60_000L
        const val WAKE_POLL_INTERVAL_MS = 3_000L
        const val WAKE_MAX_WAIT_MS = 50_000L
    }
}

/** App transport. Redirects stay off; the health call uses the 2 second budget. */
fun defaultSandboxHttp(): SandboxHttp = SandboxHttp { method, url, token, body, timeoutMs ->
    val client = Http.client.newBuilder()
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    val b = Request.Builder().url(url).header("Authorization", "Bearer $token")
    val req = if (method.equals("POST", true)) b.post((body ?: "{}").toRequestBody(Http.JSON)).build() else b.get().build()
    val started = System.nanoTime()
    val r = Http.execute(req, client)
    SandboxResponse(r.code, r.body, (System.nanoTime() - started) / 1_000_000)
}
