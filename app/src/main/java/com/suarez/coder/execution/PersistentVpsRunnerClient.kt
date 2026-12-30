package com.suarez.coder.execution

import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Settings
import com.suarez.coder.llm.Http
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import com.suarez.coder.vps.VpsJobDetail
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Kalıcı VPS koşucusu istemcisi (`POST /v2/jobs`, `GET /v2/jobs/{id}/events` SSE, `POST /v2/jobs/{id}/control`).
 *
 * - API anahtarları yalnızca HTTP istek başlığı / bellek içi gövdeyle iletilir; diske asla yazılmaz.
 * - `redLines` her zaman `allowAutoMerge = false` ve `blockMain = true` olarak zorlanır.
 * - SSE akışı 5G handoff veya ekran kilidinde koparsa son `eventId` ile `Last-Event-ID` göndererek otomatik bağlanır.
 */
class PersistentVpsRunnerClient(
    baseUrl: String,
    private val token: String = "",
    private val http: OkHttpClient = Http.client,
    private val maxReconnectAttempts: Int = DEFAULT_MAX_RECONNECTS,
    private val reconnectBackoffMs: Long = DEFAULT_RECONNECT_BACKOFF_MS,
) {
    /** Aktif VPS adresi. Wake JSON'u yeni bir sslip.io URL'si döndürürse bekleyen istekler bunu kullanır. */
    private var cleanBaseUrl: String = baseUrl.trim().trimEnd('/')

    fun currentBaseUrl(): String = cleanBaseUrl

    /**
     * Cloud Run wake gövdesindeki `sandbox_url` / `sandboxUrl` / `url` / `ip` alanını okur.
     * Geçerli ve kayıtlı adresten farklıysa hemen aktif taban URL'yi değiştirir.
     * `https://<ip>.sslip.io` değişiminde bildirim metnini de döner. Ayrı bir `vpsUrl` alanı yoktur;
     * kalıcılık çağıranın `settings.sandboxUrl` yazmasıyla olur.
     */
    fun applyWakeResponse(body: String): WakeUrlUpdate? {
        val update = describeWakeUrlChange(body, cleanBaseUrl) ?: return null
        cleanBaseUrl = update.url
        return update
    }

    enum class JobControlAction(
        val wire: String,
    ) {
        PAUSE("pause"),
        RESUME("resume"),
        CANCEL("cancel"),
    }

    data class ModelBindingPayload(
        val role: String,
        val provider: String,
        val model: String,
        val baseUrl: String,
        val apiKey: String,
        val locked: Boolean,
        /** How long the model may think. Empty leaves it to the runner. */
        val effort: String = "",
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("role", role)
                .put("provider", provider)
                .put("model", model)
                .put("baseUrl", baseUrl)
                .put("apiKey", apiKey)
                .put("locked", locked)
                .also { if (effort.isNotEmpty()) it.put("effort", effort) }

        companion object {
            fun of(
                role: String,
                endpoint: RoleBindingResolver.ResolvedEndpoint,
                locked: Boolean = endpoint.locked,
                /** The effort for a role that has none of its own. */
                effort: String = "",
            ) = ModelBindingPayload(
                role = role,
                provider = endpoint.ref.provider.name,
                model = endpoint.ref.model,
                baseUrl = endpoint.baseUrl,
                apiKey = endpoint.apiKey,
                locked = locked,
                effort = endpoint.effortOverride ?: effort,
            )
        }
    }

    data class RedLines(
        val allowAutoMerge: Boolean = false,
        val blockMain: Boolean = true,
        val lockedArchitectModel: String = "",
    )

    data class CreateJobRequest(
        val repo: String,
        val baseBranch: String,
        val prompt: String,
        val modelBindings: List<ModelBindingPayload> = emptyList(),
        val redLines: RedLines = RedLines(),
        /**
         * İsteğe bağlı NPU-Guided Hybrid Bridge ipuçları (`NpuSemanticBriefBuilder` çıktısı).
         * null ise tel sözleşmesine hiç eklenmez; eski istemcilerle %100 geriye uyumlu.
         */
        val npuSemanticHints: JSONObject? = null,
        /** Bot branch (`feat/…`, `evo/…`, `fix/…`). Null keeps the server default. */
        val newBranch: String? = null,
        /** Worker turn ceiling forwarded to :vps-runner. Null keeps the runner default. */
        val maxWorkerTurns: Int? = null,
        /** Rebase onto [baseBranch] before push. Read-only bots never send a job. */
        val autoRebase: Boolean = true,
        /** Poll GitHub Actions after the Draft PR. */
        val waitForCi: Boolean = true,
        /** False when the CI result decides what happens next, as with merging on green CI: the job then ends with that result. */
        val ciInBackground: Boolean = true,
        /** Run an independent adversarial Critic review before commit/push. */
        val enableCriticReview: Boolean = true,
        /** Maximum Worker repair cycles after HIGH/CRITICAL Critic findings (clamped 0..3). */
        val maxCriticReviewCycles: Int = 2,
        /** Red-CI repair cap forwarded to :vps-runner (clamped 0..5). */
        val maxCiRepairCycles: Int = 3,
        /** Paid-endpoint USD ceiling. 0 leaves the runner uncapped. */
        val maxBudgetUsd: Double = 0.0,
        /** Bot branch prefix allowed for `--force-with-lease`. */
        val branchPrefix: String = "",
        /** Opt-in remote push for early-stop WIP checkpoints (default false; local WIP commit remains on). */
        val pushWipCheckpoint: Boolean = false,
        /** Free Tier Mode (default off → payload unchanged). When true, [freeTierPool] carries only free endpoints. */
        val freeTierMode: Boolean = false,
        val freeTierPool: List<FreePoolEndpointPayload> = emptyList(),
        /** Parallel Swarm DAG (default off → payload unchanged). When true, runner may split into 2..3 disjoint subtasks. */
        val parallelSwarmEnabled: Boolean = false,
        /** Swarm sub-branch ceiling, clamped to 2..3 on the wire. */
        val swarmMaxBranches: Int = 3,
        val voiceTranscript: String = "",
        /** What the user wants of every job. */
        val instructions: String = "",
        val visualProofEnabled: Boolean = false,
        /**
         * Locked red line: production callers must keep this `false` (see [enforceRedLines]).
         * The field exists for 1:1 wire parity with `VpsJobSpec`; it is never serialized as
         * `true` by this client — merging happens explicitly via [mergePullRequest] after
         * the 5-gate CI check, never implicitly at job creation.
         */
        val allowAutoMerge: Boolean = false,
        /** When true (and [releaseTag] non-blank) the runner may publish a Release after a verified merge. */
        val autoRelease: Boolean = false,
        val releaseTag: String = "",
        /** Evolution replay: run on [evalBaseSha], never push/PR/merge, decide with [evalVerifyCommand]. */
        val evalOnly: Boolean = false,
        val evalBaseSha: String = "",
        val evalVerifyCommand: String = "",
        /** Runner knobs evolution measures; null keeps the runner's default and the payload unchanged. */
        val spinBreakerEnforce: Boolean? = null,
        val spinBreakerThreshold: Int? = null,
        val l1RecentTurns: Int? = null,
        /**
         * Measured settings as job fields (`EvolvableConfig.runnerFields`): every value in a replay, only what
         * evolution moved in a real job. Applied last, so it is exactly what the measurement ran with.
         */
        val tuning: JSONObject? = null,
        /** The chat this message belongs to. Null for a job that stands alone, such as one of a bot. */
        val conversation: Conversation? = null,
        /** Set when the chat makes a film out of code. It has no repository then. */
        val film: FilmWish? = null,
        /** The user's GitHub key. Without it the runner falls back to the one in its own environment, which may have expired. */
        val githubToken: String = "",
    )

    /**
     * One message of a chat. The runner lets the model decide whether to answer, to read or to change code, and goes on
     * where the last job of the same chat stopped. A runner that knows no chats works on the prompt of the job instead.
     */
    data class Conversation(
        val id: String,
        /** The message as the user sees it in the chat. */
        val message: String,
        /** What was said before it, oldest first, for a runner that does not remember this chat. */
        val history: List<Turn> = emptyList(),
        /** Files of the pictures attached to the message, as [com.suarez.coder.media.ImagePrep] wrote them. */
        val images: List<String> = emptyList(),
        /** Set once the user went back to an earlier point of the chat. */
        val wentBack: WentBack? = null,
        /** The chat that this one was split off from, or empty. The runner starts the new one with the code of that point. */
        val splitFrom: String = "",
    ) {
        data class Turn(
            val fromUser: Boolean,
            val text: String,
            /** How many pictures came with it. */
            val pictures: Int = 0,
        )

        data class WentBack(
            /** How many turns of the history were left then. Later ones were said after it. */
            val at: Int,
            val keepsCode: Boolean,
        )

        fun toJson(): JSONObject {
            val json = JSONObject().put("id", id).put("message", message).put("history", JSONArray(history.map { turnJson(it) }))
            if (images.isNotEmpty()) json.put("images", picturesJson(images))
            if (wentBack != null) json.put("wentBack", JSONObject().put("at", wentBack.at).put("keepsCode", wentBack.keepsCode))
            if (splitFrom.isNotEmpty()) json.put("splitFrom", splitFrom)
            return json
        }

        private fun turnJson(turn: Turn): JSONObject {
            val json = JSONObject().put("role", if (turn.fromUser) "user" else "assistant").put("text", turn.text)
            return if (turn.pictures > 0) json.put("images", turn.pictures) else json
        }
    }

    /** Wire shape of one free endpoint (`VpsFreePoolEndpoint` on the runner). apiKey never logged. */
    data class FreePoolEndpointPayload(
        val id: String,
        val label: String = "",
        val provider: String = "",
        val model: String = "",
        val baseUrl: String = "",
        val apiKey: String = "",
        val rpmLimit: Int = 15,
        val tpmLimit: Int = 60_000,
        val priority: Int = 0,
        val enabled: Boolean = true,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("label", label)
                .put("provider", provider)
                .put("model", model)
                .put("baseUrl", baseUrl)
                .put("apiKey", apiKey)
                .put("rpmLimit", rpmLimit)
                .put("tpmLimit", tpmLimit)
                .put("priority", priority)
                .put("enabled", enabled)
    }

    data class CreatedJob(
        val jobId: String,
        val status: String = "queued",
        val branch: String? = null,
    )

    /** Tek `(role, model)` kullanım satırı; VPS `modelBreakdown` JSONArray öğesi. */
    data class ModelUsageEntry(
        val role: String,
        val model: String,
        val calls: Int = 0,
        val inputTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val cachePct: Int = 0,
        val estimatedUsd: Double = 0.0,
    )

    data class VisualProofSummary(
        val artifactCount: Int,
        val passed: Boolean,
        val pixelDiffPct: Double?,
        val dimensionMismatch: Boolean,
    )

    /**
     * VPS `job_summary` olayındaki yapılandırılmış Türkçe başarısızlık özeti (`failureSummary`).
     * Alan adları `JobFailureSummaryFormatter.Summary.toJson()` ile 1:1 eşleşir:
     * `paragraph`, `nextStep`, isteğe bağlı `category` ve `resumable`.
     */
    data class FailureSummary(
        val paragraph: String = "",
        val nextStep: String = "",
        val category: String = "",
        val resumable: Boolean = true,
    ) {
        val hasContent: Boolean
            get() = paragraph.isNotBlank() || nextStep.isNotBlank()
    }

    data class TelemetrySnapshot(
        val durationMs: Long = 0L,
        val inputTokens: Long = 0L,
        val outputTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val estimatedUsd: Double = 0.0,
        val hasEstimatedUsd: Boolean = false,
        val model: String = "",
        val footer: String = "",
        val elapsedMs: Long = 0L,
        val whatWasDone: String = "",
        val modelBreakdown: List<ModelUsageEntry> = emptyList(),
        val visualProof: VisualProofSummary? = null,
        val failureSummary: FailureSummary? = null,
        // Safe auto-merge / release outcome (server `completed` + `auto_merge`/`release_published` SSE).
        val merged: Boolean = false,
        val mergeSha: String = "",
        val prNumber: Int = 0,
        val releaseUrl: String = "",
        val releaseTag: String = "",
    ) {
        val hasUsage: Boolean
            get() = inputTokens > 0L || outputTokens > 0L || cachedTokens > 0L || estimatedUsd > 0.0

        val hasAny: Boolean
            get() =
                durationMs > 0L || elapsedMs > 0L || hasUsage || footer.isNotBlank() || whatWasDone.isNotBlank() ||
                    modelBreakdown.isNotEmpty() || visualProof != null || failureSummary != null || merged || prNumber > 0 ||
                    releaseUrl.isNotBlank() || releaseTag.isNotBlank()

        /** Gerçek iş süresi: önce `elapsedMs`, yoksa eski `durationMs`. */
        val effectiveElapsedMs: Long
            get() = if (elapsedMs > 0L) elapsedMs else durationMs
    }

    data class JobEvent(
        val id: String?,
        val type: String,
        val data: String,
        val json: JSONObject? = null,
    ) {
        private val effectiveType: String =
            type.lowercase().ifBlank {
                json?.optString("type").orEmpty().lowercase()
            }

        private val effectiveStatus: String = json?.optString("status").orEmpty().lowercase()

        val message: String
            get() =
                json?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: json?.optString("summary")?.takeIf { it.isNotBlank() }
                    ?: json?.optString("text")?.takeIf { it.isNotBlank() }
                    ?: data

        val isTelemetry: Boolean
            get() = effectiveType in TELEMETRY_EVENT_TYPES || effectiveType in MERGE_RELEASE_EVENT_TYPES

        /** `auto_merge` / `release_published` outcome carried by this event, if any. */
        val mergeRelease: TelemetrySnapshot?
            get() = if (effectiveType in MERGE_RELEASE_EVENT_TYPES) parseTelemetry(json) else null

        val telemetry: TelemetrySnapshot?
            get() = parseTelemetry(json)

        val isJobSummary: Boolean
            get() = effectiveType == "job_summary"

        val failureSummary: FailureSummary?
            get() = parseFailureSummary(json)

        /** True when the job ended with an answer and changed nothing. */
        val isAnswer: Boolean
            get() = json?.optBoolean("answered", false) == true

        /** What the model said to the user at the end; empty for runners that only write a report. */
        val answer: String
            get() = json?.optString("answer").orEmpty().trim()

        /** Messages of the user that reached the job too late to be read. */
        val unreadMessages: List<String>
            get() {
                val unread = json?.optJSONArray("unreadMessages") ?: return emptyList()
                return (0 until unread.length()).map { unread.optString(it).trim() }.filter { it.isNotEmpty() }
            }

        val isStalled: Boolean
            get() = effectiveType in STALLED_EVENT_TYPES || effectiveStatus in STALLED_EVENT_TYPES

        val isFailed: Boolean
            get() = effectiveType in FAILED_EVENT_TYPES || effectiveStatus in FAILED_EVENT_TYPES

        val isCancelled: Boolean
            get() = effectiveType in CANCELLED_EVENT_TYPES || effectiveStatus in CANCELLED_EVENT_TYPES

        val isTerminal: Boolean
            get() =
                if (effectiveType == "job_summary") {
                    json?.optBoolean("terminal", false) == true
                } else {
                    json?.optBoolean("terminal", false) == true ||
                        effectiveType in TERMINAL_EVENT_TYPES ||
                        effectiveStatus in TERMINAL_EVENT_TYPES
                }
    }

    data class ControlResult(
        val ok: Boolean,
        val action: JobControlAction,
        val status: String,
        val code: Int,
        val message: String = "",
    )

    data class ToolResult(
        val tool: String,
        val code: Int,
        val body: String,
    )

    /** `POST /v2/pulls/merge` sonucu; hata metinleri token içermez (bkz. [redactSecret]). */
    data class MergePullRequestResult(
        val ok: Boolean,
        val merged: Boolean,
        val prNumber: Int = 0,
        val mergeSha: String = "",
        val code: Int = 0,
        val message: String = "",
    )

    /** `POST /v2/releases/publish` sonucu; hata metinleri token içermez. */
    data class PublishReleaseResult(
        val ok: Boolean,
        val published: Boolean,
        val releaseTag: String = "",
        val releaseUrl: String = "",
        val code: Int = 0,
        val message: String = "",
    )

    class PersistentRunnerException(
        val code: Int,
        message: String,
        /** HTTP 409: the job that already works on this chat or branch. */
        val runningJobId: String = "",
    ) : IOException(message)

    /** Wake sonrası benimsenen adres. [notice] yalnızca sslip.io IP değişiminde doludur. */
    data class WakeUrlUpdate(
        val url: String,
        val notice: String?,
    )

    fun buildCreateJobPayload(req: CreateJobRequest): JSONObject {
        require(req.repo.isNotBlank() || req.film != null) { "Depo boş olamaz." }
        require(req.baseBranch.isNotBlank() || req.film != null) { "Temel dal boş olamaz." }
        require(req.prompt.isNotBlank()) { "Görev boş olamaz." }
        require(req.maxBudgetUsd.isFinite() && req.maxBudgetUsd >= 0.0) { "Geçersiz bütçe." }
        val safeRedLines = enforceRedLines(req.redLines)
        val redLinesJson =
            JSONObject()
                .put("allowAutoMerge", false)
                .put("blockMain", true)
        if (safeRedLines.lockedArchitectModel.isNotBlank()) {
            redLinesJson.put("lockedArchitectModel", safeRedLines.lockedArchitectModel)
        }
        val bindingsArr =
            JSONArray().apply {
                req.modelBindings.forEach { put(it.toJson()) }
            }
        val payload =
            JSONObject()
                .put("repo", req.repo.trim())
                .put("baseBranch", req.baseBranch.trim())
                .put("prompt", req.prompt)
                .put("modelBindings", bindingsArr)
                .put("redLines", redLinesJson)
        req.npuSemanticHints?.let { payload.put("npu_semantic_hints", it) }
        req.newBranch
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?.let { payload.put("newBranch", it) }
        req.maxWorkerTurns?.takeIf { it > 0 }?.let { payload.put("maxWorkerTurns", it) }
        payload.put("autoRebase", req.autoRebase)
        payload.put("waitForCi", req.waitForCi)
        if (!req.ciInBackground) payload.put("ciInBackground", false)
        payload.put("enableCriticReview", req.enableCriticReview)
        payload.put("maxCriticReviewCycles", req.maxCriticReviewCycles.coerceIn(0, 3))
        payload.put("maxCiRepairCycles", req.maxCiRepairCycles.coerceIn(0, 5))
        if (req.maxBudgetUsd > 0.0) payload.put("maxBudgetUsd", req.maxBudgetUsd)
        req.branchPrefix
            .trim()
            .takeIf { it.isNotBlank() }
            ?.let { payload.put("branchPrefix", it) }
        if (req.pushWipCheckpoint) payload.put("pushWipCheckpoint", true)
        if (req.freeTierMode) {
            payload.put("freeTierMode", true)
            payload.put("freeTierPool", JSONArray().apply { req.freeTierPool.forEach { put(it.toJson()) } })
        }
        if (req.parallelSwarmEnabled) {
            payload.put("parallelSwarmEnabled", true)
            payload.put("swarmMaxBranches", req.swarmMaxBranches.coerceIn(2, 3))
        }
        if (req.instructions.isNotBlank()) payload.put("instructions", req.instructions.trim())
        req.voiceTranscript
            .trim()
            .take(600)
            .takeIf { it.isNotBlank() }
            ?.let { payload.put("voiceTranscript", it) }
        if (req.visualProofEnabled) payload.put("visualProofEnabled", true)
        // Locked: allowAutoMerge is never sent as true from production callers; the runner
        // also forces it false server-side. Only forward autoRelease/releaseTag when opted in.
        if (req.autoRelease) {
            payload.put("autoRelease", true)
            req.releaseTag
                .trim()
                .takeIf { it.isNotBlank() }
                ?.let { payload.put("releaseTag", it) }
        }
        req.spinBreakerEnforce?.let { payload.put("spinBreakerEnforce", it) }
        req.spinBreakerThreshold?.let { payload.put("spinBreakerThreshold", it.coerceIn(2, 6)) }
        req.l1RecentTurns?.let { payload.put("l1RecentTurns", it.coerceIn(2, 8)) }
        if (req.evalOnly) {
            payload.put("evalOnly", true).put("autoRebase", false).put("waitForCi", false)
            if (req.evalBaseSha.isNotBlank()) payload.put("evalBaseSha", req.evalBaseSha.trim())
            if (req.evalVerifyCommand.isNotBlank()) payload.put("evalVerifyCommand", req.evalVerifyCommand.trim())
        }
        req.conversation?.let { payload.put("conversation", it.toJson()) }
        req.film?.let { payload.put("film", it.toJson()) }
        if (req.film == null && req.githubToken.isNotBlank()) payload.put("githubToken", req.githubToken.trim())
        req.tuning?.let { t -> t.keys().forEach { k -> payload.put(k, t.get(k)) } }
        return payload
    }

    /** `GET /v2/jobs/health`; failures preserve the last successfully cached toolkit snapshot. */
    suspend fun refreshInstalledTools(): List<String> {
        if (cleanBaseUrl.isBlank()) return installedTools()
        val req =
            Request
                .Builder()
                .url("$cleanBaseUrl/v2/jobs/health")
                .header("Accept", "application/json")
                .withAuth()
                .get()
                .build()
        val client =
            http
                .newBuilder()
                .callTimeout(CREATE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = runCatching { Http.execute(req, client) }.getOrNull() ?: return installedTools()
        if (res.code !in 200..299) return installedTools()
        val obj = runCatching { JSONObject(res.body) }.getOrNull() ?: return installedTools()
        rememberInstalledTools(readInstalledTools(obj))
        return installedTools()
    }

    /** POST an app-side Hybrid tool request to the authenticated VPS runner; never executes locally. */
    suspend fun callTool(
        tool: String,
        payload: JSONObject,
    ): ToolResult {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        val endpoint =
            when (tool) {
                "run_shell" -> "shell"
                "verify_web_ui" -> "verify-web-ui"
                "security_gate" -> "security-gate"
                else -> throw IllegalArgumentException("Unsupported VPS tool: $tool")
            }
        val req =
            Request
                .Builder()
                .url("$cleanBaseUrl/v2/jobs/tools/$endpoint")
                .header("Accept", "application/json")
                .withAuth()
                .post(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
        val client =
            http
                .newBuilder()
                .callTimeout(TOOL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = Http.execute(req, client)
        val expectedBlockedGate = endpoint == "security-gate" && res.code == 422
        if (res.code !in 200..299 && !expectedBlockedGate) {
            throw PersistentRunnerException(res.code, "VPS tool $endpoint yanıtı (${res.code}): ${res.body.take(300)}")
        }
        return ToolResult(tool = endpoint, code = res.code, body = res.body)
    }

    /** What a runner says that heard that a message is being written. */
    class WarmUp(
        /** The mark of the skills and services that it has from an app; null when it is too old to take any. */
        val abilities: String?,
    )

    /**
     * `POST {sandboxUrl}/v2/jobs/warm`: tells the runner that a message about [repo] is being written. An answer also means that
     * the runner is there; null comes from one that does not know this or does not answer.
     */
    suspend fun warmUp(
        repo: String,
        baseBranch: String,
        githubToken: String = "",
    ): WarmUp? {
        if (cleanBaseUrl.isBlank()) return null
        val body = JSONObject().put("repo", repo).put("baseBranch", baseBranch)
        if (githubToken.isNotBlank()) body.put("githubToken", githubToken.trim())
        val (code, answer) = runCatchingCancellable { ask("POST", "/v2/jobs/warm", body) }.getOrNull() ?: return null
        return if (code in 200..299) WarmUp(if (answer.has("abilities")) answer.optString("abilities") else null) else null
    }

    /** One request to the runner: the code and the object of its answer, which is empty when it sent none. */
    internal suspend fun ask(
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutMs: Long = CONTROL_TIMEOUT_MS,
    ): Pair<Int, JSONObject> {
        val req =
            Request
                .Builder()
                .url(cleanBaseUrl + path)
                .header("Accept", "application/json")
                .withAuth()
                .method(method, body?.toString()?.toRequestBody(JSON_MEDIA))
                .build()
        val client =
            http
                .newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = withContext(Dispatchers.IO) { Http.execute(req, client) }
        return res.code to (runCatching { JSONObject(res.body) }.getOrNull() ?: JSONObject())
    }

    /** `POST {sandboxUrl}/v2/jobs`: Kalıcı VPS görevini başlatır ve `jobId` döner. */
    suspend fun createJob(req: CreateJobRequest): CreatedJob = postJob("/v2/jobs", req)

    /**
     * `POST {sandboxUrl}/v2/jobs/go-back`: takes the code of a chat and its pull requests back to where the chat ends now. No
     * model works for that. A runner that does not know it answers with 404.
     */
    suspend fun goBack(req: CreateJobRequest): CreatedJob = postJob("/v2/jobs/go-back", req)

    private suspend fun postJob(
        path: String,
        req: CreateJobRequest,
    ): CreatedJob {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        val payload = buildCreateJobPayload(req)
        val b =
            Request
                .Builder()
                .url("$cleanBaseUrl$path")
                .header("Accept", "application/json")
                .withAuth()
                .post(payload.toString().toRequestBody(JSON_MEDIA))
        val client =
            http
                .newBuilder()
                .callTimeout(CREATE_TIMEOUT_MS + uploadMs(req.conversation?.images.orEmpty()), TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = Http.execute(b.build(), client)
        if (res.code !in 200..299) {
            val running = if (res.code == 409) runCatching { JSONObject(res.body).optString("jobId") }.getOrDefault("") else ""
            throw PersistentRunnerException(res.code, "VPS $path hatası (${res.code}): ${res.body.take(300)}", running)
        }
        val obj =
            runCatching { JSONObject(res.body) }.getOrNull()
                ?: throw PersistentRunnerException(res.code, "Geçersiz $path JSON yanıtı")
        val jobId = obj.optString("jobId").ifBlank { obj.optString("job_id") }.ifBlank { obj.optString("id") }
        if (jobId.isBlank()) {
            throw PersistentRunnerException(res.code, "VPS $path yanıtında jobId eksik")
        }
        val status = obj.optString("status", "queued").ifBlank { "queued" }
        val branch = obj.optString("branch", "").ifBlank { null }
        return CreatedJob(jobId = jobId, status = status, branch = branch)
    }

    /**
     * `GET /v2/jobs` tel modeli: VPS koşucusundaki aktif + yakın zamanda sonlanmış işlerin özeti
     * (telefon dışında — MCP/bot — başlatılanlar dahil). `promptPreview` sunucu tarafında redakte edilir.
     */
    data class JobSummary(
        val jobId: String,
        val repo: String = "",
        val baseBranch: String = "",
        val newBranch: String = "",
        val status: String = "",
        val terminal: Boolean = false,
        val createdAtMs: Long = 0L,
        val startedAtMs: Long = 0L,
        val finishedAtMs: Long = 0L,
        val promptPreview: String = "",
        val durationMs: Long = 0L,
        val costUsd: Double = 0.0,
        val cacheHitPct: Int = 0,
        val model: String = "",
        val lastError: String = "",
        val failureSummary: FailureSummary? = null,
    ) {
        val isTerminalState: Boolean get() = terminal || status.lowercase(Locale.US) in TERMINAL_JOB_STATUSES

        companion object {
            private val TERMINAL_JOB_STATUSES = setOf("completed", "cancelled", "canceled", "error", "failed", "done", "interrupted", "hard_stop")

            fun fromJson(o: JSONObject): JobSummary? {
                val id = o.optString("jobId").trim().ifBlank { o.optString("job_id").trim() }
                if (id.isBlank()) return null
                val started = o.optLong("startedAtMs", 0L)
                val finished = o.optLong("finishedAtMs", 0L)
                return JobSummary(
                    jobId = id,
                    repo = o.optString("repo"),
                    baseBranch = o.optString("baseBranch"),
                    newBranch = o.optString("newBranch"),
                    status = o.optString("status"),
                    terminal = o.optBoolean("terminal", false),
                    createdAtMs = o.optLong("createdAtMs", 0L),
                    startedAtMs = started,
                    finishedAtMs = finished,
                    promptPreview = o.optString("promptPreview"),
                    durationMs = o.optLong("durationMs", 0L).takeIf { it > 0L } ?: if (started > 0L && finished > started) finished - started else 0L,
                    costUsd = o.optDouble("costUsd", 0.0),
                    cacheHitPct = o.optInt("cacheHitPct", 0),
                    model = o.optString("model"),
                    lastError = o.optString("lastError", "").trim(),
                    failureSummary = parseFailureSummary(o),
                )
            }
        }
    }

    /**
     * `GET {sandboxUrl}/v2/jobs?limit=N`: iş özetlerini newest-first döner (P6: kalıcı TAM geçmiş).
     * `limit <= 0` → sunucu TÜM geçmişi döner (hard cap yok); varsayılan 100.
     * Eski bir koşucu 404 dönerse `null` (liste desteklenmiyor); mevcut davranış %100 korunur.
     * Diğer HTTP hataları [PersistentRunnerException] fırlatır.
     */
    suspend fun listJobs(limit: Int = DEFAULT_JOBS_LIST_LIMIT): List<JobSummary>? {
        if (cleanBaseUrl.isBlank()) return null
        val safeLimit = limit.coerceAtLeast(0)
        return withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/jobs?limit=$safeLimit")
                    .header("Accept", "application/json")
                    .withAuth()
                    .get()
                    .build()
            val client =
                http
                    .newBuilder()
                    .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            val res = Http.execute(req, client)
            if (res.code == 404) return@withContext null
            if (res.code !in 200..299) {
                throw PersistentRunnerException(res.code, "VPS /v2/jobs liste hatası (${res.code})")
            }
            val obj =
                runCatching { JSONObject(res.body) }.getOrNull()
                    ?: throw PersistentRunnerException(res.code, "Geçersiz /v2/jobs liste JSON yanıtı")
            val arr = obj.optJSONArray("jobs") ?: JSONArray()
            (0 until arr.length()).mapNotNull { i -> arr.optJSONObject(i)?.let(JobSummary::fromJson) }
        }
    }

    /**
     * `GET {sandboxUrl}/v2/jobs/{jobId}`: zengin iş detayı/raporu (P6). Durum, özet, değişen
     * dosyalar, PR, maliyet & performans metrikleri ve kayıtlı olay zaman çizelgesi.
     * Eski koşucu (404) veya bilinmeyen iş → `null`.
     */
    suspend fun fetchJobDetail(jobId: String): VpsJobDetail? {
        if (cleanBaseUrl.isBlank()) return null
        val id = jobId.trim()
        if (id.isBlank()) return null
        return withContext(Dispatchers.IO) {
            val encodedId = URLEncoder.encode(id, "UTF-8")
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/jobs/$encodedId")
                    .header("Accept", "application/json")
                    .withAuth()
                    .get()
                    .build()
            val client =
                http
                    .newBuilder()
                    .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            val res = Http.execute(req, client)
            if (res.code == 404) return@withContext null
            if (res.code !in 200..299) {
                throw PersistentRunnerException(res.code, "VPS /v2/jobs/$encodedId detay hatası (${res.code})")
            }
            val obj =
                runCatching { JSONObject(res.body) }.getOrNull()
                    ?: throw PersistentRunnerException(res.code, "Geçersiz /v2/jobs detay JSON yanıtı")
            VpsJobDetail.fromEnvelope(obj) ?: VpsJobDetail.fromJson(obj)
        }
    }

    /**
     * `GET {sandboxUrl}/v2/jobs/{jobId}/events` akışından `job_summary` olayındaki
     * `failureSummary` alanını tek seferde okur (terminal işlerin kalıcı olay tekrarı dahil).
     * Eski koşucular (404), ağ hataları veya özet içermeyen işler için sessizce `null` döner.
     */
    suspend fun fetchJobFailureSummary(jobId: String): FailureSummary? {
        if (cleanBaseUrl.isBlank()) return null
        val id = jobId.trim()
        if (id.isBlank()) return null
        return withContext(Dispatchers.IO) {
            val encodedId = URLEncoder.encode(id, "UTF-8")
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/jobs/$encodedId/events")
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .withAuth()
                    .get()
                    .build()
            val client =
                http
                    .newBuilder()
                    .readTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (resp.code !in 200..299) return@use null
                    val bodyStream = resp.body?.byteStream() ?: return@use null
                    val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
                    var curType = ""
                    val curData = StringBuilder()
                    var found: FailureSummary? = null

                    fun inspectEvent(): Boolean {
                        if (curData.isEmpty() && curType.isBlank()) return false
                        val dataStr = curData.toString().trimEnd('\n')
                        val evtType = curType.lowercase(Locale.ROOT)
                        curType = ""
                        curData.setLength(0)
                        val obj =
                            runCatching {
                                if (dataStr.trimStart().startsWith("{")) JSONObject(dataStr) else null
                            }.getOrNull() ?: return false
                        val resolvedType = evtType.ifBlank { obj.optString("type").lowercase(Locale.ROOT) }
                        if (resolvedType == "job_summary" || obj.has("failureSummary")) {
                            parseFailureSummary(obj)?.let { found = it }
                        }
                        if (resolvedType == "job_summary") {
                            return obj.optBoolean("terminal", false)
                        }
                        val status = obj.optString("status").lowercase(Locale.ROOT)
                        return obj.optBoolean("terminal", false) ||
                            resolvedType in TERMINAL_EVENT_TYPES ||
                            status in TERMINAL_EVENT_TYPES
                    }

                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val line = reader.readLine() ?: break
                        when {
                            line.isEmpty() -> {
                                val isTerminal = inspectEvent()
                                if (found != null || isTerminal) break
                            }

                            line.startsWith(":") -> {
                                Unit
                            }

                            line.startsWith("event:") -> {
                                curType = line.removePrefix("event:").trim()
                            }

                            line.startsWith("data:") -> {
                                val piece =
                                    line.removePrefix("data:").let {
                                        if (it.startsWith(" ")) it.substring(1) else it
                                    }
                                if (curData.isNotEmpty()) curData.append('\n')
                                curData.append(piece)
                            }

                            line.trimStart().startsWith("{") -> {
                                if (curData.isNotEmpty()) curData.append('\n')
                                curData.append(line)
                            }
                        }
                    }
                    if (found == null) inspectEvent()
                    found
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }
    }

    /**
     * `GET {sandboxUrl}/v2/jobs/{jobId}/events`: `Last-Event-ID` başlığı destekli canlı SSE akışı.
     * Bağlantı koptuğunda (5G handoff / ekran kilidi / erken EOF) son `eventId` ile otomatik yeniden bağlanır.
     */
    suspend fun streamEvents(
        jobId: String,
        initialLastEventId: String? = null,
        idleTimeoutMs: Long = 65_000L,
        /** Also what the model is writing right now, as `live` events. They have no id and are never sent again. */
        live: Boolean = false,
        onEvent: suspend (JobEvent) -> Unit,
        onReconnect: (suspend (attempt: Int, lastEventId: String?, reason: String) -> Unit)? = null,
        onReconnected: (suspend (lastEventId: String?) -> Unit)? = null,
    ): JobEvent? {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        require(jobId.isNotBlank()) { "İş kimliği boş olamaz." }
        val encodedId = URLEncoder.encode(jobId.trim(), "UTF-8")
        val eventsUrl = "$cleanBaseUrl/v2/jobs/$encodedId/events"
        var lastEventId: String? = initialLastEventId?.takeIf { it.isNotBlank() }
        var consecutiveDisconnects = 0
        // En az 1 yeniden bağlanma olduktan sonra ilk canlı sinyalde (HTTP 200 / keepalive / event) bir kez tetiklenir.
        var reconnectedSignalPending = false

        val streamHttp =
            http
                .newBuilder()
                .readTimeout(idleTimeoutMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
                .callTimeout(0, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

        while (true) {
            currentCoroutineContext().ensureActive()
            val reqBuilder =
                Request
                    .Builder()
                    .url(eventsUrl)
                    .header("Accept", "text/event-stream")
                    .header("Cache-Control", "no-cache")
                    .withAuth()
            lastEventId?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("Last-Event-ID", it) }
            if (live) reqBuilder.header("X-Tessera-Live", "1")

            var receivedAnyInAttempt = false
            var failureReason: String? = null
            var terminalEvent: JobEvent? = null

            try {
                terminalEvent =
                    coroutineScope {
                        suspend fun notifyReconnectedOnce() {
                            if (reconnectedSignalPending) {
                                reconnectedSignalPending = false
                                onReconnected?.invoke(lastEventId)
                            }
                        }
                        val call = streamHttp.newCall(reqBuilder.build())
                        try {
                            async(Dispatchers.IO) { call.execute().use { resp ->
                                if (resp.code in 400..499) {
                                    val errBody = resp.body?.string().orEmpty()
                                    throw PersistentRunnerException(
                                        resp.code,
                                        "VPS SSE istemci hatası (${resp.code}): ${errBody.take(240)}",
                                    )
                                }
                                if (resp.code !in 200..299) {
                                    failureReason = "HTTP ${resp.code}"
                                    return@async null
                                }
                                val bodyStream =
                                    resp.body?.byteStream() ?: run {
                                        failureReason = "Boş SSE akışı"
                                        return@async null
                                    }
                                // HTTP 200 açıldı: reconnect sonrası ilk canlı sinyal.
                                notifyReconnectedOnce()
                                val reader = BufferedReader(InputStreamReader(bodyStream, Charsets.UTF_8))
                                var curId: String? = null
                                var curType: String = ""
                                val curData = StringBuilder()

                                suspend fun flushBuffer(): JobEvent? {
                                    if (curData.isEmpty() && curType.isBlank() && curId == null) return null
                                    val dataStr = curData.toString().trimEnd('\n')
                                    val evtJson =
                                        runCatching {
                                            if (dataStr.trimStart().startsWith("{")) JSONObject(dataStr) else null
                                        }.getOrNull()
                                    val resolvedId =
                                        curId?.takeIf { it.isNotBlank() }
                                            ?: evtJson?.optString("id")?.takeIf { it.isNotBlank() }
                                    val evt =
                                        JobEvent(
                                            id = resolvedId,
                                            type = curType.ifBlank { evtJson?.optString("type").orEmpty().ifBlank { "message" } },
                                            data = dataStr,
                                            json = evtJson,
                                        )
                                    curId = null
                                    curType = ""
                                    curData.setLength(0)

                                    receivedAnyInAttempt = true
                                    consecutiveDisconnects = 0
                                    onEvent(evt)
                                    if (!evt.id.isNullOrBlank()) {
                                        lastEventId = evt.id
                                    }
                                    return if (evt.isTerminal) evt else null
                                }

                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val line = reader.readLine() ?: break
                                    when {
                                        line.isEmpty() -> {
                                            flushBuffer()?.let { return@async it }
                                        }

                                        // `: keepalive` canlı sinyal
                                        line.startsWith(":") -> {
                                            notifyReconnectedOnce()
                                        }

                                        line.startsWith("id:") -> {
                                            curId = line.removePrefix("id:").trim()
                                        }

                                        line.startsWith("event:") -> {
                                            curType = line.removePrefix("event:").trim()
                                        }

                                        line.startsWith("data:") -> {
                                            val piece =
                                                line.removePrefix("data:").let {
                                                    if (it.startsWith(" ")) it.substring(1) else it
                                                }
                                            if (curData.isNotEmpty()) curData.append('\n')
                                            curData.append(piece)
                                        }

                                        else -> {
                                            if (line.trimStart().startsWith("{")) {
                                                if (curData.isNotEmpty()) curData.append('\n')
                                                curData.append(line)
                                            }
                                        }
                                    }
                                }
                                flushBuffer()?.let { return@async it }
                                failureReason = "Akış tamamlanmadan kapandı (EOF)"
                                null
                            } }.await()
                        } finally {
                            call.cancel()
                        }
                    }
            } catch (ce: CancellationException) {
                throw ce
            } catch (pe: PersistentRunnerException) {
                throw pe
            } catch (io: IOException) {
                currentCoroutineContext().ensureActive()
                failureReason = io.message ?: io::class.java.simpleName
            }

            if (terminalEvent != null) return terminalEvent

            if (receivedAnyInAttempt) {
                consecutiveDisconnects = 1
            } else {
                consecutiveDisconnects++
            }
            if (consecutiveDisconnects > maxReconnectAttempts) {
                throw PersistentRunnerException(
                    0,
                    "VPS SSE bağlantısı $maxReconnectAttempts denemeden sonra kurulamadı: ${failureReason.orEmpty()}",
                )
            }
            // Uçak modu / 5G geçişinde bayat soketleri temizle: yeniden bağlanmadan önce havuzu boşalt.
            // Blocking pool işi çağıran dispatcher'da (ana thread dahil) asla çalışmaz.
            withContext(Dispatchers.IO) { streamHttp.connectionPool.evictAll() }
            reconnectedSignalPending = true
            onReconnect?.invoke(consecutiveDisconnects, lastEventId, failureReason ?: "bağlantı koptu")
            val backoffMs = reconnectDelayMs(consecutiveDisconnects, reconnectBackoffMs)
            if (backoffMs > 0L) delay(backoffMs)
        }
    }

    /** `POST {sandboxUrl}/v2/jobs/{jobId}/control`: `pause` / `resume` / `cancel` komutu yollar. */
    suspend fun control(
        jobId: String,
        action: JobControlAction,
    ): ControlResult {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        // Blocking HTTP yürütmesi çağıran dispatcher'da (ana thread dahil) asla çalışmaz:
        // pause/resume/cancel mobilde NetworkOnMainThreadException fırlatamaz.
        return withContext(Dispatchers.IO) {
            val encodedId = URLEncoder.encode(jobId.trim(), "UTF-8")
            val payload = JSONObject().put("action", action.wire).toString()
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/jobs/$encodedId/control")
                    .header("Accept", "application/json")
                    .withAuth()
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .build()
            val client =
                http
                    .newBuilder()
                    .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            val res = Http.execute(req, client)
            val obj = runCatching { JSONObject(res.body) }.getOrNull()
            val ok = res.code in 200..299 && (obj?.optBoolean("ok", true) ?: true)
            val status = obj?.optString("status").orEmpty().ifBlank { action.wire }
            val message = obj?.optString("message").orEmpty().ifBlank { res.body.take(240) }
            ControlResult(ok = ok, action = action, status = status, code = res.code, message = message)
        }
    }

    /**
     * `POST {sandboxUrl}/v2/jobs/{jobId}/messages`: hands the user's message to the running worker (steering).
     * False when the job no longer accepts messages (finished, read-only) or the call failed.
     */
    suspend fun sendMessage(
        jobId: String,
        text: String,
        images: List<String> = emptyList(),
    ): Boolean {
        if (cleanBaseUrl.isBlank() || text.isBlank()) return false
        return withContext(Dispatchers.IO) {
            val encodedId = URLEncoder.encode(jobId.trim(), "UTF-8")
            val body = JSONObject().put("text", text)
            if (images.isNotEmpty()) body.put("images", picturesJson(images))
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl/v2/jobs/$encodedId/messages")
                    .header("Accept", "application/json")
                    .withAuth()
                    .post(body.toString().toRequestBody(JSON_MEDIA))
                    .build()
            val client =
                http
                    .newBuilder()
                    .callTimeout(CONTROL_TIMEOUT_MS + uploadMs(images), TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            runCatching {
                val res = Http.execute(req, client)
                res.code in 200..299 && (runCatching { JSONObject(res.body).optBoolean("ok", false) }.getOrDefault(false))
            }.getOrDefault(false)
        }
    }

    /** `GET {sandboxUrl}/v2/jobs/{jobId}/pictures/{number}`: what the agent saw in a step, or null when it is not there. [picture] is `jobId/number`. */
    suspend fun fetchPicture(picture: String): ByteArray? {
        val number = picture.substringAfterLast('/').toIntOrNull()
        val jobId = picture.substringBeforeLast('/', "")
        if (cleanBaseUrl.isBlank() || number == null || jobId.isEmpty()) return null
        val req =
            Request
                .Builder()
                .url("$cleanBaseUrl/v2/jobs/${URLEncoder.encode(jobId, "UTF-8")}/pictures/$number")
                .withAuth()
                .build()
        val client = http.newBuilder().callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS).followRedirects(false).followSslRedirects(false).build()
        return withContext(Dispatchers.IO) {
            runCatching {
                client.newCall(req).execute().use { res ->
                    val body = res.body ?: return@use null
                    // The runner sends small copies. More than this is something else.
                    body.source().request(MAX_PICTURE_BYTES + 1)
                    if (res.isSuccessful && body.source().buffer.size <= MAX_PICTURE_BYTES) body.bytes() else null
                }
            }.getOrNull()
        }
    }

    /** Sends a file of any size. */
    internal suspend fun upload(
        path: String,
        file: RequestBody,
    ): Pair<Int, JSONObject> {
        val req = Request.Builder().url(cleanBaseUrl + path).header("Accept", "application/json").withAuth().post(file).build()
        val client = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).followRedirects(false).followSslRedirects(false).build()
        val res = withContext(Dispatchers.IO) { Http.execute(req, client) }
        return res.code to (runCatching { JSONObject(res.body) }.getOrNull() ?: JSONObject())
    }

    /** Brings what stands at [path] to [target], which is only there once all of it is. */
    internal suspend fun download(
        path: String,
        target: File,
        onPercent: (Int) -> Unit,
    ) {
        val req = Request.Builder().url(cleanBaseUrl + path).withAuth().build()
        val client = http.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS).followRedirects(false).followSslRedirects(false).build()
        val call = client.newCall(req)
        coroutineScope {
            val work = async(Dispatchers.IO) { call.saveTo(target, onPercent) }
            try {
                work.await()
            } catch (e: CancellationException) {
                call.cancel()
                throw e
            }
        }
    }

    private fun Call.saveTo(
        target: File,
        onPercent: (Int) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        val part = File.createTempFile("film", ".part", target.parentFile)
        try {
            execute().use { res ->
                if (!res.isSuccessful) throw PersistentRunnerException(res.code, "Sunucu ${res.code} döndürdü")
                val body = res.body ?: throw PersistentRunnerException(res.code, "Sunucudan boş cevap geldi")
                val all = body.contentLength()
                var done = 0L
                part.outputStream().use { out ->
                    val from = body.byteStream()
                    val bytes = ByteArray(DOWNLOAD_BUFFER)
                    while (true) {
                        val n = from.read(bytes)
                        if (n < 0) break
                        out.write(bytes, 0, n)
                        done += n
                        if (all > 0) onPercent((done * 100 / all).toInt())
                    }
                }
                if (all > 0 && done != all) throw IOException("İndirme yarıda kaldı")
            }
            if (!part.renameTo(target)) throw IOException("Dosya yazılamadı: ${target.name}")
        } finally {
            part.delete()
        }
    }

    suspend fun pause(jobId: String): ControlResult = control(jobId, JobControlAction.PAUSE)

    suspend fun resume(jobId: String): ControlResult = control(jobId, JobControlAction.RESUME)

    suspend fun resumeJob(jobId: String): ControlResult = resume(jobId)

    suspend fun cancel(jobId: String): ControlResult = control(jobId, JobControlAction.CANCEL)

    /**
     * `POST /v2/pulls/merge` — explicit squash merge after the 5-gate CI check.
     * Field names match `VpsHttpServer.mergePullRequest` 1:1 (`repo`, `prNumber`,
     * `commitTitle`, `githubToken`). The token is sent only in the request body and is
     * redacted from every returned message.
     */
    suspend fun mergePullRequest(
        repo: String,
        prNumber: Int,
        commitTitle: String = "",
        githubToken: String = "",
    ): MergePullRequestResult {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        require(prNumber > 0) { "prNumber > 0 olmalı" }
        val payload =
            JSONObject()
                .put("repo", repo.trim())
                .put("prNumber", prNumber)
                .put("commitTitle", commitTitle.trim())
                .put("githubToken", githubToken.trim())
        val (code, body) = postJson("/v2/pulls/merge", payload)
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val merged = obj?.optBoolean("merged", false) == true
        val message =
            redactSecret(
                obj
                    ?.optString("message")
                    .orEmpty()
                    .ifBlank { obj?.optString("error").orEmpty() }
                    .ifBlank { if (merged) "squash merge tamamlandı" else body.take(240) },
                githubToken,
            )
        return MergePullRequestResult(
            ok = code in 200..299 && merged,
            merged = merged,
            prNumber = obj?.optInt("prNumber", prNumber) ?: prNumber,
            mergeSha = obj?.optString("mergeSha").orEmpty().ifBlank { obj?.optString("sha").orEmpty() },
            code = code,
            message = message,
        )
    }

    /**
     * `POST /v2/releases/publish` — publish a GitHub Release.
     * Field names match `VpsHttpServer.publishRelease` 1:1 (`repo`, `targetBranch`,
     * `tagName`, `name`, `body`, `githubToken`). Token never appears in returned messages.
     */
    suspend fun publishRelease(
        repo: String,
        targetBranch: String = "main",
        tagName: String = "",
        name: String = "",
        body: String = "",
        githubToken: String = "",
    ): PublishReleaseResult {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "Sandbox adresi boş.")
        val payload =
            JSONObject()
                .put("repo", repo.trim())
                .put("targetBranch", targetBranch.trim().ifBlank { "main" })
                .put("tagName", tagName.trim())
                .put("name", name.trim())
                .put("body", body)
                .put("githubToken", githubToken.trim())
        val (code, respBody) = postJson("/v2/releases/publish", payload)
        val obj = runCatching { JSONObject(respBody) }.getOrNull()
        val published = obj?.optBoolean("published", false) == true
        val message =
            redactSecret(
                obj
                    ?.optString("message")
                    .orEmpty()
                    .ifBlank { obj?.optString("error").orEmpty() }
                    .ifBlank { if (published) "release yayınlandı" else respBody.take(240) },
                githubToken,
            )
        return PublishReleaseResult(
            ok = code in 200..299 && published,
            published = published,
            releaseTag = obj?.optString("releaseTag").orEmpty().ifBlank { obj?.optString("tagName").orEmpty() },
            releaseUrl = obj?.optString("releaseUrl").orEmpty().ifBlank { obj?.optString("htmlUrl").orEmpty() },
            code = code,
            message = message,
        )
    }

    private suspend fun postJson(
        path: String,
        payload: JSONObject,
    ): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val req =
                Request
                    .Builder()
                    .url("$cleanBaseUrl$path")
                    .header("Accept", "application/json")
                    .withAuth()
                    .post(payload.toString().toRequestBody(JSON_MEDIA))
                    .build()
            val client =
                http
                    .newBuilder()
                    .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
            val res = Http.execute(req, client)
            res.code to res.body
        }

    /** One `entries[]` row of `AutopilotLedger.snapshot()` (no secrets are ever stored there). */
    data class AutopilotEntry(
        val repo: String,
        val fingerprint: String,
        val jobId: String,
        val startedAtMs: Long = 0L,
        val completedAtMs: Long? = null,
        val status: String = "active",
    )

    /**
     * `GET /v2/autopilot/status` snapshot, field-for-field with `AutopilotLedger.snapshot()`.
     * Note: the server's `recentEntries` is a count; the rows themselves live in `entries`.
     */
    data class AutopilotStatusSnapshot(
        val paused: Boolean = false,
        val pauseReason: String = "",
        val cooldownMs: Long = 0L,
        val maxActivePerRepo: Int = 0,
        val totalEntries: Int = 0,
        val activeEntries: Int = 0,
        val recentEntries: Int = 0,
        val entries: List<AutopilotEntry> = emptyList(),
        val allowAutoMerge: Boolean = false,
        val blockMain: Boolean = true,
    ) {
        val activeCount: Int
            get() = activeEntries
    }

    /** `POST /v2/autopilot/heal` request; field names match `VpsHttpServer.autopilotHeal` 1:1. */
    data class AutopilotHealRequest(
        val repo: String,
        val baseBranch: String = "main",
        val log: String = "",
        val commitSha: String = "",
        val source: String = "CI_RUN",
        val maxHealAttempts: Int? = null,
        val githubToken: String = "",
        val apiKey: String = "",
        val baseUrl: String = "",
        val model: String = "",
        /**
         * Optional locked role bindings (`ModelBindingPayload.toJson()` rows), matching
         * `VpsHttpServer.autopilotHeal` / `VpsAutopilotHealer.heal(bindings=...)`.
         * Serialized only when non-empty so older runners stay byte-compatible.
         */
        val bindings: List<JSONObject> = emptyList(),
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("repo", repo.trim())
                .put("baseBranch", baseBranch.trim().ifBlank { "main" })
                .put("log", log)
                .put("commitSha", commitSha.trim())
                .put("source", source.trim().ifBlank { "CI_RUN" })
                .apply {
                    maxHealAttempts?.let { put("maxHealAttempts", it) }
                    if (githubToken.isNotBlank()) put("githubToken", githubToken)
                    if (apiKey.isNotBlank()) put("apiKey", apiKey)
                    if (baseUrl.isNotBlank()) put("baseUrl", baseUrl)
                    if (model.isNotBlank()) put("model", model)
                    if (bindings.isNotEmpty()) {
                        put("bindings", JSONArray().apply { bindings.forEach { put(it) } })
                    }
                }

        /** Every secret carried by this request; used only to redact UI-facing messages. */
        fun secrets(): List<String> =
            buildList {
                if (githubToken.isNotBlank()) add(githubToken)
                if (apiKey.isNotBlank()) add(apiKey)
                bindings.forEach { b ->
                    b.optString("apiKey").takeIf { it.isNotBlank() }?.let { add(it) }
                }
            }
    }

    /** UI-facing heal outcome: 202 queued, 409 blocked, 422 not healable, else a safe failure. */
    sealed class AutopilotHealUiResult {
        data class Queued(
            val jobId: String,
            val branch: String,
            val fingerprint: String,
            val category: String,
        ) : AutopilotHealUiResult()

        data class Blocked(
            val status: String,
            val message: String,
            val retryAfterMs: Long = 0L,
        ) : AutopilotHealUiResult()

        data class NotHealable(
            val status: String,
            val category: String,
            val message: String,
        ) : AutopilotHealUiResult()

        data class Failed(
            val code: Int,
            val message: String,
        ) : AutopilotHealUiResult()
    }

    /** `GET /v2/autopilot/status` -> [AutopilotStatusSnapshot]. Errors never echo body or token. */
    suspend fun fetchAutopilotStatus(): AutopilotStatusSnapshot {
        val (code, body) = autopilotRequest("GET", "/v2/autopilot/status", null)
        if (code !in 200..299) throw PersistentRunnerException(code, autopilotErrorMessage(code))
        val obj =
            runCatching { JSONObject(body) }.getOrNull()
                ?: throw PersistentRunnerException(code, "Geçersiz otopilot durumu yanıtı")
        return parseAutopilotStatus(obj)
    }

    /** `POST /v2/autopilot/pause` with `{reason}` -> updated snapshot. */
    suspend fun pauseAutopilot(reason: String = ""): AutopilotStatusSnapshot {
        val payload = JSONObject().put("reason", reason.trim().take(500)).toString()
        val (code, body) = autopilotRequest("POST", "/v2/autopilot/pause", payload)
        if (code !in 200..299) throw PersistentRunnerException(code, autopilotErrorMessage(code))
        val obj =
            runCatching { JSONObject(body) }.getOrNull()
                ?: throw PersistentRunnerException(code, "Geçersiz otopilot durumu yanıtı")
        return parseAutopilotStatus(obj)
    }

    /** `POST /v2/autopilot/resume` (body optional on the server) -> updated snapshot. */
    suspend fun resumeAutopilot(): AutopilotStatusSnapshot {
        val (code, body) = autopilotRequest("POST", "/v2/autopilot/resume", JSONObject().toString())
        if (code !in 200..299) throw PersistentRunnerException(code, autopilotErrorMessage(code))
        val obj =
            runCatching { JSONObject(body) }.getOrNull()
                ?: throw PersistentRunnerException(code, "Geçersiz otopilot durumu yanıtı")
        return parseAutopilotStatus(obj)
    }

    /**
     * `POST /v2/autopilot/heal`: 202 -> [AutopilotHealUiResult.Queued], 409 -> Blocked
     * (PAUSED/COOLDOWN/QUOTA_EXCEEDED), 422 -> NotHealable, 401/network -> Failed.
     * Never throws for HTTP/network failures and never leaks tokens into messages.
     */
    suspend fun triggerAutopilotHeal(request: AutopilotHealRequest): AutopilotHealUiResult {
        val (code, body) =
            try {
                autopilotRequest("POST", "/v2/autopilot/heal", request.toJson().toString())
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                return AutopilotHealUiResult.Failed(0, "VPS'e ulaşılamadı. Bağlantıyı kontrol edip tekrar deneyin.")
            }
        // Server error text must never echo credentials back into a UI banner.
        val safeBody = redactSecrets(body, request.secrets())
        val obj = runCatching { JSONObject(safeBody) }.getOrNull()
        return when (code) {
            202 -> {
                AutopilotHealUiResult.Queued(
                    jobId = obj?.optString("jobId").orEmpty(),
                    branch = obj?.optString("branch").orEmpty(),
                    fingerprint = obj?.optString("fingerprint").orEmpty(),
                    category = obj?.optString("category").orEmpty(),
                )
            }

            409 -> {
                AutopilotHealUiResult.Blocked(
                    status = obj?.optString("status").orEmpty().ifBlank { "BLOCKED" },
                    message = blockedMessage(obj),
                    retryAfterMs = obj?.optLong("retryAfterMs", 0L) ?: 0L,
                )
            }

            422 -> {
                AutopilotHealUiResult.NotHealable(
                    status = obj?.optString("status").orEmpty().ifBlank { "NOT_HEALABLE" },
                    category = obj?.optString("category").orEmpty(),
                    message = obj?.optString("error").orEmpty().ifBlank { "Bu hata otomatik iyileştirilemez." },
                )
            }

            else -> {
                AutopilotHealUiResult.Failed(code, autopilotErrorMessage(code))
            }
        }
    }

    // ---- Overnight Red-Team & Repo Gardener (`/v2/gardener/*`, PR #162) ----

    /** `GET /v2/gardener/status` snapshot; field names match `GardenerLedger.snapshot()` + runner extras 1:1. */
    data class GardenerStatusSnapshot(
        val paused: Boolean = false,
        val pauseReason: String = "",
        val running: Boolean = false,
        val currentRunId: String = "",
        val totalRuns: Int = 0,
        val lastRunAtMs: Long = 0L,
        val recentReportsCount: Int = 0,
    )

    /** One `findings[]` row of `GardenerLedger.reportToJson()` (`lineNumber`→[line], `evidenceSnippet`→[summary]). */
    data class GardenerFindingItem(
        val id: String = "",
        val category: String = "",
        val severity: String = "",
        val filePath: String = "",
        val line: Int = 0,
        val title: String = "",
        val summary: String = "",
    )

    /**
     * One `GardenerLedger.reportToJson()` row. [allowAutoMerge]/[blockMain] are red lines:
     * parsers and fallbacks always force `false`/`true` regardless of the wire values.
     */
    data class GardenerReportSnapshot(
        val runId: String = "",
        val repo: String = "",
        val baseBranch: String = "main",
        val mode: String = "FULL_OVERNIGHT",
        val startedAtMs: Long = 0L,
        val finishedAtMs: Long = 0L,
        val scannedFiles: Int = 0,
        val newFindingCount: Int = 0,
        val suppressedDuplicateCount: Int = 0,
        val summary: String = "",
        val morningBriefMarkdown: String = "",
        val findings: List<GardenerFindingItem> = emptyList(),
        val allowAutoMerge: Boolean = false,
        val blockMain: Boolean = true,
    )

    /** `POST /v2/gardener/run` outcome: 200 COMPLETED, 409 PAUSED/ALREADY_RUNNING, 422 INVALID, 502 FAILED. */
    data class GardenerRunResult(
        val status: String = "FAILED",
        val running: Boolean = false,
        val currentRunId: String = "",
        val report: GardenerReportSnapshot? = null,
        val error: String? = null,
    )

    /** `GET /v2/gardener/status` -> snapshot, or null on any HTTP/transport/JSON failure (never throws). */
    suspend fun getGardenerStatus(): GardenerStatusSnapshot? {
        val (code, body) =
            try {
                gardenerRequest("GET", "/v2/gardener/status", null, CONTROL_TIMEOUT_MS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return null
            }
        if (code !in 200..299) return null
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        return parseGardenerStatus(obj, gardenerSecrets())
    }

    /** `GET /v2/gardener/reports?limit=...` -> reports normalized newest-first; empty on any failure. */
    suspend fun getGardenerReports(limit: Int = 5): List<GardenerReportSnapshot> {
        val safeLimit = limit.coerceIn(1, 20)
        val (code, body) =
            try {
                gardenerRequest("GET", "/v2/gardener/reports?limit=$safeLimit", null, CONTROL_TIMEOUT_MS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return emptyList()
            }
        if (code !in 200..299) return emptyList()
        return parseGardenerReports(body, gardenerSecrets())
    }

    /**
     * `POST /v2/gardener/run`. Never throws for HTTP/transport/JSON failures: 200 -> COMPLETED,
     * 409 -> PAUSED/ALREADY_RUNNING, 422 -> INVALID, anything else -> FAILED. [githubToken] is
     * sent only in the request body (when configured) and is redacted from every returned text.
     */
    suspend fun runGardener(
        repo: String,
        baseBranch: String = "main",
        mode: String = "FULL_OVERNIGHT",
        maxFindingsPerCategory: Int = 20,
        maxDraftPrs: Int = 3,
        maxCostUsd: Double = 0.50,
        githubToken: String? = null,
        force: Boolean = true,
    ): GardenerRunResult {
        val secrets = gardenerSecrets(githubToken)
        val normalizedMode = mode.trim().uppercase(Locale.ROOT)
        if (normalizedMode !in GARDENER_MODES) {
            return GardenerRunResult(status = "INVALID", error = "Geçersiz gardener modu: $normalizedMode")
        }
        if (repo.isBlank()) {
            return GardenerRunResult(status = "INVALID", error = "repo boş olamaz")
        }
        val payload =
            buildGardenerRunPayload(
                repo = repo,
                baseBranch = baseBranch,
                mode = normalizedMode,
                maxFindingsPerCategory = maxFindingsPerCategory,
                maxDraftPrs = maxDraftPrs,
                maxCostUsd = maxCostUsd,
                githubToken = githubToken,
                force = force,
            )
        val (code, body) =
            try {
                gardenerRequest("POST", "/v2/gardener/run", payload.toString(), GARDENER_RUN_TIMEOUT_MS)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                return GardenerRunResult(status = "FAILED", error = "VPS'e ulaşılamadı. Bağlantıyı kontrol edip tekrar deneyin.")
            }
        return parseGardenerRunResult(code, body, secrets)
    }

    /** `POST /v2/gardener/pause` with `{reason}` -> true only on HTTP 200 (never throws). */
    suspend fun pauseGardener(reason: String): Boolean {
        val payload = JSONObject().put("reason", reason.trim().take(500)).toString()
        return gardenerPauseResume("/v2/gardener/pause", payload)
    }

    /** `POST /v2/gardener/resume` -> true only on HTTP 200 (never throws). */
    suspend fun resumeGardener(): Boolean = gardenerPauseResume("/v2/gardener/resume", JSONObject().toString())

    private suspend fun gardenerPauseResume(
        path: String,
        payload: String,
    ): Boolean =
        try {
            val (code, _) = gardenerRequest("POST", path, payload, CONTROL_TIMEOUT_MS)
            code in 200..299
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            false
        }

    private fun gardenerSecrets(vararg extra: String?): List<String> =
        buildList {
            extra.forEach { it?.trim()?.takeIf { s -> s.isNotBlank() }?.let { s -> add(s) } }
            token.trim().takeIf { it.isNotBlank() }?.let { add(it) }
        }

    private suspend fun gardenerRequest(
        method: String,
        path: String,
        payload: String?,
        timeoutMs: Long,
    ): Pair<Int, String> {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "VPS adresi boş.")
        val builder =
            Request
                .Builder()
                .url("$cleanBaseUrl$path")
                .header("Accept", "application/json")
                .withAuth()
        if (method == "GET") {
            builder.get()
        } else {
            builder.post((payload ?: "{}").toRequestBody(JSON_MEDIA))
        }
        val client =
            http
                .newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = Http.execute(builder.build(), client)
        return res.code to res.body
    }

    /** Replaces any occurrence of [secrets] in [text] with `***` (UI banners never leak credentials). */
    internal fun redactSecrets(
        text: String,
        secrets: List<String>,
    ): String =
        secrets
            .filter { it.isNotBlank() }
            .fold(text) { acc, secret -> acc.replace(secret, "***") }

    private fun blockedMessage(obj: JSONObject?): String =
        when (obj?.optString("status").orEmpty()) {
            "PAUSED" -> obj?.optString("error").orEmpty().ifBlank { "Otopilot duraklatıldı." }
            "COOLDOWN" -> "Aynı hata için bekleme süresi dolmadı; biraz sonra tekrar deneyin."
            "QUOTA_EXCEEDED" -> "Aktif iyileştirme kotası doldu."
            else -> obj?.optString("error")?.ifBlank { "İyileştirme şu an engellendi." } ?: "İyileştirme şu an engellendi."
        }

    private fun autopilotErrorMessage(code: Int): String =
        when (code) {
            0 -> "VPS adresi boş."
            401 -> "VPS kimlik doğrulaması başarısız (401)."
            404 -> "VPS üzerinde otopilot ucu bulunamadı (404)."
            in 500..599 -> "VPS sunucu hatası ($code)."
            else -> "VPS isteği başarısız ($code)."
        }

    private suspend fun autopilotRequest(
        method: String,
        path: String,
        payload: String?,
    ): Pair<Int, String> {
        if (cleanBaseUrl.isBlank()) throw PersistentRunnerException(0, "VPS adresi boş.")
        val builder =
            Request
                .Builder()
                .url("$cleanBaseUrl$path")
                .header("Accept", "application/json")
                .withAuth()
        if (method == "GET") {
            builder.get()
        } else {
            builder.post((payload ?: "{}").toRequestBody(JSON_MEDIA))
        }
        val client =
            http
                .newBuilder()
                .callTimeout(CONTROL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        val res = Http.execute(builder.build(), client)
        return res.code to res.body
    }

    private fun Request.Builder.withAuth(): Request.Builder =
        apply {
            if (token.isNotBlank()) header("Authorization", "Bearer $token")
        }

    companion object {
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        const val CREATE_TIMEOUT_MS = 15_000L
        private const val DOWNLOAD_BUFFER = 64 * 1024
        const val CONTROL_TIMEOUT_MS = 10_000L
        private const val MAX_PICTURE_BYTES = 3_000_000L

        /** A phone on a weak network still sends this much in a second. */
        private const val SLOWEST_UPLOAD_BYTES = 40_000L

        /** How much longer a request may take because of the pictures in it. */
        private fun uploadMs(images: List<String>): Long = images.sumOf { File(it).length() } * 4 / 3 * 1_000L / SLOWEST_UPLOAD_BYTES

        /** The pictures as the runner takes them. One whose file is gone is left out. */
        private fun picturesJson(images: List<String>): JSONArray =
            JSONArray(
                images.map(::File).filter { it.isFile }.map { file ->
                    val mime = if (file.extension.equals("png", ignoreCase = true)) "image/png" else "image/jpeg"
                    JSONObject().put("mime", mime).put("data", Base64.getEncoder().encodeToString(file.readBytes()))
                },
            )

        /** `GET /v2/jobs?limit=N` varsayılanı (P6: tam kalıcı geçmiş; sunucu `limit=0` → tümü). */
        const val DEFAULT_JOBS_LIST_LIMIT = 100

        /** Eski sunucu sözleşmesiyle uyum için korunur; yeni akışta hard cap uygulanmaz. */
        const val MAX_JOBS_LIST_LIMIT = 50

        // `vps_run_shell` accepts up to 600 seconds; allow the remote command to finish plus a small response margin.
        const val TOOL_TIMEOUT_MS = 11 * 60_000L
        const val DEFAULT_MAX_RECONNECTS = 20
        const val DEFAULT_RECONNECT_BACKOFF_MS = 2_000L
        const val MAX_RECONNECT_BACKOFF_MS = 15_000L

        /**
         * Yumuşak üstel geri çekilme: `base -> 2*base -> 4*base -> ... -> max 15s`.
         * Testlerin verdiği özel küçük `reconnectBackoffMs` değerleri aynen korunur (üstel büyür, tavan 15 sn).
         */
        fun reconnectDelayMs(
            attempt: Int,
            baseMs: Long = DEFAULT_RECONNECT_BACKOFF_MS,
        ): Long {
            if (baseMs <= 0L) return 0L
            if (baseMs >= MAX_RECONNECT_BACKOFF_MS) return MAX_RECONNECT_BACKOFF_MS
            val shift = (attempt - 1).coerceIn(0, 16)
            return minOf(baseMs * (1L shl shift), MAX_RECONNECT_BACKOFF_MS)
        }

        private val TELEMETRY_EVENT_TYPES = setOf("telemetry", "usage")
        private val MERGE_RELEASE_EVENT_TYPES = setOf("auto_merge", "release_published")

        /** Extracts a PR number from a GitHub PR URL, or 0 when absent/invalid. */
        fun prNumberFromUrl(prUrl: String?): Int {
            val url = prUrl?.trim().orEmpty()
            if (url.isBlank()) return 0
            return Regex("""/pull/(\d+)""")
                .find(url)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: 0
        }

        /** Strips [secret] (and bearer-shaped tokens) from any user-visible message. */
        fun redactSecret(
            text: String,
            secret: String = "",
        ): String {
            var out = text
            if (secret.isNotBlank()) out = out.replace(secret, "***")
            return out.replace(Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]+"), "Bearer ***")
        }

        private val STALLED_EVENT_TYPES = setOf("stalled", "watchdog_stagnation", "watchdog")

        fun parseTelemetry(json: JSONObject?): TelemetrySnapshot? {
            if (json == null) return null
            val durationMs = json.optLong("durationMs", json.optLong("elapsedMs", 0L)).coerceAtLeast(0L)
            val inputTokens = json.optLong("inputTokens", 0L).coerceAtLeast(0L)
            val outputTokens = json.optLong("outputTokens", 0L).coerceAtLeast(0L)
            val cachedTokens = json.optLong("cachedTokens", 0L).coerceAtLeast(0L)
            val hasUsd = json.has("estimatedUsd")
            val estimatedUsd =
                json.optDouble("estimatedUsd", 0.0).let {
                    if (it.isNaN() || it < 0.0) 0.0 else it
                }
            val model = json.optString("model").ifBlank { json.optString("outerModel") }.trim()
            val footer = json.optString("footer").trim()
            val elapsedMs = json.optLong("elapsedMs", 0L).coerceAtLeast(0L)
            val whatWasDone = json.optString("whatWasDone").trim()
            val snap =
                TelemetrySnapshot(
                    durationMs = durationMs,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    cachedTokens = cachedTokens,
                    estimatedUsd = estimatedUsd,
                    hasEstimatedUsd = hasUsd,
                    model = model,
                    footer = footer,
                    elapsedMs = elapsedMs,
                    whatWasDone = whatWasDone,
                    modelBreakdown = parseModelBreakdown(json.optJSONArray("modelBreakdown")),
                    visualProof = parseVisualProof(json),
                    failureSummary = parseFailureSummary(json),
                    merged = json.optBoolean("merged", false),
                    mergeSha = json.optString("mergeSha").trim(),
                    prNumber = json.optInt("prNumber", 0).coerceAtLeast(0),
                    releaseUrl = json.optString("releaseUrl").trim(),
                    releaseTag = json.optString("releaseTag").trim().ifBlank { json.optString("tagName").trim() },
                )
            return snap.takeIf { it.hasAny }
        }

        fun parseVisualProof(json: JSONObject?): VisualProofSummary? {
            if (json == null) return null
            val nested = json.optJSONObject("visualProof")
            val src =
                nested
                    ?: json.takeIf { it.has("artifactCount") || it.has("pixelDiffPct") || it.has("dimensionMismatch") }
                    ?: return null
            val pixelDiffPct =
                if (!src.has("pixelDiffPct") || src.isNull("pixelDiffPct")) {
                    null
                } else {
                    src.optDouble("pixelDiffPct", Double.NaN).takeIf { !it.isNaN() && !it.isInfinite() }
                }
            return VisualProofSummary(
                artifactCount = src.optInt("artifactCount", 0).coerceAtLeast(0),
                passed = src.optBoolean("passed", false),
                pixelDiffPct = pixelDiffPct,
                dimensionMismatch = src.optBoolean("dimensionMismatch", false),
            )
        }

        /**
         * `job_summary` SSE yükündeki `failureSummary` nesnesini (`paragraph`, `nextStep`,
         * isteğe bağlı `category` ve `resumable`) güvenli ve geriye uyumlu biçimde ayrıştırır.
         * Eski payload'larda alan yoksa veya içerik boşsa `null` döner.
         */
        fun parseFailureSummary(json: JSONObject?): FailureSummary? {
            if (json == null) return null
            val nested = json.optJSONObject("failureSummary")
            val src =
                nested
                    ?: json.takeIf { it.has("paragraph") || it.has("nextStep") }
                    ?: return null
            val paragraph = optCleanString(src, "paragraph")
            val nextStep = optCleanString(src, "nextStep")
            val category = optCleanString(src, "category")
            if (paragraph.isBlank() && nextStep.isBlank()) return null
            val resumable = if (src.has("resumable") && !src.isNull("resumable")) src.optBoolean("resumable", true) else true
            return FailureSummary(
                paragraph = paragraph,
                nextStep = nextStep,
                category = category,
                resumable = resumable,
            )
        }

        private fun optCleanString(
            obj: JSONObject,
            key: String,
        ): String = if (!obj.has(key) || obj.isNull(key)) "" else obj.optString(key, "").trim()

        /** VPS `modelBreakdown` JSONArray'sini güvenli biçimde ayrıştırır; bozuk öğeler atlanır. */
        fun parseModelBreakdown(arr: org.json.JSONArray?): List<ModelUsageEntry> {
            if (arr == null) return emptyList()
            val out = ArrayList<ModelUsageEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val role = o.optString("role").trim()
                val model = o.optString("model").trim()
                if (role.isBlank() && model.isBlank()) continue
                val input = o.optLong("inputTokens", 0L).coerceAtLeast(0L)
                val cached = o.optLong("cachedTokens", 0L).coerceAtLeast(0L)
                val cachePct =
                    if (o.has("cachePct")) {
                        o.optInt("cachePct", 0).coerceIn(0, 100)
                    } else if (input > 0L) {
                        ((cached * 100L) / input).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                val usd =
                    o.optDouble("estimatedUsd", 0.0).let { if (it.isNaN() || it < 0.0) 0.0 else it }
                out +=
                    ModelUsageEntry(
                        role = role,
                        model = model,
                        calls = o.optInt("calls", 0).coerceAtLeast(0),
                        inputTokens = input,
                        cachedTokens = cached,
                        outputTokens = o.optLong("outputTokens", 0L).coerceAtLeast(0L),
                        cachePct = cachePct,
                        estimatedUsd = usd,
                    )
            }
            return out
        }

        /** `elapsedMs` değerini Türkçe süre etiketine çevirir (`36dk 38sn`). */
        fun formatElapsedTurkish(elapsedMs: Long): String {
            val totalSec = elapsedMs.coerceAtLeast(0L) / 1000L
            val hours = totalSec / 3600L
            val minutes = (totalSec % 3600L) / 60L
            val seconds = totalSec % 60L
            return when {
                hours > 0L -> "${hours}sa ${minutes}dk"
                minutes > 0L -> "${minutes}dk ${seconds}sn"
                else -> "${seconds}sn"
            }
        }

        /** Rol anahtarını Türkçe etikete çevirir (VPS tarafıyla aynı sözlük). */
        fun turkishRoleLabel(role: String): String =
            when (role.trim().lowercase(Locale.ROOT)) {
                "planner" -> "Planlayıcı"
                "architect" -> "Mimar"
                "implementer", "worker", "agent" -> "Uygulayıcı"
                "critic", "verifier" -> "Eleştirmen"
                "swarm" -> "Sürü İşçisi"
                else -> role.trim().ifBlank { "Ajan" }
            }

        fun formatTelemetryFooter(snap: TelemetrySnapshot): String {
            if (snap.footer.isNotBlank()) return snap.footer
            val elapsedSec = snap.effectiveElapsedMs.coerceAtLeast(0L) / 1000L
            val dur = if (elapsedSec >= 60L) "${elapsedSec / 60L}dk ${elapsedSec % 60L}sn" else "${elapsedSec}sn"
            val tokIn = Pricing.formatTokens(snap.inputTokens.coerceAtLeast(0L))
            val tokOut = Pricing.formatTokens(snap.outputTokens.coerceAtLeast(0L))
            val tokenPart =
                if (snap.cachedTokens > 0L && snap.inputTokens > 0L) {
                    val pct = ((snap.cachedTokens * 100L) / snap.inputTokens).coerceIn(0L, 100L)
                    "$tokIn→$tokOut (%$pct)"
                } else {
                    "$tokIn→$tokOut"
                }
            val usdStr =
                when {
                    snap.estimatedUsd <= 0.0 -> "0.00"
                    snap.estimatedUsd < 0.01 -> String.format(Locale.US, "%.4f", snap.estimatedUsd)
                    else -> String.format(Locale.US, "%.2f", snap.estimatedUsd)
                }
            return "($dur · $tokenPart · \$$usdStr)"
        }

        private val FAILED_EVENT_TYPES = setOf("failed", "error", "hard_stop")
        private val CANCELLED_EVENT_TYPES = setOf("cancelled", "canceled")
        private val TERMINAL_EVENT_TYPES =
            setOf(
                "completed",
                "done",
                "failed",
                "error",
                "cancelled",
                "canceled",
                "hard_stop",
                "watchdog_stagnation",
                "stalled",
            )

        private val toolkitLock = Any()

        @Volatile private var cachedInstalledTools: List<String>? = null

        @Volatile private var cachedInstalledToolsAtMs: Long = 0L

        /** Retain the last non-empty snapshot but allow successful health probes to refresh it. */
        fun rememberInstalledTools(tools: List<String>) {
            val clean = tools.map { it.trim() }.filter { it.isNotBlank() }.distinct()
            if (clean.isEmpty()) return
            synchronized(toolkitLock) {
                cachedInstalledTools = clean
                cachedInstalledToolsAtMs = System.currentTimeMillis()
            }
        }

        fun installedTools(): List<String> = cachedInstalledTools ?: emptyList()

        fun installedToolsCacheIsStale(nowMs: Long = System.currentTimeMillis()): Boolean =
            cachedInstalledTools.isNullOrEmpty() || nowMs - cachedInstalledToolsAtMs >= INSTALLED_TOOLS_REFRESH_MS

        /**
         * One deterministic line for Hybrid/VPS-aware sessions.
         * Empty until a health response has been cached.
         */
        fun installedToolkitNote(): String {
            val tools = installedTools()
            if (tools.isEmpty()) return ""
            val set = tools.toSet()
            val hints =
                buildList {
                    if ("ktlint" in set) add("ktlint")
                    if ("sg" in set) add("sg")
                    if ("actionlint" in set || "yamllint" in set) add("actionlint/yamllint")
                    if ("gitleaks" in set) add("gitleaks")
                    if ("playwright" in set) add("playwright")
                    if ("tesseract" in set) add("tesseract")
                    if ("bun" in set || "tsc" in set || "uv" in set || "ruff" in set || "pytest" in set) add("bun/tsc/uv/ruff/pytest")
                    if ("gh" in set) add("gh")
                }
            val hintPart = if (hints.isEmpty()) "" else " hints=${hints.joinToString(",")}"
            return "VPS toolkit: ${tools.sorted().joinToString(",")}.$hintPart"
        }

        // ---- Gardener pure helpers (deterministic unit tests; no I/O, no secrets logged) ----

        val GARDENER_MODES: Set<String> = setOf("FULL_OVERNIGHT", "RED_TEAM_ONLY", "REPO_HYGIENE_ONLY")
        const val GARDENER_RUN_TIMEOUT_MS = 10 * 60_000L

        private val GITHUB_TOKEN_SHAPES =
            listOf(
                Regex("""gh[pousr]_[A-Za-z0-9_]{20,}"""),
                Regex("""github_pat_[A-Za-z0-9_]{20,}"""),
                Regex("""(?i)bearer\s+[A-Za-z0-9._\-]+"""),
                Regex("""(?i)(githubToken|ghToken|access_token|token)\s*[:=]\s*["']?[A-Za-z0-9._\-]{8,}"""),
            )

        /** Central gardener redaction: literal secrets + bearer/GitHub-token shapes -> `***`. */
        fun redactGardenerSecrets(
            text: String,
            secrets: List<String> = emptyList(),
        ): String {
            var out = text
            secrets.filter { it.isNotBlank() }.forEach { out = out.replace(it, "***") }
            GITHUB_TOKEN_SHAPES.forEach { out = out.replace(it, "***") }
            return out
        }

        /** `POST /v2/gardener/run` body; token only when configured, red lines always safe. */
        fun buildGardenerRunPayload(
            repo: String,
            baseBranch: String = "main",
            mode: String = "FULL_OVERNIGHT",
            maxFindingsPerCategory: Int = 20,
            maxDraftPrs: Int = 3,
            maxCostUsd: Double = 0.50,
            githubToken: String? = null,
            force: Boolean = true,
        ): JSONObject =
            JSONObject()
                .put("repo", repo.trim())
                .put("baseBranch", baseBranch.trim().ifBlank { "main" })
                .put("mode", mode.trim().uppercase(Locale.ROOT).ifBlank { "FULL_OVERNIGHT" })
                .put("maxFindingsPerCategory", maxFindingsPerCategory.coerceIn(1, 50))
                .put("maxDraftPrs", maxDraftPrs.coerceIn(0, 3))
                .put("maxCostUsd", if (maxCostUsd.isNaN() || maxCostUsd < 0.0) 0.50 else maxCostUsd)
                .put("force", force)
                .put("allowAutoMerge", false)
                .put("blockMain", true)
                .apply {
                    githubToken?.trim()?.takeIf { it.isNotBlank() }?.let { put("githubToken", it) }
                }

        /** Parses `GardenerLedger.snapshot()` + runner `running`/`currentRunId`; `recentReportsCount` ← `storedReports`. */
        fun parseGardenerStatus(
            obj: JSONObject,
            secrets: List<String> = emptyList(),
        ): GardenerStatusSnapshot =
            GardenerStatusSnapshot(
                paused = obj.optBoolean("paused", false),
                pauseReason = redactGardenerSecrets(obj.optString("pauseReason", ""), secrets),
                running = obj.optBoolean("running", false),
                currentRunId = obj.optString("currentRunId", ""),
                totalRuns = obj.optInt("totalRuns", 0).coerceAtLeast(0),
                lastRunAtMs = obj.optLong("lastRunAtMs", 0L).coerceAtLeast(0L),
                recentReportsCount =
                    obj.optInt("recentReportsCount", obj.optInt("storedReports", 0)).coerceAtLeast(0),
            )

        /** Parses one `reportToJson()` row; red lines forced safe even if the wire disagrees. */
        fun parseGardenerReport(
            obj: JSONObject,
            secrets: List<String> = emptyList(),
        ): GardenerReportSnapshot {
            val arr = obj.optJSONArray("findings") ?: JSONArray()
            val findings =
                (0 until arr.length()).mapNotNull { i ->
                    val f = arr.optJSONObject(i) ?: return@mapNotNull null
                    GardenerFindingItem(
                        id = f.optString("id", ""),
                        category = f.optString("category", ""),
                        severity = f.optString("severity", ""),
                        filePath = f.optString("filePath", ""),
                        line = f.optInt("lineNumber", f.optInt("line", 0)).coerceAtLeast(0),
                        title = redactGardenerSecrets(f.optString("title", ""), secrets),
                        summary =
                            redactGardenerSecrets(
                                f.optString("summary", "").ifBlank { f.optString("evidenceSnippet", "") },
                                secrets,
                            ),
                    )
                }
            return GardenerReportSnapshot(
                runId = obj.optString("runId", ""),
                repo = obj.optString("repo", ""),
                baseBranch = obj.optString("baseBranch", "main").ifBlank { "main" },
                mode = obj.optString("mode", "FULL_OVERNIGHT").ifBlank { "FULL_OVERNIGHT" },
                startedAtMs = obj.optLong("startedAtMs", 0L).coerceAtLeast(0L),
                finishedAtMs = obj.optLong("finishedAtMs", 0L).coerceAtLeast(0L),
                scannedFiles = obj.optInt("scannedFiles", 0).coerceAtLeast(0),
                newFindingCount = obj.optInt("newFindingCount", findings.size).coerceAtLeast(0),
                suppressedDuplicateCount = obj.optInt("suppressedDuplicateCount", 0).coerceAtLeast(0),
                summary = redactGardenerSecrets(obj.optString("summary", ""), secrets),
                morningBriefMarkdown = redactGardenerSecrets(obj.optString("morningBriefMarkdown", ""), secrets),
                findings = findings,
                allowAutoMerge = false,
                blockMain = true,
            )
        }

        /** Parses `GET /v2/gardener/reports` body (`reports[]`); normalized newest-first, blank runIds dropped. */
        fun parseGardenerReports(
            body: String,
            secrets: List<String> = emptyList(),
        ): List<GardenerReportSnapshot> {
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
            val arr = obj.optJSONArray("reports") ?: return emptyList()
            val parsed =
                (0 until arr.length()).mapNotNull { i ->
                    arr.optJSONObject(i)?.let { parseGardenerReport(it, secrets) }
                }
            return parsed
                .filter { it.runId.isNotBlank() }
                .sortedByDescending { it.finishedAtMs }
        }

        /**
         * Maps a `/v2/gardener/run` response to [GardenerRunResult]: 200 COMPLETED (report parsed),
         * 409 PAUSED/ALREADY_RUNNING (from body `status`), 422 INVALID, 502/other FAILED.
         * Broken JSON degrades to a controlled FAILED; every text field is secret-redacted.
         */
        fun parseGardenerRunResult(
            code: Int,
            body: String,
            secrets: List<String> = emptyList(),
        ): GardenerRunResult {
            val obj = runCatching { JSONObject(body) }.getOrNull()
            val wireStatus = obj?.optString("status", "").orEmpty().uppercase(Locale.ROOT)
            val error =
                redactGardenerSecrets(
                    obj?.optString("error", "").orEmpty().ifBlank { obj?.optString("message", "").orEmpty() },
                    secrets,
                ).takeIf { it.isNotBlank() }
            return when (code) {
                200 -> {
                    val report = obj?.let { parseGardenerReport(it, secrets) }
                    GardenerRunResult(
                        status = "COMPLETED",
                        running = obj?.optBoolean("running", false) ?: false,
                        currentRunId = obj?.optString("currentRunId", "").orEmpty(),
                        report = report?.takeIf { it.runId.isNotBlank() },
                        error = error,
                    )
                }

                409 -> {
                    GardenerRunResult(
                        status =
                            when (wireStatus) {
                                "PAUSED" -> "PAUSED"
                                "ALREADY_RUNNING" -> "ALREADY_RUNNING"
                                else -> "PAUSED"
                            },
                        running = obj?.optBoolean("running", wireStatus == "ALREADY_RUNNING") ?: false,
                        currentRunId = obj?.optString("currentRunId", "").orEmpty(),
                        report = null,
                        error = error ?: "Gardener şu an çalıştırılamıyor (409).",
                    )
                }

                422 -> {
                    GardenerRunResult(
                        status = "INVALID",
                        running = false,
                        currentRunId = obj?.optString("currentRunId", "").orEmpty(),
                        report = null,
                        error = error ?: "Gardener isteği geçersiz (422).",
                    )
                }

                else -> {
                    GardenerRunResult(
                        status = "FAILED",
                        running = obj?.optBoolean("running", false) ?: false,
                        currentRunId = obj?.optString("currentRunId", "").orEmpty(),
                        report = null,
                        error =
                            error
                                ?: if (code == 502) {
                                    "Gardener taraması başarısız (502)."
                                } else if (code == 0) {
                                    "VPS'e ulaşılamadı."
                                } else {
                                    "Gardener isteği başarısız ($code)."
                                },
                    )
                }
            }
        }

        /** Parses `AutopilotLedger.snapshot()`; `allowAutoMerge`/`blockMain` are forced safe. */
        fun parseAutopilotStatus(obj: JSONObject): AutopilotStatusSnapshot {
            val arr = obj.optJSONArray("entries") ?: JSONArray()
            val entries =
                (0 until arr.length()).mapNotNull { i ->
                    val e = arr.optJSONObject(i) ?: return@mapNotNull null
                    AutopilotEntry(
                        repo = e.optString("repo"),
                        fingerprint = e.optString("fingerprint"),
                        jobId = e.optString("jobId"),
                        startedAtMs = e.optLong("startedAtMs", 0L),
                        completedAtMs = if (e.isNull("completedAtMs")) null else e.optLong("completedAtMs", 0L),
                        status = e.optString("status", "active").ifBlank { "active" },
                    )
                }
            return AutopilotStatusSnapshot(
                paused = obj.optBoolean("paused", false),
                pauseReason = obj.optString("pauseReason", ""),
                cooldownMs = obj.optLong("cooldownMs", 0L),
                maxActivePerRepo = obj.optInt("maxActivePerRepo", 0),
                totalEntries = obj.optInt("totalEntries", entries.size),
                activeEntries = obj.optInt("activeEntries", 0),
                recentEntries = obj.optInt("recentEntries", 0),
                entries = entries,
                allowAutoMerge = false,
                blockMain = true,
            )
        }

        fun readInstalledTools(obj: JSONObject?): List<String> {
            val arr = obj?.optJSONArray("installedTools") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        }

        const val URL_UPDATED_NOTICE_PREFIX = "VPS yeni IP'ye güncellendi: "
        const val INSTALLED_TOOLS_REFRESH_MS = 5 * 60_000L

        private val SSLIP_HOST =
            Regex(
                "^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.sslip\\.io$",
            )

        /**
         * Wake JSON alan önceliği: `sandbox_url`, `sandboxUrl`, `url`, sonra `ip`
         * (`https://<ip>.sslip.io`). http(s) olmayan metinler yok sayılır.
         */
        fun parseWakeSandboxUrl(body: String): String? {
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
            sequenceOf("sandbox_url", "sandboxUrl", "url")
                .map { key -> obj.optString(key, "").trim() }
                .firstOrNull { isAcceptableSandboxUrl(it) }
                ?.let { return it.trim().trimEnd('/') }
            val ip = obj.optString("ip", "").trim()
            if (isIpv4(ip)) return "https://$ip.sslip.io"
            return null
        }

        /**
         * Kayıtlı adresten farklı bir wake URL'si varsa onu döner.
         * Bildirim yalnızca yeni adres `https://<ipv4>.sslip.io` biçimindeyse üretilir.
         */
        fun describeWakeUrlChange(
            body: String,
            storedUrl: String,
        ): WakeUrlUpdate? {
            val parsed = parseWakeSandboxUrl(body) ?: return null
            val normalized = parsed.trim().trimEnd('/')
            val previous = storedUrl.trim().trimEnd('/')
            if (normalized.isBlank() || normalized == previous) return null
            val notice = if (isSslipSandboxUrl(normalized)) URL_UPDATED_NOTICE_PREFIX + normalized else null
            return WakeUrlUpdate(url = normalized, notice = notice)
        }

        fun isAcceptableSandboxUrl(raw: String): Boolean {
            val value = raw.trim()
            if (!(value.startsWith("https://") || value.startsWith("http://"))) return false
            val rest = value.substringAfter("://", "")
            return rest.isNotBlank() && !rest.startsWith("/")
        }

        fun isIpv4(raw: String): Boolean {
            val parts = raw.trim().split('.')
            if (parts.size != 4) return false
            return parts.all { part ->
                if (part.isEmpty() || (part.length > 1 && part.startsWith('0'))) return@all false
                val n = part.toIntOrNull() ?: return@all false
                n in 0..255
            }
        }

        fun isSslipSandboxUrl(raw: String): Boolean {
            val value = raw.trim().trimEnd('/')
            if (!value.startsWith("https://")) return false
            val host = value.removePrefix("https://")
            if (host.contains('/')) return false
            val match = SSLIP_HOST.matchEntire(host) ?: return false
            return match.groupValues.drop(1).all { octet ->
                octet.toIntOrNull()?.let { it in 0..255 } == true &&
                    !(octet.length > 1 && octet.startsWith('0'))
            }
        }

        /** Her zaman `allowAutoMerge=false` ve `blockMain=true` kırmızı çizgilerini zorlar. */
        fun enforceRedLines(raw: RedLines): RedLines =
            RedLines(
                allowAutoMerge = false,
                blockMain = true,
                lockedArchitectModel = raw.lockedArchitectModel.trim(),
            )

        /**
         * Resolves `redLines.lockedArchitectModel` for a VPS job.
         * When a single-model override is active, only an explicitly locked Architect binding
         * (`RoleRoutingMatrix` with `locked = true`) is forwarded; otherwise returns `""`.
         */
        fun resolveLockedArchitectModel(
            settings: Settings,
            singleModelOverride: ModelRef? = null,
        ): String {
            val explicitArch = settings.roleBindingFor(AgentRole.ARCHITECT)
            if (singleModelOverride != null) {
                return if (explicitArch?.locked == true) {
                    explicitArch.toModelRef()?.key ?: settings.architectModel.trim()
                } else {
                    ""
                }
            }
            return if (explicitArch != null && !explicitArch.locked) {
                ""
            } else {
                explicitArch?.toModelRef()?.key ?: settings.architectModel.trim()
            }
        }

        /** Settings free pool → wire payloads (empty when Free Tier Mode is off). */
        fun freeTierPoolPayloads(settings: Settings): List<FreePoolEndpointPayload> =
            if (!settings.freeTierModeEnabled) {
                emptyList()
            } else {
                settings.buildFreeTierPool().map { ep ->
                    FreePoolEndpointPayload(
                        id = ep.id,
                        label = ep.label,
                        provider = ep.provider,
                        model = ep.model,
                        baseUrl = ep.baseUrl,
                        apiKey = ep.apiKey,
                        rpmLimit = ep.rpmLimit,
                        tpmLimit = ep.tpmLimit,
                        priority = ep.priority,
                        enabled = ep.enabled,
                    )
                }
            }

        /** Aktif rol yönlendirmelerinden bellek içi model bağlamalarını toplar (diske yazmaz). */
        fun collectModelBindings(
            settings: Settings,
            singleModelOverride: ModelRef? = null,
            /** Chosen for exactly this job, so it does the work whatever the roles say. */
            worker: ModelRef? = null,
        ): List<ModelBindingPayload> {
            val effectiveSingle = singleModelOverride?.takeIf { it.model.isNotBlank() }
            val payloads =
                AgentRole.entries.mapNotNull { role ->
                    val candidate =
                        if (effectiveSingle != null &&
                            (role == AgentRole.IMPLEMENTER || role == AgentRole.PLANNER || role == AgentRole.AGENT)
                        ) {
                            effectiveSingle
                        } else {
                            null
                        }
                    val resolved =
                        runCatching {
                            if (worker != null && (role == AgentRole.IMPLEMENTER || role == AgentRole.AGENT)) {
                                RoleBindingResolver.endpointOf(settings, role, worker)
                            } else {
                                RoleBindingResolver.resolve(settings, role, candidateOverride = candidate)
                            }
                        }.getOrNull() ?: return@mapNotNull null
                    val explicitBinding = settings.roleBindingFor(role)
                    val isLocked =
                        when {
                            role == AgentRole.ARCHITECT && effectiveSingle != null -> {
                                explicitBinding?.locked == true
                            }

                            role == AgentRole.ARCHITECT -> {
                                RoleBindingResolver.isLocked(settings, role) ||
                                    settings.architectModel.isNotBlank()
                            }

                            else -> {
                                RoleBindingResolver.isLocked(settings, role)
                            }
                        }
                    ModelBindingPayload.of(
                        // Tessera's configured Verifier is the independent Critic in VPS jobs.
                        role = if (role == AgentRole.VERIFIER) "critic" else role.id,
                        endpoint = resolved,
                        locked = isLocked,
                        // The choice on the chat screen is for the model that does the work.
                        effort = if (role == AgentRole.IMPLEMENTER || role == AgentRole.AGENT) settings.thinkingLevel.takeIf { it != "auto" }.orEmpty() else "",
                    )
                }
            val escalation = escalationBindings(settings)
            if (effectiveSingle == null) return payloads + escalation
            val implementer =
                payloads.firstOrNull { it.role == AgentRole.IMPLEMENTER.id }
                    ?: payloads.firstOrNull { it.role == AgentRole.AGENT.id }
                    ?: return payloads + escalation
            return if (payloads.any { it.role == "worker" }) {
                payloads + escalation
            } else {
                payloads + implementer.copy(role = "worker") + escalation
            }
        }

        /**
         * Cascade tiers for VPS jobs from the "Yükseltme modeli" setting: one or more `provider/model`, comma
         * separated, cheapest first. The runner moves the worker up one tier after repeated failed verification.
         */
        fun escalationBindings(settings: Settings): List<ModelBindingPayload> =
            escalationRefs(settings.escalationModel).map { ref ->
                ModelBindingPayload(
                    role = "escalation",
                    provider = ref.provider.name,
                    model = ref.model,
                    baseUrl = settings.baseUrlFor(ref.provider),
                    apiKey = settings.keyFor(ref.provider),
                    locked = true,
                )
            }

        fun escalationRefs(raw: String): List<ModelRef> =
            if (raw.trim().equals("none", ignoreCase = true)) {
                emptyList()
            } else {
                raw.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { ModelRef.parse(it) }.distinct()
            }
    }
}
