package com.suarez.coder.execution

import com.suarez.coder.llm.Http
import kotlinx.coroutines.delay
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Uygulamanın 3 çalışma modu:
 * - [ZERO_VPS_ACTIONS]: VPS'e hiç dokunmaz; yalnızca GitHub REST + GitHub Actions kullanır.
 * - [HYBRID_PHONE_VPS]: Mevcut telefon ajanı + sıcak VPS hızlı Gradle akışı (VPS yoksa Sıfır VPS).
 * - [VPS_PERSISTENT]: Görevi VPS üzerindeki kalıcı /v2/jobs koşucusuna verir; ulaşılamazsa otomatik düşer.
 */
enum class ExecutionMode(
    val id: String,
    val badgeLabel: String,
    val description: String,
) {
    ZERO_VPS_ACTIONS(
        id = "zero_vps",
        badgeLabel = "Telefon",
        description = "Her şeyi telefon yürütür, testleri GitHub Actions çalıştırır. Uygulama açık kalmalı.",
    ),
    HYBRID_PHONE_VPS(
        id = "hybrid",
        badgeLabel = "Hibrit",
        description = "Telefon ilgili dosyaları önceden arar, iş sunucuda yürür. Sunucu yoksa telefonla sürer.",
    ),
    VPS_PERSISTENT(
        id = "vps_persistent",
        badgeLabel = "Sunucu",
        description = "İş tümüyle sunucuda yürür ve telefon kapansa da sürer. Önerilen.",
    );

    companion object {
        val DEFAULT: ExecutionMode = HYBRID_PHONE_VPS

        fun fromIdOrName(raw: String?): ExecutionMode {
            val clean = raw?.trim().orEmpty()
            if (clean.isEmpty()) return DEFAULT
            return entries.firstOrNull {
                it.name.equals(clean, ignoreCase = true) || it.id.equals(clean, ignoreCase = true)
            } ?: DEFAULT
        }
    }
}

data class ExecutionModeResolution(
    val requested: ExecutionMode,
    val effective: ExecutionMode,
    val fellBack: Boolean = false,
    val wokeVps: Boolean = false,
    val fallbackChain: List<ExecutionMode> = listOf(requested),
    val notice: String? = null,
    val resolvedSandboxUrl: String = "",
    val healthElapsedMs: Long? = null,
    /** Wake JSON'u kayıtlı `settings.sandboxUrl` değerinden farklı bir sslip.io adresi döndürdüyse. */
    val urlUpdateNotice: String? = null,
)

/**
 * Mod çözümleme & kademeli düşüş (graceful fallback):
 * - [ExecutionMode.ZERO_VPS_ACTIONS] → VPS'e hiç dokunmaz.
 * - [ExecutionMode.HYBRID_PHONE_VPS] → VPS sağlık/uyandırma başarılıysa Hibrit, değilse Sıfır VPS.
 * - [ExecutionMode.VPS_PERSISTENT] → 3 sn health + sandboxWakeUrl; kalıcı koşucu yoksa Hibrit,
 *   VPS ulaşılamıyorsa kullanıcıyı kilitlemeden otomatik Sıfır VPS'e düşer.
 */
object ExecutionModeResolver {
    /** How long a freshly booted VPS (new IP or woken) gets to bring the runner up before we fall back. */
    const val BOOT_GRACE_MS = 90_000L
    const val BOOT_POLL_MS = 5_000L

    /** The answer of [resolve] for a runner that was heard at [url] a moment ago. */
    fun reached(
        requested: ExecutionMode,
        url: String,
    ) = ExecutionModeResolution(requested = requested, effective = requested, resolvedSandboxUrl = url)

    fun stepDown(mode: ExecutionMode): ExecutionMode? = when (mode) {
        ExecutionMode.VPS_PERSISTENT -> ExecutionMode.HYBRID_PHONE_VPS
        ExecutionMode.HYBRID_PHONE_VPS -> ExecutionMode.ZERO_VPS_ACTIONS
        ExecutionMode.ZERO_VPS_ACTIONS -> null
    }

    suspend fun resolve(
        requested: ExecutionMode,
        sandboxUrl: String,
        sandboxWakeUrl: String = "",
        hotBackend: HotSandboxBackend? = null,
        healthTimeoutMs: Long = HotSandboxBackend.RESOLVER_HEALTH_TIMEOUT_MS,
        bootGraceMs: Long = BOOT_GRACE_MS,
    ): ExecutionModeResolution {
        if (requested == ExecutionMode.ZERO_VPS_ACTIONS) {
            return ExecutionModeResolution(
                requested = requested,
                effective = ExecutionMode.ZERO_VPS_ACTIONS,
                fellBack = false,
                fallbackChain = listOf(ExecutionMode.ZERO_VPS_ACTIONS),
            )
        }

        val cleanUrl = sandboxUrl.trim()
        if (cleanUrl.isBlank() || hotBackend == null) {
            val chain = if (requested == ExecutionMode.VPS_PERSISTENT) {
                listOf(ExecutionMode.VPS_PERSISTENT, ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS)
            } else {
                listOf(ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS)
            }
            return ExecutionModeResolution(
                requested = requested,
                effective = ExecutionMode.ZERO_VPS_ACTIONS,
                fellBack = true,
                fallbackChain = chain,
                notice = "VPS adresi tanımsız; Sıfır VPS (GitHub Actions) moduna düşüldü.",
            )
        }

        val (firstHealth, woke) = if (sandboxWakeUrl.isNotBlank()) {
            hotBackend.healthOrWake(
                healthTimeoutMs,
                requirePersistentRunner = requested == ExecutionMode.VPS_PERSISTENT,
            )
        } else {
            hotBackend.health(healthTimeoutMs) to false
        }
        val urlNotice = hotBackend.urlUpdateNotice()
        // A new IP (or a wake call) means the machine has just booted and the runner may still be starting. One
        // 3-second probe then sent a task to the phone while the VPS answered seconds later (field report).
        var health = firstHealth
        if (!health.ok && (urlNotice != null || woke)) {
            var polls = bootGraceMs / BOOT_POLL_MS
            while (!health.ok && polls-- > 0) {
                kotlinx.coroutines.delay(BOOT_POLL_MS)
                health = hotBackend.health(healthTimeoutMs)
            }
        }

        if (!health.ok) {
            val chain = if (requested == ExecutionMode.VPS_PERSISTENT) {
                listOf(ExecutionMode.VPS_PERSISTENT, ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS)
            } else {
                listOf(ExecutionMode.HYBRID_PHONE_VPS, ExecutionMode.ZERO_VPS_ACTIONS)
            }
            val msg = if (requested == ExecutionMode.VPS_PERSISTENT) {
                "VPS ulaşılamadı; otomatik Sıfır VPS (GitHub Actions) moduna düşüldü."
            } else {
                "VPS erişilemedi; Sıfır VPS (GitHub Actions) moduna düşüldü."
            }
            return ExecutionModeResolution(
                requested = requested,
                effective = ExecutionMode.ZERO_VPS_ACTIONS,
                fellBack = true,
                wokeVps = woke,
                fallbackChain = chain,
                notice = msg,
                urlUpdateNotice = urlNotice,
            )
        }

        val activeUrl = hotBackend.currentBaseUrl().ifBlank { cleanUrl }
        if (requested == ExecutionMode.VPS_PERSISTENT && !health.persistentRunnerSupported) {
            return ExecutionModeResolution(
                requested = requested,
                effective = ExecutionMode.HYBRID_PHONE_VPS,
                fellBack = true,
                wokeVps = woke,
                fallbackChain = listOf(ExecutionMode.VPS_PERSISTENT, ExecutionMode.HYBRID_PHONE_VPS),
                notice = "VPS Persistent (/v2/jobs) desteklenmiyor; Hibrit moda düşüldü.",
                resolvedSandboxUrl = activeUrl,
                healthElapsedMs = health.elapsedMs,
                urlUpdateNotice = urlNotice,
            )
        }

        return ExecutionModeResolution(
            requested = requested,
            effective = requested,
            fellBack = false,
            wokeVps = woke,
            fallbackChain = listOf(requested),
            resolvedSandboxUrl = activeUrl,
            healthElapsedMs = health.elapsedMs,
            urlUpdateNotice = urlNotice,
        )
    }
}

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
    private val postWakeHealthBackoffMs: Long = POST_WAKE_HEALTH_BACKOFF_MS,
    private val onUrlUpdated: (String) -> Unit = {},
    private val onProgress: (String) -> Unit = {},
    private val artifactFetcher: SandboxBytesFetcher = defaultSandboxBytesFetcher(),
) : ExecutionBackend {
    override val id = "sandbox"
    private var activeBaseUrl: String = baseUrl
    private var latestUrlUpdateNotice: String? = null

    data class Health(
        val ok: Boolean,
        val elapsedMs: Long,
        val persistentRunnerSupported: Boolean = true,
    )

    data class SandboxTelemetry(
        val ok: Boolean,
        val elapsedMs: Long,
        val activeJobs: Int = 0,
        val idleSeconds: Int = 0,
        val lspActive: List<String> = emptyList(),
        val webhookEvents: Int = 0,
        val features: List<String> = emptyList(),
    )

    fun currentBaseUrl(): String = activeBaseUrl

    fun urlUpdateNotice(): String? = latestUrlUpdateNotice

    suspend fun health(timeoutMs: Long = HEALTH_TIMEOUT_MS): Health = requestHealth("/health", timeoutMs)

    private suspend fun requestHealth(path: String, timeoutMs: Long): Health = runCatching {
        val res = http.request("GET", endpoint(path), token, null, timeoutMs)
        if (res.code !in 200..299) {
            return@runCatching Health(ok = false, elapsedMs = res.elapsedMs, persistentRunnerSupported = false)
        }
        val obj = runCatching { JSONObject(res.body) }.getOrNull()
        PersistentVpsRunnerClient.rememberInstalledTools(PersistentVpsRunnerClient.readInstalledTools(obj))
        val ok = obj?.optBoolean("ok", true) ?: true
        val persistent = obj?.let {
            val hasExplicitFlag = it.has("persistent_runner") || it.has("v2_jobs")
            if (hasExplicitFlag) {
                it.optBoolean("persistent_runner", true) && it.optBoolean("v2_jobs", true)
            } else {
                val featuresArr = it.optJSONArray("features")
                val featuresList = if (featuresArr == null) emptyList() else (0 until featuresArr.length()).mapNotNull { idx ->
                    featuresArr.optString(idx).takeIf { s -> s.isNotBlank() }?.lowercase()
                }
                if (it.has("legacy_v1_only") && it.optBoolean("legacy_v1_only", false)) false
                else if (featuresList.isNotEmpty() && it.optBoolean("features_strict", false)) {
                    "persistent_runner" in featuresList || "v2_jobs" in featuresList
                } else {
                    true
                }
            }
        } ?: true
        Health(ok = ok, elapsedMs = res.elapsedMs, persistentRunnerSupported = persistent)
    }.getOrDefault(Health(ok = false, elapsedMs = timeoutMs, persistentRunnerSupported = false))

    suspend fun healthOrWake(
        healthTimeoutMs: Long = RESOLVER_HEALTH_TIMEOUT_MS,
        requirePersistentRunner: Boolean = false,
    ): Pair<Health, Boolean> {
        val initial = health(healthTimeoutMs)
        if (initial.ok || wakeUrl.isBlank()) return initial to false
        return wakeAndPollHealth(healthTimeoutMs, requirePersistentRunner) to true
    }

    /** `/health` ucundan canlı VPS/LSP/iş/webhook telemetrisini okur. */
    suspend fun telemetry(): SandboxTelemetry {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return SandboxTelemetry(ok = false, elapsedMs = h.elapsedMs)
        val res = runCatching { http.request("GET", endpoint("/health"), token, null, SHORT_TIMEOUT_MS) }.getOrNull()
            ?: return SandboxTelemetry(ok = true, elapsedMs = h.elapsedMs)
        if (res.code !in 200..299) return SandboxTelemetry(ok = true, elapsedMs = h.elapsedMs)
        val obj = runCatching { JSONObject(res.body) }.getOrNull()
            ?: return SandboxTelemetry(ok = true, elapsedMs = h.elapsedMs)
        fun strList(key: String): List<String> {
            val arr = obj.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }
        return SandboxTelemetry(
            ok = obj.optBoolean("ok", true),
            elapsedMs = res.elapsedMs.coerceAtLeast(1L),
            activeJobs = obj.optInt("active_jobs", 0),
            idleSeconds = obj.optInt("idle_seconds", 0),
            lspActive = strList("lsp_active"),
            webhookEvents = obj.optInt("webhook_events", 0),
            features = strList("features"),
        )
    }

    suspend fun pingLabel(): String {
        val h = ensureAwakeAndHealthy()
        return if (h.ok) "Bağlantıyı Test Et · ${h.elapsedMs} ms" else "Erişilemedi · GitHub Actions"
    }

    override suspend fun runBuildAndTest(repo: String, branch: String, command: String): ExecResult =
        remote("build", """{"repo":${json(repo)},"branch":${json(branch)},"command":${json(command)},"wait":true}""") {
            fallback.runBuildAndTest(repo, branch, command)
        }

    override suspend fun runCloudTool(tool: String, scriptPath: String, outputDir: String): ExecResult =
        remote("tool", """{"tool":${json(tool)},"script":${json(scriptPath)},"output":${json(outputDir)},"wait":true}""") {
            fallback.runCloudTool(tool, scriptPath, outputDir)
        }

    override suspend fun captureVisualSnapshots(repo: String, branch: String): ExecResult =
        remote("snapshots", """{"repo":${json(repo)},"branch":${json(branch)},"kind":"snapshots","wait":true}""") {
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
        longRemote("/v1/apk", """{"repo":${json(repo)},"branch":${json(branch)},"command":"./gradlew assembleRelease --no-daemon","wait":true}""", APK_TIMEOUT_MS)

    /** lint/codemod/mutation gibi araç işleri: uyandırma + uzun bütçe. Erişilemezse null. */
    suspend fun runJob(kind: String, args: String): ExecResult? =
        longRemote("/v1/jobs", """{"kind":${json(kind)},"args":${json(args)},"wait":true}""", JOB_TIMEOUT_MS)

    /** Opsiyonel depo ön-ısıtma (POST /v1/warm). Erişilemezse sessizce false döner. */
    suspend fun warm(repo: String = "", branch: String = ""): Boolean {
        if (!health().ok) return false
        val res = runCatching {
            http.request("POST", endpoint("/v1/warm"), token, """{"repo":${json(repo)},"branch":${json(branch)}}""", SHORT_TIMEOUT_MS)
        }.getOrNull() ?: return false
        return res.code in 200..299
    }

    /**
     * Hızlı ön kontrol: değişen dosya içeriklerini ve derleme/test komutunu tek JSON gövdede /v1/jobs'a yollar.
     * VPS yanıt verirse (geçti veya hata buldu) ExecResult döner; uyandırılamaz/erişilemezse null (GitHub Actions fallback).
     */
    suspend fun runQuickCheck(
        repo: String,
        branch: String,
        command: String,
        files: Map<String, String>,
        worktreeId: String? = null,
    ): ExecResult? {
        val obj = JSONObject()
            .put("kind", "quickcheck")
            .put("repo", repo)
            .put("branch", branch)
            .put("command", command)
            .put("files", JSONObject().also { f -> files.forEach { (k, v) -> f.put(k, v) } })
            .put("wait", true)
        if (!worktreeId.isNullOrBlank()) obj.put("worktree_id", worktreeId)
        return longRemote("/v1/jobs", obj.toString(), JOB_TIMEOUT_MS)
    }

    /** Atomik yama işlemi sonrası VPS'te hızlı tip/derleme kontrolü çalıştırır. */
    suspend fun fastCompile(
        repo: String,
        branch: String,
        files: Map<String, String>,
        worktreeId: String? = null,
    ): ExecResult? {
        val paths = files.keys
        val cmd = when {
            paths.any { it.endsWith(".kt") || it.endsWith(".kts") || it.endsWith(".java") } ->
                INTERMEDIATE_COMPILE_CMD
            paths.any { it.endsWith(".py") } ->
                "python3 -m py_compile " + paths.filter { it.endsWith(".py") }.joinToString(" ")
            paths.any { it.endsWith(".ts") || it.endsWith(".tsx") } ->
                "npx tsc --noEmit"
            else -> INTERMEDIATE_COMPILE_CMD
        }
        return runQuickCheck(repo, branch, cmd, files, worktreeId)
    }

    data class DiagnosticItem(
        val path: String,
        val line: Int,
        val message: String,
        val severity: String,
    )

    data class DiagnosticsResult(
        val ok: Boolean,
        val tool: String,
        val elapsedMs: Long,
        val summary: String,
        val diagnostics: List<DiagnosticItem> = emptyList(),
    )

    /** Kalıcı git worktree oluşturur veya mevcut worktree'yi hedef dala günceller (kopyasız hızlı izole çalışma alanı). */
    suspend fun createWorktree(repo: String, branch: String, worktreeId: String): ExecResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("worktree_id", worktreeId)
            .toString()
        val res = runCatching { http.request("POST", endpoint("/v1/worktree"), token, payload, LSP_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return ExecResult(id, ok = true, output = res.body, elapsedMs = res.elapsedMs)
    }

    /** İşi biten geçici veya swarm worktree çalışma alanını temizler. */
    suspend fun removeWorktree(worktreeId: String): Boolean {
        if (!health().ok) return false
        val res = runCatching {
            http.request("DELETE", endpoint("/v1/worktree/$worktreeId"), token, null, SHORT_TIMEOUT_MS)
        }.getOrNull() ?: return false
        return res.code in 200..299
    }

    /** AlphaEvolve deterministik sayısal mikro-benchmark değerlendiricisi (`POST /v1/alpha_evolve/benchmark`). */
    suspend fun runAlphaEvolveBenchmark(
        kernel: String,
        candidateParams: Map<String, Double> = emptyMap(),
        worktreeId: String? = null,
    ): JSONObject? {
        if (!health().ok) return null
        val paramsObj = JSONObject().also { o ->
            candidateParams.forEach { (k, v) -> o.put(k, v) }
        }
        val payload = JSONObject()
            .put("kernel", kernel)
            .put("candidate_params", paramsObj)
        if (!worktreeId.isNullOrBlank()) payload.put("worktree_id", worktreeId)
        val res = runCatching {
            http.request("POST", endpoint("/v1/alpha_evolve/benchmark"), token, payload.toString(), SHORT_TIMEOUT_MS)
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return runCatching { JSONObject(res.body) }.getOrNull()?.takeIf { it.optBoolean("ok", false) }
    }

    /**
     * Edit-anında canlı derleyici/LSP doğrulaması (POST /v1/lsp/check).
     * Sunucu desteklemiyorsa (404/ulaşılamaz) sessizce null döner; destekliyorsa yapısal hata listesi döndürür.
     */
    suspend fun checkDiagnostics(
        repo: String,
        branch: String,
        files: Map<String, String>,
        worktreeId: String? = null,
    ): DiagnosticsResult? {
        if (files.isEmpty()) return null
        if (!health().ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("files", JSONObject().also { f -> files.forEach { (k, v) -> f.put(k, v) } })
        if (!worktreeId.isNullOrBlank()) payload.put("worktree_id", worktreeId)
        val res = runCatching {
            http.request("POST", endpoint("/v1/lsp/check"), token, payload.toString(), LSP_TIMEOUT_MS)
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("diagnostics")
        val diags = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val d = arr.optJSONObject(i) ?: continue
                    add(
                        DiagnosticItem(
                            path = d.optString("path"),
                            line = d.optInt("line", 0),
                            message = d.optString("message"),
                            severity = d.optString("severity", "error"),
                        ),
                    )
                }
            }
        }
        val ok = obj.optBoolean("ok", true) && diags.none { it.severity == "error" }
        val tool = obj.optString("tool", "lsp")
        val elapsedMs = obj.optLong("elapsed_ms", res.elapsedMs)
        val summary = if (diags.isNotEmpty()) {
            diags.joinToString("\n") { "${it.path}:${it.line} [${it.severity}] ${it.message}" }
        } else {
            obj.optString("raw", "").trim().take(2_000)
        }
        return DiagnosticsResult(ok = ok, tool = tool, elapsedMs = elapsedMs, summary = summary, diagnostics = diags)
    }

    /** Yerel VPS SSD üzerinden hızlı dosya ağacı okuma (uyandırma YOK, 4 sn bütçe; çevrimdışıysa null). */
    suspend fun readRepoTree(repo: String, branch: String = ""): List<Pair<String, Long>>? {
        if (!health().ok) return null
        val payload = JSONObject().put("repo", repo).put("branch", branch).put("action", "tree").toString()
        val res = runCatching { http.request("POST", endpoint("/v1/files"), token, payload, SHORT_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        if (!obj.optBoolean("ok", false)) return null
        val arr = obj.optJSONArray("entries") ?: return null
        return (0 until arr.length()).mapNotNull { i ->
            val e = arr.optJSONObject(i) ?: return@mapNotNull null
            val path = e.optString("path").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            path to e.optLong("size", 1L)
        }
    }

    /** Yerel VPS SSD üzerinden tek çağrıda toplu dosya okuma (4 sn bütçe; çevrimdışıysa null). */
    suspend fun readRepoFiles(repo: String, branch: String = "", paths: List<String>): Map<String, String>? {
        if (paths.isEmpty() || !health().ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("action", "read")
            .put("paths", org.json.JSONArray(paths))
            .toString()
        val res = runCatching { http.request("POST", endpoint("/v1/files"), token, payload, SHORT_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        val filesObj = obj.optJSONObject("files") ?: return null
        val out = LinkedHashMap<String, String>()
        filesObj.keys().forEach { k -> out[k] = filesObj.optString(k) }
        return out
    }

    /** Yerel VPS SSD üzerinde ripgrep ile hızlı referans araması (4 sn bütçe; çevrimdışıysa null). */
    suspend fun findRefsFast(repo: String, branch: String = "", symbol: String): ExecResult? {
        if (symbol.isBlank() || !health().ok) return null
        val payload = JSONObject().put("repo", repo).put("branch", branch).put("action", "refs").put("symbol", symbol).toString()
        val res = runCatching { http.request("POST", endpoint("/v1/files"), token, payload, SHORT_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        return ExecResult(id, ok = obj.optBoolean("ok", true), output = obj.optString("output", ""), elapsedMs = res.elapsedMs)
    }

    /** VPS üzerindeki `stdio` MCP alt sürecine JSON-RPC 2.0 isteğini köprüler (`POST /v1/mcp/stdio`). */
    suspend fun proxyMcpStdio(name: String, command: String, args: List<String>, rpcBody: String): ExecResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject()
            .put("name", name)
            .put("command", command)
            .put("args", org.json.JSONArray(args))
            .put("rpc", rpcBody)
            .toString()
        val res = runCatching { http.request("POST", endpoint("/v1/mcp/stdio"), token, payload, LSP_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return ExecResult(id, ok = false, output = "HTTP ${res.code}: ${res.body.take(400)}", elapsedMs = res.elapsedMs)
        return ExecResult(id, ok = true, output = res.body, elapsedMs = res.elapsedMs)
    }

    /** VPS üzerinde etkileşimli Playwright / Chromium tarayıcı oturumu (`POST /v1/browser`). */
    suspend fun browserAction(
        sessionId: String = "default",
        action: String,
        url: String? = null,
        selector: String? = null,
        text: String? = null,
        script: String? = null,
        submit: Boolean = false,
        fullPage: Boolean = false,
    ): ExecResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject()
            .put("session_id", sessionId)
            .put("action", action)
            .put("submit", submit)
            .put("full_page", fullPage)
        url?.let { payload.put("url", it) }
        selector?.let { payload.put("selector", it) }
        text?.let { payload.put("text", it) }
        script?.let { payload.put("script", it) }
        val res = runCatching { http.request("POST", endpoint("/v1/browser"), token, payload.toString(), LSP_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return ExecResult(id, ok = false, output = "HTTP ${res.code}: ${res.body.take(500)}", elapsedMs = res.elapsedMs)
        return ExecResult(id, ok = true, output = res.body, elapsedMs = res.elapsedMs)
    }

    /** Kalıcı arka plan LSP daemon sorgusu (<100ms definition / hover / diagnostics; `POST /v1/lsp/query`). */
    suspend fun queryLsp(
        repo: String,
        branch: String = "",
        path: String,
        line: Int,
        character: Int,
        action: String = "definition",
        content: String? = null,
    ): ExecResult? {
        if (!health().ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("path", path)
            .put("line", line)
            .put("character", character)
            .put("action", action)
        content?.let { payload.put("content", it) }
        val res = runCatching { http.request("POST", endpoint("/v1/lsp/query"), token, payload.toString(), SHORT_TIMEOUT_MS * 2) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        if (!obj.optBoolean("ok", false)) return null
        return ExecResult(id, ok = true, output = res.body, elapsedMs = obj.optLong("elapsed_ms", res.elapsedMs))
    }

    /** Harici URL'yi SSRF korumalı VPS proxy üzerinden temiz Markdown'a dönüştürür (`POST /v1/fetch_md`). */
    suspend fun fetchMarkdown(url: String): ExecResult? {
        if (!health().ok) return null
        val payload = JSONObject().put("url", url).toString()
        val res = runCatching { http.request("POST", endpoint("/v1/fetch_md"), token, payload, SHORT_TIMEOUT_MS * 4) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        if (!obj.optBoolean("ok", false)) return null
        val md = obj.optString("markdown", "")
        if (md.isBlank()) return null
        return ExecResult(id, ok = true, output = md, elapsedMs = res.elapsedMs)
    }

    /** HTML/TXT/PDF/DOCX içeriğini VPS üzerinde Markdown'a dönüştürür (`POST /v1/convert_md`). */
    suspend fun convertToMarkdown(filename: String, contentBase64OrText: String, isBase64: Boolean = false): ExecResult? {
        if (!health().ok) return null
        val payload = JSONObject()
            .put("filename", filename)
            .put("content", contentBase64OrText)
            .put("is_base64", isBase64)
            .toString()
        val res = runCatching { http.request("POST", endpoint("/v1/convert_md"), token, payload, SHORT_TIMEOUT_MS * 4) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        val md = obj.optString("markdown", "")
        if (!obj.optBoolean("ok", false) || md.isBlank()) return null
        return ExecResult(id, ok = true, output = md, elapsedMs = res.elapsedMs)
    }

    data class ResearchSkillSyncResult(
        val ok: Boolean,
        val count: Int,
        val skills: List<com.suarez.coder.bots.ResearchSkillIndexEntry>,
        val detail: String = "",
    )

    /** Hot VPS üzerinde `~/.coder_research_skills/` repolarını tek komutla senkronize eder (`POST /v1/research_skills/sync`). */
    suspend fun syncResearchSkills(): ResearchSkillSyncResult {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return ResearchSkillSyncResult(ok = false, count = 0, skills = emptyList(), detail = "Sıcak VPS erişilemedi")
        val res = runCatching {
            http.request("POST", endpoint("/v1/research_skills/sync"), token, "{}", JOB_TIMEOUT_MS)
        }.getOrNull() ?: return ResearchSkillSyncResult(ok = false, count = 0, skills = emptyList(), detail = "İstek başarısız")
        if (res.code !in 200..299) {
            return ResearchSkillSyncResult(ok = false, count = 0, skills = emptyList(), detail = "HTTP ${res.code}")
        }
        val obj = runCatching { JSONObject(res.body) }.getOrNull()
            ?: return ResearchSkillSyncResult(ok = false, count = 0, skills = emptyList(), detail = "Geçersiz JSON")
        val arr = obj.optJSONArray("skills")
        val entries = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { com.suarez.coder.bots.ResearchSkillIndexEntry.fromJson(it) }?.let { add(it) }
                }
            }
        }
        return ResearchSkillSyncResult(
            ok = obj.optBoolean("ok", entries.isNotEmpty()),
            count = obj.optInt("count", entries.size),
            skills = entries,
            detail = "${entries.size} araştırma becerisi indekslendi",
        )
    }

    /** İzole araştırma beceri indeksini getirir (`GET /v1/research_skills/index`). */
    suspend fun fetchResearchSkillIndex(): List<com.suarez.coder.bots.ResearchSkillIndexEntry> {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return emptyList()
        val res = runCatching {
            http.request("GET", endpoint("/v1/research_skills/index"), token, null, SHORT_TIMEOUT_MS * 3)
        }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val arr = runCatching { JSONObject(res.body).optJSONArray("skills") }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { com.suarez.coder.bots.ResearchSkillIndexEntry.fromJson(it) }?.let { add(it) }
            }
        }
    }

    /** Tek bir araştırma becerisinin `SKILL.md` içeriğini tembel olarak okur (`POST /v1/research_skills/read`). */
    suspend fun readResearchSkill(relPath: String): String? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject().put("rel_path", relPath).toString()
        val res = runCatching {
            http.request("POST", endpoint("/v1/research_skills/read"), token, payload, SHORT_TIMEOUT_MS * 3)
        }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        return if (obj.optBoolean("ok", false)) obj.optString("content").takeIf { it.isNotBlank() } else null
    }

    /** Uyanık değilse Cloud Run wakeUrl ile VPS'yi uyandırır (OngoingDotScheduler vb. arka plan işçileri için). */
    suspend fun wakeIfNeeded(): Boolean = ensureAwakeAndHealthy().ok

    data class WorkflowResult(
        val ok: Boolean,
        val stdout: String,
        val modifiedFiles: Map<String, String>,
        val elapsedMs: Long,
    )

    /** Programatik çok-dosyalı Python toplu işlem akışı (`POST /v1/workflow`). */
    suspend fun runWorkflowScript(
        repo: String,
        branch: String = "",
        script: String,
        worktreeId: String? = null,
    ): WorkflowResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("script", script)
        if (!worktreeId.isNullOrBlank()) payload.put("worktree_id", worktreeId)
        val res = runCatching { http.request("POST", endpoint("/v1/workflow"), token, payload.toString(), JOB_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        val modsObj = obj.optJSONObject("modified_files")
        val modified = LinkedHashMap<String, String>()
        modsObj?.keys()?.forEach { k -> modified[k] = modsObj.optString(k) }
        return WorkflowResult(
            ok = obj.optBoolean("ok", false),
            stdout = obj.optString("stdout", ""),
            modifiedFiles = modified,
            elapsedMs = obj.optLong("elapsed_ms", res.elapsedMs),
        )
    }

    data class VisualShotSummary(val name: String, val bytes: Int, val artifact: String)
    data class VisualQaResult(val ok: Boolean, val elapsedMs: Long, val screenshots: List<VisualShotSummary>, val log: String)

    /** VPS üzerinde hızlı Compose/Roborazzi görsel QA (`POST /v1/qa/visual`). */
    suspend fun runVisualQa(
        repo: String,
        branch: String = "",
        testFilter: String = "*ScreenshotTest*",
        worktreeId: String? = null,
    ): VisualQaResult? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject().put("repo", repo).put("branch", branch).put("test_filter", testFilter)
        if (!worktreeId.isNullOrBlank()) payload.put("worktree_id", worktreeId)
        val res = runCatching { http.request("POST", endpoint("/v1/qa/visual"), token, payload.toString(), JOB_TIMEOUT_MS) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("screenshots")
        val shots = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(VisualShotSummary(o.optString("name"), o.optInt("bytes", 0), o.optString("artifact")))
                }
            }
        }
        return VisualQaResult(
            ok = obj.optBoolean("ok", false),
            elapsedMs = obj.optLong("elapsed_ms", res.elapsedMs),
            screenshots = shots,
            log = obj.optString("log", ""),
        )
    }

    /**
     * Bir görsel QA artefaktının gerçek baytlarını indirir (`GET /v1/jobs/{id}/artifacts/{name}`).
     * Yalnızca sandbox'ın kendi göreli yolları kabul edilir; token başka bir hosta gitmez.
     */
    suspend fun fetchArtifactBytes(artifactPath: String, maxBytes: Int = MAX_ARTIFACT_BYTES): ByteArray? {
        val path = artifactPath.trim()
        if (!path.startsWith("/v1/jobs/") || path.contains("..") || path.contains("://")) return null
        return runCatching { artifactFetcher.fetch(endpoint(path), token, SHORT_TIMEOUT_MS * 5, maxBytes) }
            .getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** GitHub Webhook tarafından VPS'e bırakılan arka plan olaylarını çeker (`GET /v1/events`). */
    suspend fun fetchWebhookEvents(limit: Int = 20): List<String> {
        if (!health().ok) return emptyList()
        val res = runCatching { http.request("GET", endpoint("/v1/events?limit=$limit"), token, null, SHORT_TIMEOUT_MS) }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val arr = runCatching { JSONObject(res.body).optJSONArray("events") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            o.optString("summary").takeIf { it.isNotBlank() }
        }
    }

    data class AutofixStatus(val id: String, val repo: String, val status: String, val summary: String, val prUrl: String)

    /** VPS üzerinde otonom teşhis/onarım PR işçisini elle veya olayla başlatır (`POST /v1/autonomous/fix`). */
    suspend fun triggerAutonomousFix(repo: String, branch: String, summary: String): String? {
        val h = ensureAwakeAndHealthy()
        if (!h.ok) return null
        val payload = JSONObject()
            .put("repo", repo)
            .put("branch", branch)
            .put("event", "manual")
            .put("summary", summary)
        val res = runCatching { http.request("POST", endpoint("/v1/autonomous/fix"), token, payload.toString(), SHORT_TIMEOUT_MS * 2) }.getOrNull() ?: return null
        if (res.code !in 200..299) return null
        return runCatching { JSONObject(res.body).optString("id").takeIf { it.isNotBlank() } }.getOrNull()
    }

    /** VPS'deki son otonom onarım durumlarını döndürür (`GET /v1/autonomous/status`). */
    suspend fun fetchAutofixStatuses(): List<AutofixStatus> {
        if (!health().ok) return emptyList()
        val res = runCatching { http.request("GET", endpoint("/v1/autonomous/status"), token, null, SHORT_TIMEOUT_MS) }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val arr = runCatching { JSONObject(res.body).optJSONArray("jobs") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            AutofixStatus(
                id = o.optString("id"),
                repo = o.optString("repo"),
                status = o.optString("status"),
                summary = o.optString("summary"),
                prUrl = o.optString("pr_url"),
            )
        }
    }

    /** VPS multimodal 256-dim EmbeddingGemma 2 hafızasına metin veya görsel kaydeder (`POST /v1/memory/upsert`). */
    suspend fun memoryUpsert(
        repo: String,
        id: String,
        kind: String,
        title: String,
        text: String,
        relatedFiles: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        imageBytes: ByteArray? = null,
    ): Boolean {
        if (!health().ok) return false
        val payload = JSONObject()
            .put("repo", repo)
            .put("id", id)
            .put("kind", kind)
            .put("title", title)
            .put("text", text)
            .put("related_files", org.json.JSONArray(relatedFiles))
            .put("tags", org.json.JSONArray(tags))
        if (imageBytes != null && imageBytes.isNotEmpty()) {
            payload.put("image_base64", java.util.Base64.getEncoder().encodeToString(imageBytes))
        }
        val res = runCatching {
            http.request("POST", endpoint("/v1/memory/upsert"), token, payload.toString(), SHORT_TIMEOUT_MS * 2)
        }.getOrNull() ?: return false
        return res.code in 200..299
    }

    /** VPS multimodal 256-dim EmbeddingGemma 2 hafızasında arama yapar (`POST /v1/memory/search`). */
    suspend fun memorySearch(
        repo: String,
        query: String,
        imageBytes: ByteArray? = null,
        topK: Int = 5,
    ): List<com.suarez.coder.memory.MultimodalSemanticMemory.VpsSearchMatch> {
        if (!health().ok) return emptyList()
        val payload = JSONObject()
            .put("repo", repo)
            .put("query", query)
            .put("top_k", topK.coerceIn(1, 50))
        if (imageBytes != null && imageBytes.isNotEmpty()) {
            payload.put("image_base64", java.util.Base64.getEncoder().encodeToString(imageBytes))
        }
        val res = runCatching {
            http.request("POST", endpoint("/v1/memory/search"), token, payload.toString(), SHORT_TIMEOUT_MS * 2)
        }.getOrNull() ?: return emptyList()
        if (res.code !in 200..299) return emptyList()
        val arr = runCatching { JSONObject(res.body).optJSONArray("hits") }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val relArr = o.optJSONArray("related_files")
                val rel = if (relArr == null) emptyList() else (0 until relArr.length()).mapNotNull {
                    relArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                add(
                    com.suarez.coder.memory.MultimodalSemanticMemory.VpsSearchMatch(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        summary = o.optString("summary"),
                        score = o.optDouble("score", 0.0),
                        relatedFiles = rel,
                        modality = o.optString("kind", "TEXT"),
                    ),
                )
            }
        }
    }

    fun asVpsMemoryBridge(): com.suarez.coder.memory.MultimodalSemanticMemory.VpsMemoryBridge =
        object : com.suarez.coder.memory.MultimodalSemanticMemory.VpsMemoryBridge {
            override suspend fun upsert(
                repoKey: String,
                id: String,
                kind: String,
                title: String,
                text: String,
                relatedFiles: List<String>,
                tags: List<String>,
                imageBytes: ByteArray?,
            ): Boolean = memoryUpsert(repoKey, id, kind, title, text, relatedFiles, tags, imageBytes)

            override suspend fun search(
                repoKey: String,
                queryText: String,
                imageBytes: ByteArray?,
                topK: Int,
            ): List<com.suarez.coder.memory.MultimodalSemanticMemory.VpsSearchMatch> =
                memorySearch(repoKey, queryText, imageBytes, topK)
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
        return resolveJobResult(path, res.body, timeoutMs, h.elapsedMs)
    }

    private suspend fun resolveJobResult(fallbackLabel: String, rawBody: String, timeoutMs: Long, healthElapsedMs: Long): ExecResult? {
        val obj = runCatching { JSONObject(rawBody.trim()) }.getOrNull()
        if (obj == null) {
            val out = rawBody.ifBlank { fallbackLabel }
            return ExecResult(id, ok = !looksFailed(out), output = out, elapsedMs = healthElapsedMs)
        }
        val status = obj.optString("status", "").lowercase()
        val jobId = obj.optString("id", "")
        if (status in setOf("queued", "running")) {
            if (jobId.isBlank()) return null
            return awaitStream(jobId, timeoutMs, healthElapsedMs)
        }
        if (status.isNotBlank()) {
            val code = if (obj.has("code") && !obj.isNull("code")) obj.optInt("code", 0) else 0
            val log = obj.optString("log", "").ifBlank { obj.optString("output", rawBody) }
            val ok = status == "ok" && code == 0
            return ExecResult(id, ok = ok, output = log.ifBlank { status }, elapsedMs = healthElapsedMs)
        }
        return ExecResult(id, ok = true, output = rawBody.ifBlank { fallbackLabel }, elapsedMs = healthElapsedMs)
    }

    private suspend fun awaitStream(jobId: String, timeoutMs: Long, healthElapsedMs: Long): ExecResult? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtMost(JOB_TIMEOUT_MS)
        var lastLine = ""
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(1_000L)
            val streamRes = runCatching {
                http.request("GET", endpoint("/v1/jobs/$jobId/stream"), token, null, minOf(remaining, 30_000L))
            }.getOrNull() ?: return null
            if (streamRes.code !in 200..299) return null
            val parsed = parseSseJobPayload(streamRes.body) ?: return null
            val tail = parsed.log.lineSequence().map { it.trim() }.lastOrNull { it.isNotBlank() }.orEmpty()
            if (tail.isNotBlank() && tail != lastLine) {
                lastLine = tail
                runCatching { onProgress(tail.take(90)) }
            }
            if (parsed.status !in setOf("queued", "running")) {
                val ok = parsed.status == "ok" && (parsed.code == null || parsed.code == 0)
                return ExecResult(id, ok = ok, output = parsed.log.ifBlank { parsed.status }, elapsedMs = healthElapsedMs)
            }
            delay(1_000L)
        }
        return null
    }

    private data class SseJobSnapshot(val status: String, val code: Int?, val log: String)

    private fun parseSseJobPayload(raw: String): SseJobSnapshot? {
        val lastData = raw.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("data:") }
            .map { it.removePrefix("data:").trim() }
            .lastOrNull { it.startsWith("{") }
            ?: raw.trim().takeIf { it.startsWith("{") }
            ?: return null
        val obj = runCatching { JSONObject(lastData) }.getOrNull() ?: return null
        val status = obj.optString("status", "").lowercase()
        if (status.isBlank()) return null
        val code = if (obj.has("code") && !obj.isNull("code")) obj.optInt("code") else null
        val log = obj.optString("log", "")
        return SseJobSnapshot(status, code, log)
    }

    private fun looksFailed(out: String): Boolean =
        out.contains("[BASARISIZ") || out.contains("BUILD FAILED") || out.contains("FAILURE:")

    private suspend fun ensureAwakeAndHealthy(healthTimeoutMs: Long = HEALTH_TIMEOUT_MS): Health {
        val h = health(healthTimeoutMs)
        if (h.ok || wakeUrl.isBlank()) return h
        return wakeAndPollHealth(healthTimeoutMs, requirePersistent = false)
    }

    private suspend fun wakeAndPollHealth(healthTimeoutMs: Long, requirePersistent: Boolean): Health {
        val previous = activeBaseUrl.trim().trimEnd('/')
        val wakeRes = runCatching {
            http.request("POST", wakeUrl.trim(), token, "{}", WAKE_TIMEOUT_MS)
        }.getOrNull()
        PersistentVpsRunnerClient.describeWakeUrlChange(wakeRes?.body.orEmpty(), previous)?.let { update ->
            activeBaseUrl = update.url
            onUrlUpdated(update.url)
            update.notice?.let { notice ->
                latestUrlUpdateNotice = notice
                onProgress(notice)
            }
        }
        return probeHealthAfterWake(healthTimeoutMs, requirePersistent)
    }

    /**
     * Wake dönüşünden sonra en fazla 3 deneme: `GET /v2/health`, kalıcı modda `GET /v2/jobs/health`,
     * sonra `GET /health`. Hazır değilse kısa üstel geri çekilme uygulanır; Hibrit'e düşüş bundan sonradır.
     * Kalıcı modda ilk denemelerde yalnızca legacy `/health` ayakta ise v2 hâlâ kalkıyor olabilir, bu yüzden
     * son denemeye kadar `persistentRunnerSupported` false sayılır.
     */
    private suspend fun probeHealthAfterWake(healthTimeoutMs: Long, requirePersistent: Boolean): Health {
        var last = Health(ok = false, elapsedMs = healthTimeoutMs, persistentRunnerSupported = false)
        val deadline = System.currentTimeMillis() + wakeMaxWaitMs.coerceAtLeast(0L)
        repeat(POST_WAKE_HEALTH_ATTEMPTS) { attempt ->
            val lastAttempt = attempt == POST_WAKE_HEALTH_ATTEMPTS - 1
            last = probePreferredHealth(healthTimeoutMs, requirePersistent, acceptLegacyOnly = !requirePersistent || lastAttempt)
            val ready = last.ok && (!requirePersistent || last.persistentRunnerSupported)
            if (ready || lastAttempt) return last
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) return last
            val sleepFor = postWakeBackoffDelayMs(attempt + 1, postWakeHealthBackoffMs, wakePollIntervalMs)
            val sleep = minOf(sleepFor, remaining)
            if (sleep > 0L) delay(sleep)
        }
        return last
    }

    private suspend fun probePreferredHealth(
        timeoutMs: Long,
        requirePersistent: Boolean,
        acceptLegacyOnly: Boolean,
    ): Health {
        val v2 = requestHealth("/v2/health", timeoutMs)
        if (v2.ok && (!requirePersistent || v2.persistentRunnerSupported)) return v2
        var jobsOk = false
        if (requirePersistent) {
            val jobs = requestHealth("/v2/jobs/health", timeoutMs)
            jobsOk = jobs.ok && jobs.persistentRunnerSupported
            if (jobsOk) return jobs
        }
        val legacy = requestHealth("/health", timeoutMs)
        if (requirePersistent && !acceptLegacyOnly && legacy.ok && !v2.ok && !jobsOk) {
            return legacy.copy(persistentRunnerSupported = false)
        }
        return legacy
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
        val resolved = resolveJobResult(kind, res.body, JOB_TIMEOUT_MS, h.elapsedMs)
        if (resolved == null) {
            val fb = fallbackCall()
            return fb.copy(notice = FAILOVER)
        }
        return resolved
    }

    private fun endpoint(path: String) = activeBaseUrl.trimEnd('/') + path

    private fun json(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    companion object {
        const val FAILOVER = "Sıcak sandbox erişilemedi; GitHub Actions kullanılıyor."
        const val INTERMEDIATE_COMPILE_CMD = "./gradlew compileDebugKotlin --daemon --build-cache -q"
        const val FULL_VERIFY_TEST_CMD = "./gradlew testDebugUnitTest --daemon --build-cache"
        const val HEALTH_TIMEOUT_MS = 5_000L
        const val RESOLVER_HEALTH_TIMEOUT_MS = 3_000L
        const val SHORT_TIMEOUT_MS = 4_000L
        const val MAX_ARTIFACT_BYTES = 8 * 1024 * 1024
        const val LSP_TIMEOUT_MS = 45_000L
        const val APK_TIMEOUT_MS = 240_000L
        const val JOB_TIMEOUT_MS = 360_000L
        const val WAKE_TIMEOUT_MS = 60_000L
        const val WAKE_POLL_INTERVAL_MS = 3_000L
        const val WAKE_MAX_WAIT_MS = 50_000L
        const val POST_WAKE_HEALTH_ATTEMPTS = 3
        const val POST_WAKE_HEALTH_BACKOFF_MS = 500L
        const val POST_WAKE_HEALTH_BACKOFF_CAP_MS = 4_000L

        /**
         * Wake sonrası sağlık denemeleri arasındaki bekleme: `base`, `2*base`, … ve en fazla
         * [POST_WAKE_HEALTH_BACKOFF_CAP_MS]. [pollIntervalCapMs] testlerin kısa aralığını ve eski
         * yoklama tavanını korur.
         */
        fun postWakeBackoffDelayMs(failedAttempt: Int, baseMs: Long, pollIntervalCapMs: Long = Long.MAX_VALUE): Long {
            if (baseMs <= 0L || failedAttempt <= 0) return 0L
            val shift = (failedAttempt - 1).coerceIn(0, 8)
            val grown = baseMs.coerceAtMost(POST_WAKE_HEALTH_BACKOFF_CAP_MS) * (1L shl shift)
            val capped = minOf(grown, POST_WAKE_HEALTH_BACKOFF_CAP_MS)
            return if (pollIntervalCapMs > 0L) minOf(capped, pollIntervalCapMs) else capped
        }
    }
}

/** App transport. Redirects stay off; the health call uses the 2 second budget. */
fun interface SandboxBytesFetcher {
    suspend fun fetch(url: String, token: String, timeoutMs: Long, maxBytes: Int): ByteArray?
}

/** İkili artefakt indirme: yönlendirme izlenmez, boyut sınırı aşılırsa null döner. */
fun defaultSandboxBytesFetcher(): SandboxBytesFetcher = SandboxBytesFetcher { url, token, timeoutMs, maxBytes ->
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val client = Http.client.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false).followSslRedirects(false).build()
        val req = Request.Builder().url(url).header("Authorization", "Bearer $token").get().build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return@use null
            val body = r.body ?: return@use null
            if (body.contentLength() > maxBytes) return@use null
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > maxBytes) return@use null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        }
    }
}

fun defaultSandboxHttp(): SandboxHttp = SandboxHttp { method, url, token, body, timeoutMs ->
    val client = Http.client.newBuilder()
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    val b = Request.Builder().url(url).header("Authorization", "Bearer $token")
    val req = when {
        method.equals("POST", true) -> b.post((body ?: "{}").toRequestBody(Http.JSON)).build()
        method.equals("DELETE", true) -> b.delete(body?.toRequestBody(Http.JSON)).build()
        else -> b.get().build()
    }
    val started = System.nanoTime()
    val r = Http.execute(req, client)
    SandboxResponse(r.code, r.body, (System.nanoTime() - started) / 1_000_000)
}
