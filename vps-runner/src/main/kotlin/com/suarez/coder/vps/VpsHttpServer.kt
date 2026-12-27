package com.suarez.coder.vps

import com.suarez.coder.autopilot.AutopilotFailureSource
import com.suarez.coder.cost.PricingCatalogSync
import com.suarez.coder.gardener.GardenerRunConfig
import com.suarez.coder.gardener.GardenerRunMode
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.suarez.coder.vps.abilities.Abilities
import com.suarez.coder.vps.bench.BenchmarkCompareHandler
import com.suarez.coder.vps.benchmark.BenchmarkScorecard
import com.suarez.coder.vps.benchmark.BenchmarkScorecardAggregator
import com.suarez.coder.vps.colab.Colab
import com.suarez.coder.vps.benchmark.BenchmarkSuiteCatalog
import com.suarez.coder.vps.chat.ChatConfirmOutcome
import com.suarez.coder.vps.chat.ChatLlmClient
import com.suarez.coder.vps.chat.ChatModelConfig
import com.suarez.coder.vps.chat.ChatRepoCheckout
import com.suarez.coder.vps.chat.ChatSendOutcome
import com.suarez.coder.vps.chat.ChatSession
import com.suarez.coder.vps.chat.ChatSessionService
import com.suarez.coder.vps.chat.ChatToolExecutor
import com.suarez.coder.vps.chat.ConversationalChatStore
import com.suarez.coder.vps.chat.OpenAiCompatChatLlmClient
import com.suarez.coder.vps.chat.VpsJobChatMirror
import com.suarez.coder.vps.chat.VpsJobLifecycle
import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import com.suarez.coder.vps.core.PictureFile
import com.suarez.coder.vps.evolution.JobLessonLog
import com.suarez.coder.vps.film.FilmClips
import com.suarez.coder.vps.film.FilmStudio
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.UserMessage
import com.suarez.coder.vps.resume.JobResumeService
import com.suarez.coder.vps.routing.LlmRequestParams
import com.suarez.coder.vps.web.VpsChatWebTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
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
 *  - `GET  /v2/jobs?limit=N`              → `{"ok":true,"jobs":[...]}` newest-first iş özetleri (varsayılan 20, üst sınır 50)
 *  - `GET  /v2/jobs/{id}/events`          → `id: N\nevent: ...\ndata: ...\n\n` + `Last-Event-ID` replay + `: keepalive`
 *  - `POST /v2/jobs/{id}/control`         → `pause` / `resume` / `cancel`
 *  - `POST /v2/jobs/warm`                 → the user is typing; gets the repository and the model's connection ready
 *  - `GET /v2/films`, `GET /v2/films/{id}/{n}.mp4|jpg`, `DELETE /v2/films/{id}`
 *  - `GET|PUT /v2/abilities`, `GET /v2/abilities/library`, `DELETE /v2/abilities/tools/{name}`, `POST /v2/abilities/services/{name}`
 *                                         → programs, skills and services that jobs can use
 *  - `GET|PUT|DELETE /v2/colab`, `POST /v2/colab/connect`, `POST /v2/colab/code`, `DELETE /v2/colab/machines/{name}`
 *                                         → the user's Google Colab: signing in, what is left, and the machines of jobs
 *  - `POST /v2/jobs/{id}/messages`        → message for the running worker (steering)
 *  - `GET  /v2/jobs/{id}/pictures/{n}`    → what the worker looked at in the step whose `tool_result` has `picture: n`
 */
/**
 * Bearer token scopes. A token grants its scope and every scope below it: ADMIN > JOBS > READ.
 * [VpsHttpServer.requiredScope] says which scope each route needs.
 */
internal enum class TokenScope(val rank: Int) { READ(1), JOBS(2), ADMIN(3) }

class VpsHttpServer(
    private val requestedPort: Int = DEFAULT_PORT,
    private val host: String = DEFAULT_HOST,
    private val token: String = "",
    /** Optional read-only token (GET routes only). Blank means not granted. See [TokenScope]. */
    private val readToken: String = "",
    /** Optional jobs token: read routes plus creating, controlling and streaming jobs. Blank means not granted. */
    private val jobsToken: String = "",
    private val engine: VpsJobEngine,
    private val keepAliveMs: Long = 10_000L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val envProvider: (String) -> String? = System::getenv,
    /** Holds what the runner keeps between restarts. No default: a test that forgot it would work on the live server's jobs. */
    private val toolWorkspacesRoot: File,
    private val toolWorktreeFactory: ((String, String, File) -> VpsLocalTools)? = null,
    private val enablePricingCatalogSync: Boolean = false,
    private val githubApiBase: String = "https://api.github.com",
    private val githubHttpClient: okhttp3.OkHttpClient = com.suarez.coder.llm.Http.client,
    private val jobStoreDir: File? = null,
    val agentRoomStore: VpsAgentRoomStore = VpsAgentRoomStore(toolWorkspacesRoot, envProvider = envProvider),
    val checkpointStore: JobCheckpointStore = JobCheckpointStore(File(toolWorkspacesRoot, "job-checkpoints.json")),
    private val benchmarkCompareHandler: BenchmarkCompareHandler = BenchmarkCompareHandler(),
    /** Chat model client. Null means [OpenAiCompatChatLlmClient] built from [chatModel]. */
    private val chatLlm: ChatLlmClient? = null,
    /** Chat model and the model bindings of chat-started coding jobs. Null leaves chat without a model. */
    private val chatModel: ChatModelConfig? = ChatModelConfig.fromEnv(envProvider),
    /**
     * Extra chat tools: web search and fetch, and headless browser open, interact and screenshot. The defaults are
     * live, so chat works without setup. An empty map turns them all off and chat reports them as unavailable.
     */
    private val chatExternalTools: Map<String, ChatToolExecutor> =
        VpsChatWebTools.defaultExecutors(File(toolWorkspacesRoot, "browser-screenshots")),
    private val abilities: Abilities? = null,
    private val colab: Colab? = null,
    private val studio: FilmStudio? = null,
) {
    private val jobResumeService = JobResumeService(checkpointStore)
    private val pendingJobStore = VpsPendingJobStore(File(toolWorkspacesRoot, "pending-jobs.json"))
    private val resumableRequests = com.suarez.coder.vps.resume.ResumableRequestStore(File(toolWorkspacesRoot, "resumable-requests"))
    private val benchmarkCatalog: BenchmarkSuiteCatalog by lazy { BenchmarkSuiteCatalog.loadDefault() }

    /**
     * Chat sessions directory, shared by the chat service and the job chat mirror so both see one lock and one event
     * log. Created on first use, so a server that never touches chat or jobs does not create it.
     */
    private val chatStore: ConversationalChatStore by lazy {
        ConversationalChatStore(File(toolWorkspacesRoot, "chat-sessions"))
    }

    /** Projects each VPS job into its own chat thread (`job-<id>`). Created on the first job lifecycle change. */
    private val jobChatMirror: VpsJobChatMirror by lazy {
        VpsJobChatMirror(chatStore, redact = { text -> chatRedact(text) })
    }

    /** Lessons from terminal jobs, for Self-Evolution and the Gardener. Written under the runner's tool root. */
    private val jobLessonLog: JobLessonLog by lazy {
        JobLessonLog(File(toolWorkspacesRoot, JobLessonLog.RELATIVE_PATH))
    }

    /** Created on the first `/v2/chat/sessions` request, so a server without chat never touches the chat directory. */
    private val chatService: ChatSessionService by lazy {
        ChatSessionService(
            store = chatStore,
            llm = chatLlm ?: OpenAiCompatChatLlmClient(chatModel),
            scope = scope,
            redact = { text -> chatRedact(text) },
            openRepo = { repo, branch -> openChatRepo(repo, branch) },
            codingJobAvailable = chatModel != null,
            startCodingJob = { repo, baseBranch, branch, prompt -> startChatCodingJob(repo, baseBranch, branch, prompt) },
            externalTools = chatExternalTools,
        )
    }

    val registry =
        VpsJobRegistry(
            store =
                jobStoreDir
                    ?.let { dir ->
                        VpsJobStore(dir).also { s ->
                            runCatching { s.load() }.onFailure {
                                System.err.println("[vps-job-store] yüklenemedi: ${it.javaClass.simpleName}")
                            }
                        }
                    },
            onLifecycleChanged = { job -> onJobLifecycleChanged(job) },
            serverSecrets = listOf(token),
        )

    /** Ortak iş kuyruğu: POST /v2/jobs ve autopilot işleri aynı eşzamanlılık sınırına tabidir. */
    val jobScheduler: VpsJobScheduler =
        VpsJobScheduler(
            maxConcurrent = VpsJobScheduler.resolveMaxConcurrentJobs(envProvider),
            scope = scope,
        )

    val autopilotLedger: AutopilotLedger =
        AutopilotLedger(
            persistenceFile = File(toolWorkspacesRoot, "autopilot-ledger.json"),
        )

    val gardenerLedger: GardenerLedger =
        GardenerLedger(
            persistenceFile = File(toolWorkspacesRoot, "gardener-ledger.json"),
        )

    val gardenerRunner: VpsRepoGardenerRunner =
        VpsRepoGardenerRunner(
            ledger = gardenerLedger,
            workspacesRoot = File(toolWorkspacesRoot, "gardener-worktrees"),
        )

    private val autopilotHealer: VpsAutopilotHealer =
        VpsAutopilotHealer(
            registry = registry,
            ledger = autopilotLedger,
            jobStarter = { job -> launchAutopilotJob(job) },
        )

    private val jobCreationLock = Any()
    private var server: HttpServer? = null

    // Bounded: a burst of requests (or a misbehaving client) cannot spawn unbounded threads on the VM.
    private val executor =
        // core == max (SSE streams hold a thread each; a ThreadPoolExecutor only grows past core when the queue is
        // full), idle threads time out.
        java.util.concurrent
            .ThreadPoolExecutor(
                MAX_HTTP_THREADS,
                MAX_HTTP_THREADS,
                60L,
                java.util.concurrent.TimeUnit.SECONDS,
                java.util.concurrent.LinkedBlockingQueue(256),
                { r -> Thread(r, "vps-http").apply { isDaemon = false } },
                java.util.concurrent.ThreadPoolExecutor
                    .AbortPolicy(),
            ).apply { allowCoreThreadTimeOut(true) }

    /** Gerçekte bağlanılan port (port 0 istenmişse OS'un atadığı port). */
    val port: Int get() = server?.address?.port ?: requestedPort

    fun start() {
        // Background CI repair jobs (trusted repos) go through the same queue and duplicate rule as POST /v2/jobs.
        (engine as? VpsWheelJobRunner)?.ciFollowUp?.submitRepair = { spec -> submitInternalJob(spec) }
        VpsToolkitProbe.installedTools()
        // Resolve the deployed commit SHA once here, so /v2/health never runs git on a request.
        VpsCommitSha.value
        if (enablePricingCatalogSync) {
            PricingCatalogSync.launchBackgroundSync(
                scope = scope,
                cacheFile = File(System.getProperty("java.io.tmpdir"), "tessera-pricing-catalog.json"),
            )
        }
        recoverInterruptedJobs()
        val s = HttpServer.create(InetSocketAddress(host, requestedPort), 0)
        s.createContext("/health") { exchange -> handleHealthAlias(exchange) }
        s.createContext("/v2/health") { exchange -> handleHealthAlias(exchange) }
        s.createContext("/v2/jobs") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/abilities") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/colab") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/films") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/queue") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/chat") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/rooms") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/autopilot") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/gardener") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/benchmarks") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/bench") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/pulls") { exchange -> handleSafely(exchange) }
        s.createContext("/v2/releases") { exchange -> handleSafely(exchange) }
        s.executor = executor
        s.start()
        server = s
    }

    private fun recoverInterruptedJobs() {
        val recoveredCheckpoints =
            runCatching { checkpointStore.recoverInterrupted() }
                .onFailure { System.err.println("[job-checkpoint] recovery skipped: ${it.javaClass.simpleName}") }
                .getOrDefault(emptyList())
        // An ended job leaves the pending list last, so a restart at that moment still finds it there.
        pendingJobStore.snapshot().map { it.jobId }.filter(registry::hasEnded).forEach {
            pendingJobStore.remove(it)
            resumableRequests.remove(it)
        }
        val jobsToInterrupt = LinkedHashMap<String, VpsPendingJobStore.Entry>()
        pendingJobStore.snapshot().filterNot { it.status == "interrupted" }.forEach { jobsToInterrupt[it.jobId] = it }
        recoveredCheckpoints.forEach { checkpoint ->
            jobsToInterrupt.putIfAbsent(
                checkpoint.jobId,
                VpsPendingJobStore.Entry(
                    jobId = checkpoint.jobId,
                    repo = checkpoint.repo,
                    baseBranch = checkpoint.baseBranch,
                    branch = checkpoint.branch,
                    status = "interrupted",
                    createdAtMs = checkpoint.updatedAtMs,
                ),
            )
        }
        val autoResume = ArrayList<String>()
        jobsToInterrupt.values.forEach { entry ->
            val spec =
                VpsJobSpec(
                    repo = entry.repo,
                    baseBranch = entry.baseBranch,
                    newBranch = entry.branch,
                    prompt = "",
                )
            val job = registry.create(spec, entry.jobId)
            val stored = resumableRequests.get(entry.jobId)
            val resumable = stored != null || checkpointStore.get(entry.jobId) != null
            registry.finish(
                job,
                "interrupted",
                JSONObject()
                    .put("reason", RESTART_INTERRUPTION_REASON)
                    .put("message", RESTART_INTERRUPTION_REASON)
                    .put("summary", RESTART_INTERRUPTION_REASON)
                    .put("resumable", resumable)
                    .put("resumeUrl", "/v2/jobs/${entry.jobId}/resume")
                    .put("resumeNeedsSecrets", stored?.secretsRemoved ?: true),
            )
            // BugReport-20261220-02: a request that carried no secret is started again by the runner itself.
            if (stored != null && !stored.secretsRemoved) autoResume += entry.jobId
        }
        autoResume.forEach { id ->
            runCatching { resumeFromSource(id, JSONObject()) }
                .onFailure { System.err.println("[restart-resume] $id skipped: ${it.javaClass.simpleName}") }
        }
    }

    fun stop() {
        server?.stop(0)
        server = null
        executor.shutdownNow()
        agentRoomStore.close()
        scope.cancel()
    }

    private fun handleSafely(exchange: HttpExchange) {
        try {
            route(exchange)
        } catch (_: IOException) {
            // İstemci koptu (SSE kapatma / 5G handoff): sessizce temizle.
        } catch (_: Throwable) {
            runCatching { sendJson(exchange, 500, JSONObject().put("ok", false).put("error", "Internal server error")) }
        } finally {
            exchange.close()
        }
    }

    private fun route(exchange: HttpExchange) {
        val path = exchange.requestURI.path.trimEnd('/')
        val required = requiredScope(exchange.requestMethod, path)
        if (!authorized(exchange, required)) {
            sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "Geçersiz veya eksik Bearer token"))
            return
        }
        when {
            path == "/v2/rooms/status" && exchange.requestMethod == "GET" -> {
                sendJson(exchange, 200, agentRoomStore.statusJson())
            }

            path == "/v2/jobs/health" && exchange.requestMethod == "GET" -> {
                health(exchange)
            }

            path == "/v2/jobs/ci-parity" && exchange.requestMethod == "GET" -> {
                val ledger = (engine as? VpsWheelJobRunner)?.ciParity
                sendJson(exchange, 200, (ledger?.summary() ?: JSONObject().put("repos", org.json.JSONArray())).put("ok", true))
            }

            path == "/v2/jobs" && exchange.requestMethod == "GET" -> {
                listJobs(exchange)
            }

            path == "/v2/jobs" && exchange.requestMethod == "POST" -> {
                createJob(exchange)
            }

            // A path of its own, so that a runner that does not know it starts no work.
            path == "/v2/jobs/go-back" && exchange.requestMethod == "POST" -> {
                createJob(exchange, goesBackOnly = true)
            }

            path == "/v2/jobs/warm" && exchange.requestMethod == "POST" -> {
                warmUp(exchange)
            }

            path == "/v2/abilities" || path.startsWith("/v2/abilities/") -> {
                routeAbilities(exchange, path)
            }

            path == "/v2/colab" || path.startsWith("/v2/colab/") -> {
                routeColab(exchange, path)
            }

            path == "/v2/films" || path.startsWith("/v2/films/") -> {
                routeFilms(exchange, path)
            }

            path == "/v2/chat/sessions" && exchange.requestMethod == "POST" -> {
                createChatSession(exchange)
            }

            path == "/v2/chat/sessions" && exchange.requestMethod == "GET" -> {
                listChatSessions(exchange)
            }

            path.startsWith("/v2/chat/sessions/") -> {
                routeChatSession(exchange, path)
            }

            path == "/v2/jobs/tools/shell" && exchange.requestMethod == "POST" -> {
                runToolShell(exchange)
            }

            path == "/v2/jobs/tools/verify-web-ui" && exchange.requestMethod == "POST" -> {
                verifyToolWebUi(exchange)
            }

            path == "/v2/jobs/tools/security-gate" && exchange.requestMethod == "POST" -> {
                runToolSecurityGate(exchange)
            }

            path == "/v2/queue" && exchange.requestMethod == "GET" -> {
                val arr = JSONArray()
                pendingJobStore.snapshot().forEach { job ->
                    arr.put(
                        JSONObject()
                            .put("id", job.jobId)
                            .put("repo", job.repo)
                            .put("baseBranch", job.baseBranch)
                            .put("branch", job.branch)
                            .put("status", job.status)
                            .put("createdAtMs", job.createdAtMs),
                    )
                }
                sendJson(exchange, 200, JSONObject().put("ok", true).put("jobs", arr))
            }

            path == "/v2/pulls/merge" && exchange.requestMethod == "POST" -> {
                mergePullRequest(exchange)
            }

            path == "/v2/releases/publish" && exchange.requestMethod == "POST" -> {
                publishRelease(exchange)
            }

            path == "/v2/autopilot/heal" && exchange.requestMethod == "POST" -> {
                autopilotHeal(exchange)
            }

            path == "/v2/autopilot/status" && exchange.requestMethod == "GET" -> {
                sendJson(exchange, 200, autopilotLedger.snapshot())
            }

            path == "/v2/autopilot/pause" && exchange.requestMethod == "POST" -> {
                val body = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
                autopilotLedger.pause(body.optString("reason"))
                sendJson(exchange, 200, autopilotLedger.snapshot())
            }

            path == "/v2/benchmarks/catalog" && exchange.requestMethod == "GET" -> {
                benchmarkCatalog(exchange)
            }

            path == "/v2/benchmarks/scorecard" && exchange.requestMethod == "POST" -> {
                benchmarkScorecard(exchange)
            }

            path == "/v2/bench/compare" && exchange.requestMethod == "POST" -> {
                benchmarkCompare(exchange)
            }

            path == "/v2/gardener/run" && exchange.requestMethod == "POST" -> {
                gardenerRun(exchange)
            }

            path == "/v2/gardener/status" && exchange.requestMethod == "GET" -> {
                sendJson(exchange, 200, gardenerStatusJson())
            }

            path == "/v2/gardener/reports" && exchange.requestMethod == "GET" -> {
                gardenerReports(exchange)
            }

            path == "/v2/gardener/pause" && exchange.requestMethod == "POST" -> {
                val body = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
                gardenerLedger.pause(body.optString("reason"))
                sendJson(exchange, 200, gardenerStatusJson())
            }

            path == "/v2/gardener/resume" && exchange.requestMethod == "POST" -> {
                runCatching { exchange.requestBody.use { it.readNBytes(MAX_TOOL_BODY_BYTES + 1) } }
                gardenerLedger.resume()
                sendJson(exchange, 200, gardenerStatusJson())
            }

            path == "/v2/autopilot/resume" && exchange.requestMethod == "POST" -> {
                // Body optional; drain if present without requiring valid JSON.
                runCatching { exchange.requestBody.use { it.readNBytes(MAX_TOOL_BODY_BYTES + 1) } }
                autopilotLedger.resume()
                sendJson(exchange, 200, autopilotLedger.snapshot())
            }

            else -> {
                val events = EVENTS_PATH.matchEntire(path)
                val control = CONTROL_PATH.matchEntire(path)
                val message = MESSAGES_PATH.matchEntire(path)
                val picture = PICTURE_PATH.matchEntire(path)
                val report = REPORT_PATH.matchEntire(path)
                val resume = RESUME_PATH.matchEntire(path)
                val detail = DETAIL_PATH.matchEntire(path)
                val roomMessages = ROOM_MESSAGES_PATH.matchEntire(path)
                val roomEvents = ROOM_EVENTS_PATH.matchEntire(path)
                when {
                    roomMessages != null && exchange.requestMethod == "POST" -> {
                        postRoomMessage(exchange, decode(roomMessages.groupValues[1]))
                    }

                    roomMessages != null && exchange.requestMethod == "GET" -> {
                        getRoomMessages(exchange, decode(roomMessages.groupValues[1]))
                    }

                    roomEvents != null && exchange.requestMethod == "GET" -> {
                        streamRoomEvents(exchange, decode(roomEvents.groupValues[1]))
                    }

                    message != null && exchange.requestMethod == "POST" -> {
                        postUserMessage(exchange, decode(message.groupValues[1]))
                    }

                    events != null && exchange.requestMethod == "GET" -> {
                        streamEvents(exchange, decode(events.groupValues[1]))
                    }

                    picture != null && exchange.requestMethod == "GET" -> {
                        sendPicture(exchange, decode(picture.groupValues[1]), picture.groupValues[2].toInt())
                    }

                    control != null && exchange.requestMethod == "POST" -> {
                        control(exchange, decode(control.groupValues[1]))
                    }

                    report != null && exchange.requestMethod == "GET" -> {
                        jobDetail(exchange, decode(report.groupValues[1]))
                    }

                    resume != null && exchange.requestMethod == "POST" -> {
                        resumeJob(exchange, decode(resume.groupValues[1]))
                    }

                    detail != null && exchange.requestMethod == "GET" -> {
                        jobDetail(exchange, decode(detail.groupValues[1]))
                    }

                    else -> {
                        sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta"))
                    }
                }
            }
        }
    }

    private fun benchmarkCatalog(exchange: HttpExchange) {
        try {
            val query = queryParameters(exchange)
            val tasks =
                benchmarkCatalog.filter(
                    repo = query["repo"]?.takeIf { it.isNotBlank() },
                    category = query["category"]?.takeIf { it.isNotBlank() },
                    difficulty = query["difficulty"]?.takeIf { it.isNotBlank() },
                )
            sendJson(exchange, 200, benchmarkCatalog.toJson(tasks))
        } catch (e: IllegalArgumentException) {
            badToolRequest(exchange, e.message ?: "Geçersiz benchmark sorgusu")
        }
    }

    private fun benchmarkScorecard(exchange: HttpExchange) {
        val body = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        try {
            val outcomesJson = body.optJSONArray("outcomes") ?: throw IllegalArgumentException("outcomes dizisi zorunludur")
            val outcomes = BenchmarkScorecardAggregator.outcomesFromJson(outcomesJson)
            val scorecard = BenchmarkScorecardAggregator.aggregate(outcomes)
            val response = JSONObject().put("ok", true).put("scorecard", scorecard.toJson())
            if (body.has("baseline") && !body.isNull("baseline")) {
                val baseline = BenchmarkScorecard.fromJson(body.getJSONObject("baseline"))
                response.put("delta", scorecard.compareToBaseline(baseline).toJson())
            }
            sendJson(exchange, 200, response)
        } catch (e: IllegalArgumentException) {
            badToolRequest(exchange, e.message ?: "Geçersiz benchmark scorecard")
        }
    }

    private fun benchmarkCompare(exchange: HttpExchange) {
        val body = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val result = benchmarkCompareHandler.handle(body)
        sendJson(exchange, result.statusCode, result.body)
    }

    private fun gardenerStatusJson(): JSONObject =
        gardenerLedger
            .snapshot()
            .put("running", gardenerRunner.isRunning())
            .put("currentRunId", gardenerRunner.currentRunId)

    private fun gardenerRun(exchange: HttpExchange) {
        val obj = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val repo = obj.optString("repo").trim()
        if (!VpsLocalTools.isSafeRepository(repo)) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("status", "INVALID").put("error", "repo geçersiz"))
            return
        }
        val baseBranch = obj.optString("baseBranch").trim().ifBlank { "main" }
        if (!VpsLocalTools.isSafeBranch(baseBranch)) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("status", "INVALID").put("error", "baseBranch geçersiz"))
            return
        }
        val mode =
            runCatching {
                GardenerRunMode.valueOf(obj.optString("mode", "FULL_OVERNIGHT").trim().uppercase())
            }.getOrNull()
        if (mode == null) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("status", "INVALID").put("error", "mode geçersiz"))
            return
        }
        val config =
            GardenerRunConfig(
                repo = repo,
                baseBranch = baseBranch,
                mode = mode,
                maxFindingsPerCategory = obj.optInt("maxFindingsPerCategory", 20),
                maxDraftPrs = obj.optInt("maxDraftPrs", 3),
                maxCostUsd = obj.optDouble("maxCostUsd", 0.50),
            )
        val githubToken =
            VpsJobSpec.resolveGithubToken(
                obj.optString("githubToken").trim().ifBlank { obj.optString("ghToken").trim() },
                envProvider,
            )
        val force = obj.optBoolean("force", false)
        when (val outcome = gardenerRunner.runOnce(config, githubToken = githubToken, force = force)) {
            is VpsRepoGardenerRunner.Outcome.Completed -> {
                val json =
                    gardenerLedger
                        .reportToJson(outcome.report)
                        .put("status", "COMPLETED")
                        .put("running", false)
                sendJson(exchange, 200, redactGardenerJson(json, githubToken))
            }

            is VpsRepoGardenerRunner.Outcome.Paused -> {
                sendJson(
                    exchange,
                    409,
                    JSONObject()
                        .put("ok", false)
                        .put("status", "PAUSED")
                        .put("error", outcome.reason)
                        .put("allowAutoMerge", false)
                        .put("blockMain", true),
                )
            }

            is VpsRepoGardenerRunner.Outcome.AlreadyRunning -> {
                sendJson(
                    exchange,
                    409,
                    JSONObject()
                        .put("ok", false)
                        .put("status", "ALREADY_RUNNING")
                        .put("running", true)
                        .put("currentRunId", outcome.runningRunId)
                        .put("error", "Gardener zaten çalışıyor"),
                )
            }

            is VpsRepoGardenerRunner.Outcome.Failed -> {
                sendJson(
                    exchange,
                    502,
                    JSONObject()
                        .put("ok", false)
                        .put("status", "FAILED")
                        .put("error", redactGardenerText(outcome.message, githubToken)),
                )
            }
        }
    }

    private fun gardenerReports(exchange: HttpExchange) {
        val query = exchange.requestURI.rawQuery ?: ""
        val params =
            query.split('&').filter { it.isNotBlank() }.associate {
                val kv = it.split('=', limit = 2)
                decode(kv[0]) to if (kv.size > 1) decode(kv[1]) else ""
            }
        val limit = params["limit"]?.toIntOrNull()?.coerceIn(1, GardenerLedger.MAX_REPORTS) ?: 10
        val arr = JSONArray()
        gardenerLedger.recentReports(limit).forEach { arr.put(gardenerLedger.reportToJson(it)) }
        sendJson(
            exchange,
            200,
            JSONObject()
                .put("ok", true)
                .put("limit", limit)
                .put("reports", arr)
                .put("allowAutoMerge", false)
                .put("blockMain", true),
        )
    }

    /** Defense-in-depth: strip the bearer/GitHub token from any gardener payload before it leaves the server. */
    private fun redactGardenerJson(
        json: JSONObject,
        githubToken: String,
    ): JSONObject {
        val secrets =
            listOfNotNull(
                githubToken.takeIf { it.isNotBlank() },
                token.takeIf { it.isNotBlank() },
            )
        return JSONObject(redactGardenerText(json.toString(), secrets))
    }

    private fun redactGardenerText(
        text: String,
        githubToken: String,
    ): String = redactGardenerText(text, listOfNotNull(githubToken.takeIf { it.isNotBlank() }))

    private fun redactGardenerText(
        text: String,
        secrets: List<String>,
    ): String = VpsLocalTools.redactShellOutput(text, secrets).take(200_000)

    private fun githubToolsForEndpoints(): VpsLocalTools =
        VpsLocalTools(
            root = File(toolWorkspacesRoot, "github-endpoints").apply { mkdirs() },
            githubApiBase = githubApiBase,
            httpClient = githubHttpClient,
            envProvider = envProvider,
        )

    private fun mergePullRequest(exchange: HttpExchange) {
        val obj = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val repo = obj.optString("repo").trim()
        val prNumber = obj.optInt("prNumber", 0)
        if (!VpsLocalTools.isSafeRepository(repo)) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("error", "repo geçersiz"))
            return
        }
        if (prNumber <= 0) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("error", "prNumber zorunlu ve > 0 olmalı"))
            return
        }
        val token =
            VpsJobSpec.resolveGithubToken(
                obj.optString("githubToken").trim().ifBlank { obj.optString("ghToken").trim() },
                envProvider,
            )
        if (token.isBlank()) {
            sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "githubToken yok"))
            return
        }
        val result =
            kotlinx.coroutines.runBlocking {
                githubToolsForEndpoints().squashMergePullRequest(
                    repo = repo,
                    prNumber = prNumber,
                    commitTitle = obj.optString("commitTitle").trim(),
                    githubToken = token,
                )
            }
        val status =
            if (result.merged) {
                200
            } else if (result.httpCode in 400..499) {
                result.httpCode
            } else {
                502
            }
        sendJson(
            exchange,
            status,
            JSONObject()
                .put("ok", result.merged)
                .put("merged", result.merged)
                .put("prNumber", prNumber)
                .put("mergeSha", result.sha)
                .put("sha", result.sha)
                .put("httpCode", result.httpCode)
                .put("message", VpsOutputRedactor.text(result.message, listOf(token, this.token)))
                .put("error", if (result.merged) JSONObject.NULL else VpsOutputRedactor.text(result.message, listOf(token, this.token))),
        )
    }

    private fun publishRelease(exchange: HttpExchange) {
        val obj = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val repo = obj.optString("repo").trim()
        if (!VpsLocalTools.isSafeRepository(repo)) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("error", "repo geçersiz"))
            return
        }
        val token =
            VpsJobSpec.resolveGithubToken(
                obj.optString("githubToken").trim().ifBlank { obj.optString("ghToken").trim() },
                envProvider,
            )
        if (token.isBlank()) {
            sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "githubToken yok"))
            return
        }
        val result =
            kotlinx.coroutines.runBlocking {
                githubToolsForEndpoints().publishGitHubRelease(
                    repo = repo,
                    targetBranch = obj.optString("targetBranch").trim().ifBlank { "main" },
                    requestedTag = obj.optString("tagName").trim().ifBlank { obj.optString("releaseTag").trim() },
                    releaseName = obj.optString("name").trim(),
                    body = obj.optString("body"),
                    githubToken = token,
                )
            }
        val status =
            if (result.published) {
                200
            } else if (result.httpCode in 400..499) {
                result.httpCode
            } else {
                502
            }
        sendJson(
            exchange,
            status,
            JSONObject()
                .put("ok", result.published)
                .put("published", result.published)
                .put("tagName", result.tagName)
                .put("releaseTag", result.tagName)
                .put("releaseUrl", result.htmlUrl)
                .put("htmlUrl", result.htmlUrl)
                .put("httpCode", result.httpCode)
                .put("message", VpsOutputRedactor.text(result.message, listOf(token, this.token)))
                .put("error", if (result.published) JSONObject.NULL else VpsOutputRedactor.text(result.message, listOf(token, this.token))),
        )
    }

    /**
     * True when the request's bearer token grants at least [required]. Closed by default: a blank token grants nothing,
     * so an empty token never means "anyone may run shells, merge or release". Every configured token is compared in
     * constant time, and no comparison short-circuits.
     */
    private fun authorized(exchange: HttpExchange, required: TokenScope = TokenScope.ADMIN): Boolean {
        val got = exchange.requestHeaders.getFirst("Authorization")?.toByteArray(Charsets.UTF_8) ?: return false
        var granted: TokenScope? = null
        for ((tok, scope) in listOf(token to TokenScope.ADMIN, jobsToken to TokenScope.JOBS, readToken to TokenScope.READ)) {
            if (tok.isBlank()) continue
            val matches = java.security.MessageDigest.isEqual(got, "Bearer $tok".toByteArray(Charsets.UTF_8))
            if (matches && (granted == null || scope.rank > granted.rank)) granted = scope
        }
        return granted != null && granted.rank >= required.rank
    }

    private fun handleHealthAlias(exchange: HttpExchange) {
        try {
            if (!authorized(exchange, TokenScope.READ)) {
                sendJson(exchange, 401, JSONObject().put("ok", false).put("error", "Geçersiz veya eksik Bearer token"))
                return
            }
            if (exchange.requestMethod != "GET") {
                sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta"))
                return
            }
            health(exchange)
        } catch (_: IOException) {
        } catch (_: Throwable) {
            runCatching { sendJson(exchange, 500, JSONObject().put("ok", false).put("error", "Internal server error")) }
        } finally {
            exchange.close()
        }
    }

    private fun health(exchange: HttpExchange) {
        val tools = org.json.JSONArray()
        VpsToolkitProbe.installedTools().forEach { tools.put(it) }
        sendJson(
            exchange,
            200,
            JSONObject()
                .put("ok", true)
                .put("mode", "vps_persistent")
                .put("engine", "kotlin_core")
                .put("version", 4)
                .put("commitSha", VpsCommitSha.value)
                .put("activeJobs", registry.activeJobCount())
                .put("installedTools", tools),
        )
    }

    /**
     * `GET /v2/jobs?limit=N`: aktif + KALICI tüm iş geçmişinin newest-first özeti (P6).
     * Dışarıdan (MCP/bot) başlatılan işler de listede görünür. `limit` yoksa
     * [VpsJobRegistry.DEFAULT_JOBS_LIST_LIMIT] (100), `limit=0` → TAMAMI (hard cap yok),
     * negatif → varsayılan, sayı olmayan değer → 400. Auth diğer `/v2`
     * rotalarıyla aynıdır; `promptPreview` sunucu tarafında redakte edilir.
     */
    private fun listJobs(exchange: HttpExchange) {
        val rawLimit =
            exchange.requestURI.rawQuery
                ?.split('&')
                ?.firstOrNull { it.startsWith("limit=") }
                ?.removePrefix("limit=")
        val limit =
            if (rawLimit.isNullOrBlank()) {
                VpsJobRegistry.DEFAULT_JOBS_LIST_LIMIT
            } else {
                val parsed = runCatching { URLDecoder.decode(rawLimit, "UTF-8") }.getOrDefault(rawLimit).trim().toIntOrNull()
                if (parsed == null) {
                    sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "limit sayı olmalı"))
                    return
                }
                if (parsed < 0) VpsJobRegistry.DEFAULT_JOBS_LIST_LIMIT else parsed
            }
        val arr = JSONArray()
        registry.snapshot(limit).forEach { arr.put(it.toJson()) }
        sendJson(exchange, 200, JSONObject().put("ok", true).put("jobs", arr))
    }

    /**
     * `GET /v2/jobs/{id}` ve `GET /v2/jobs/{id}/report`: zengin iş detayı/raporu (P6).
     * Kalıcı kayıt + canlı durum + kompakt olay zaman çizelgesi. İş yoksa 404.
     */
    private fun jobDetail(exchange: HttpExchange, jobId: String) {
        val detail = runCatching { registry.detailJson(jobId) }.getOrNull()
        if (detail == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı"))
            return
        }
        sendJson(exchange, 200, JSONObject().put("ok", true).put("job", detail))
    }

    /**
     * Starts a safe continuation of a stopped or interrupted job without changing the original job. It uses the job's
     * stored request (secrets removed) and, when the job saved work, its auto-WIP checkpoint. The optional body is a
     * partial job request whose keys win, so callers send their model keys and bindings again here.
     */
    private fun resumeJob(exchange: HttpExchange, sourceJobId: String) {
        val raw = runCatching { exchange.requestBody.use { it.readNBytes(MAX_JOB_BODY_BYTES + 1) } }.getOrDefault(ByteArray(0))
        if (raw.size > MAX_JOB_BODY_BYTES) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "body_too_large"))
            return
        }
        val text = String(raw, Charsets.UTF_8).trim()
        val body = if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }.getOrNull()
        if (body == null) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "invalid_json"))
            return
        }
        when (val result = resumeFromSource(sourceJobId, body)) {
            is ResumeOutcome.Started ->
                sendJson(
                    exchange,
                    200,
                    JSONObject()
                        .put("ok", true)
                        .put("resumedFromJobId", sourceJobId)
                        .put("jobId", result.jobId)
                        .put("branch", result.branch)
                        .put("headSha", result.headSha),
                )
            is ResumeOutcome.Rejected -> sendJson(exchange, result.code, JSONObject().put("ok", false).put("error", result.error))
        }
    }

    private sealed interface ResumeOutcome {
        data class Started(val jobId: String, val branch: String, val headSha: String) : ResumeOutcome

        data class Rejected(val code: Int, val error: String) : ResumeOutcome
    }

    private fun resumeFromSource(
        sourceJobId: String,
        body: JSONObject,
    ): ResumeOutcome {
        val stored = resumableRequests.get(sourceJobId)
        val checkpoint = jobResumeService.buildResumeRequest(sourceJobId)
        if (stored == null && checkpoint == null) return ResumeOutcome.Rejected(404, "checkpoint_not_found")
        val merged =
            com.suarez.coder.vps.resume.ResumableRequestStore.mergeForResume(stored?.request, checkpoint, body, sourceJobId)
        val newJobId = "job-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val spec = VpsJobSpec.fromJson(merged, newJobId, envProvider)
        if (spec.repo.isBlank() ||
            !VpsLocalTools.isSafeRepository(spec.repo) ||
            !VpsLocalTools.isSafeBranch(spec.newBranch) ||
            (spec.baseBranch.isNotBlank() && !VpsLocalTools.isSafeBranch(spec.baseBranch)) ||
            isMain(spec.newBranch) ||
            isMaster(spec.newBranch)
        ) {
            spec.wipeSecrets()
            return ResumeOutcome.Rejected(422, "invalid_checkpoint")
        }
        val (job, _) = admitJob(spec, newJobId)
        if (job == null) {
            spec.wipeSecrets()
            return ResumeOutcome.Rejected(409, "active_job_exists")
        }
        // The stored request moves to the new job, so the same interrupted job is never started twice.
        resumableRequests.save(newJobId, merged)
        resumableRequests.remove(sourceJobId)
        launchJob(job, spec, newJobId)
        return ResumeOutcome.Started(newJobId, spec.newBranch, checkpoint?.headSha.orEmpty())
    }

    /** Starts the job of a request. With [goesBackOnly] it takes a chat back to an earlier point and asks no model. */
    private fun createJob(
        exchange: HttpExchange,
        goesBackOnly: Boolean = false,
    ) {
        val obj = readBoundedJson(exchange, MAX_JOB_BODY_BYTES) ?: return
        if (goesBackOnly) obj.optJSONObject("conversation")?.put("goesBackOnly", true)
        val jobId =
            "job-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(12)
        val spec = VpsJobSpec.fromJson(obj, jobId, envProvider)
        if (spec.repo.isBlank() || goesBackOnly && spec.conversation == null) {
            spec.wipeSecrets()
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", if (spec.repo.isBlank()) "repo alanı zorunlu" else "conversation alanı zorunlu"))
            return
        }
        if (spec.film != null && (spec.conversation == null || studio?.isReady != true)) {
            spec.wipeSecrets()
            sendJson(exchange, if (spec.conversation == null) 400 else 503, JSONObject().put("ok", false).put("error", if (spec.conversation == null) "conversation alanı zorunlu" else "Bu sunucuda film stüdyosu kurulu değil"))
            return
        }
        // Same rules as the tool routes: a job's repo and branches are validated before anything touches git.
        if (!VpsLocalTools.isSafeRepository(spec.repo) ||
            (spec.newBranch.isNotBlank() && !VpsLocalTools.isSafeBranch(spec.newBranch)) ||
            (spec.baseBranch.isNotBlank() && !VpsLocalTools.isSafeBranch(spec.baseBranch))
        ) {
            spec.wipeSecrets()
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Geçersiz repo veya dal adı"))
            return
        }
        // Kırmızı çizgi: main'e doğrudan yazılamaz; ancak main'den güvenli feat/evo/fix dalına
        // branching + Draft PR serbesttir (baseBranch=main kabul). newBranch main/master olamaz.
        if (isMain(spec.newBranch) || isMaster(spec.newBranch)) {
            spec.wipeSecrets()
            sendJson(
                exchange,
                400,
                JSONObject()
                    .put(
                        "ok",
                        false,
                    ).put("error", "KIRMIZI ÇİZGİ: main/master dalına doğrudan iş açılamaz (blockMain=true, allowAutoMerge=false)"),
            )
            return
        }
        val (job, existingActiveId) = admitJob(spec, jobId)
        if (job == null) {
            spec.wipeSecrets()
            sendJson(
                exchange,
                409,
                JSONObject()
                    .put("ok", false)
                    .put("jobId", existingActiveId)
                    .put("branch", spec.newBranch)
                    .put("error", "Aynı repo ve dal ya da aynı sohbet için aktif bir iş zaten çalışıyor ($existingActiveId)"),
            )
            return
        }
        if (enablePricingCatalogSync && PricingCatalogSync.isStale()) {
            PricingCatalogSync.launchBackgroundSync(
                scope = scope,
                cacheFile = File(System.getProperty("java.io.tmpdir"), "tessera-pricing-catalog.json"),
            )
        }
        resumableRequests.save(jobId, obj)
        launchJob(job, spec, jobId)
        sendJson(exchange, 200, JSONObject().put("jobId", jobId).put("status", job.status).put("branch", spec.newBranch))
    }

    /** Answers before the work is done. Nobody has to hear that it failed: the job then does the same itself and says why. */
    private fun warmUp(exchange: HttpExchange) {
        val obj = readToolJson(exchange) ?: return
        val repo = obj.optString("repo").trim()
        val baseBranch = obj.optString("baseBranch").trim().ifEmpty { "main" }
        if (!VpsLocalTools.isSafeRepository(repo) || !VpsLocalTools.isSafeBranch(baseBranch)) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Geçersiz repo veya dal adı"))
            return
        }
        val githubToken = VpsJobSpec.resolveGithubToken(obj.optString("githubToken"), envProvider)
        scope.launch { runCatching { engine.warmUp(repo, baseBranch, githubToken) } }
        sendJson(exchange, 202, JSONObject().put("ok", true).putOpt("abilities", abilities?.stamp))
    }

    /** What jobs can use beyond their own tools: programs they installed, and the skills and services that the user keeps in the app. */
    private fun routeAbilities(
        exchange: HttpExchange,
        path: String,
    ) {
        val name = path.removePrefix("/v2/abilities").removePrefix("/")
        when {
            abilities == null -> {
                sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bu sunucuda araç kutusu yok"))
            }

            name.isEmpty() && exchange.requestMethod == "GET" -> {
                sendJson(exchange, 200, abilities.toJson().put("ok", true))
            }

            name == "library" && exchange.requestMethod == "GET" -> {
                sendJson(exchange, 200, abilities.library.toJson().put("ok", true))
            }

            name.isEmpty() && exchange.requestMethod == "PUT" -> {
                val obj = readBoundedJson(exchange, MAX_ABILITIES_BYTES) ?: return
                abilities.update(obj)
                sendJson(exchange, 200, JSONObject().put("ok", true))
            }

            name.startsWith("tools/") && exchange.requestMethod == "DELETE" -> {
                val isGone = abilities.toolbox.remove(name.removePrefix("tools/"))
                sendJson(exchange, if (isGone) 200 else 404, JSONObject().put("ok", isGone))
            }

            // Asks the service again what it can do and says what went wrong.
            name.startsWith("services/") && exchange.requestMethod == "POST" -> {
                val config = abilities.services.configs().firstOrNull { it.name == name.removePrefix("services/") }
                val error = if (config == null) "Böyle bir hizmet yok" else abilities.services.ask(config)
                sendJson(exchange, if (config == null) 404 else 200, abilities.toJson().put("ok", error.isEmpty()).put("error", error))
            }

            else -> {
                sendJson(exchange, 405, JSONObject().put("ok", false).put("error", "Yöntem desteklenmiyor"))
            }
        }
    }

    /** `/v2/films` lists the films and what the studio has, `/v2/films/{id}/{n}.mp4` and `.jpg` are a version and its poster. */
    private fun routeFilms(
        exchange: HttpExchange,
        path: String,
    ) {
        val parts = path.removePrefix("/v2/films").trim('/').split('/').filter { it.isNotEmpty() }
        val method = exchange.requestMethod
        when {
            studio == null -> sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bu sunucuda film stüdyosu yok"))
            parts.isEmpty() && method == "GET" -> sendJson(exchange, 200, studio.toJson().put("ok", true))
            parts.size == 2 && parts[1] == "clips" -> routeClips(exchange, studio.clips, parts[0])
            parts.size == 3 && parts[1] == "clips" && method == "DELETE" -> studio.clips.remove(parts[0], parts[2]).let { sendJson(exchange, if (it) 200 else 404, JSONObject().put("ok", it)) }
            parts.size == 1 && method == "DELETE" -> {
                val isGone = studio.films.delete(parts[0])
                // Clips may be there before the first version of their film.
                val clips = studio.clips
                runCatching { clips.delete(parts[0]) }
                sendJson(exchange, if (isGone) 200 else 404, JSONObject().put("ok", isGone))
            }
            parts.size == 2 && method == "GET" -> {
                val file = studio.films.file(parts[0], parts[1])
                if (file == null) sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Film bulunamadı")) else sendFile(exchange, file, if (file.extension == "mp4") "video/mp4" else "image/jpeg")
            }
            else -> sendJson(exchange, 405, JSONObject().put("ok", false).put("error", "Yöntem desteklenmiyor"))
        }
    }

    /** The clips that the user made elsewhere: GET lists them, POST adds the one in the body. */
    private fun routeClips(
        exchange: HttpExchange,
        clips: FilmClips,
        film: String,
    ) {
        try {
            when (exchange.requestMethod) {
                "GET" -> Unit
                "POST" -> exchange.requestBody.use { clips.add(film, it) }
                else -> return sendJson(exchange, 405, JSONObject().put("ok", false).put("error", "Yöntem desteklenmiyor"))
            }
            sendJson(exchange, 200, JSONObject().put("ok", true).put("clips", JSONArray(clips.of(film).map { JSONObject().put("name", it.name).put("bytes", it.length()) })))
        } catch (e: IllegalArgumentException) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Film bulunamadı"))
        } catch (e: IOException) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", e.message ?: "Klip alınamadı"))
        }
    }

    private fun sendFile(
        exchange: HttpExchange,
        file: File,
        type: String,
    ) {
        exchange.responseHeaders.add("Content-Type", type)
        exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(200, file.length())
        exchange.responseBody.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /** The user's Google Colab: signing in, what is left of it, and the machines that jobs have right now. */
    private fun routeColab(
        exchange: HttpExchange,
        path: String,
    ) {
        val name = path.removePrefix("/v2/colab").removePrefix("/")
        val method = exchange.requestMethod
        val isDone =
            when {
                colab == null -> {
                    sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bu sunucuda Google Colab yok"))
                    return
                }

                name.isEmpty() && method == "GET" -> true

                name.isEmpty() && method == "PUT" -> {
                    val limit = (readBoundedJson(exchange, MAX_COLAB_BYTES) ?: return).optDouble("jobLimit")
                    if (!limit.isNaN()) colab.limitJobs(limit)
                    !limit.isNaN()
                }

                name.isEmpty() && method == "DELETE" -> {
                    colab.disconnect()
                    true
                }

                name == "connect" && method == "POST" -> {
                    colab.connect()
                    true
                }

                name == "code" && method == "POST" -> colab.enter((readBoundedJson(exchange, MAX_COLAB_BYTES) ?: return).optString("code"))

                name.startsWith("machines/") && method == "DELETE" -> colab.stop(name.removePrefix("machines/"))

                else -> {
                    sendJson(exchange, 405, JSONObject().put("ok", false).put("error", "Yöntem desteklenmiyor"))
                    return
                }
            }
        sendJson(exchange, if (isDone) 200 else 400, colab.toJson().put("ok", isDone))
    }

    /** Registers a job unless one for the same repo and branch, or of the same chat, is still active. Returns (job, null) or (null, activeId). */
    private fun admitJob(
        spec: VpsJobSpec,
        jobId: String,
    ): Pair<VpsJobRegistry.Job?, String?> =
        synchronized(jobCreationLock) {
            val duplicate =
                registry.jobs.values.firstOrNull { existing ->
                    val sameChat = spec.conversation != null && existing.spec.conversation?.id == spec.conversation.id
                    !existing.terminal &&
                        existing.spec.repo.equals(spec.repo, ignoreCase = true) &&
                        (sameChat || existing.spec.newBranch.equals(spec.newBranch, ignoreCase = true))
                }
            if (duplicate != null) null to duplicate.id else registry.create(spec, jobId) to null
        }

    /**
     * Starts the coding job a chat session asked for, after the user confirmed it. It goes through the same
     * validation, duplicate rule and queue as `POST /v2/jobs`. Bindings come from the chat model, since the confirm
     * request carries no model choice. Throws [IllegalArgumentException] or [IllegalStateException] when rejected.
     */
    private fun startChatCodingJob(
        repo: String,
        baseBranch: String,
        branch: String,
        prompt: String,
    ): String {
        val model = chatModel ?: error("Coding jobs are not configured")
        val jobId = "job-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val bindings =
            JSONArray(
                listOf("planner", "worker").map { role ->
                    JSONObject()
                        .put("role", role)
                        .put("provider", "openai")
                        .put("model", model.model)
                        .put("baseUrl", model.baseUrl)
                        .put("apiKey", model.apiKey)
                },
            )
        val body =
            JSONObject()
                .put("repo", repo)
                .put("baseBranch", baseBranch)
                .put("newBranch", branch)
                .put("prompt", prompt)
                .put("modelBindings", bindings)
                .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
        val spec = VpsJobSpec.fromJson(body, jobId, envProvider)
        if (!VpsLocalTools.isSafeRepository(spec.repo) ||
            !VpsLocalTools.isSafeBranch(spec.newBranch) ||
            !VpsLocalTools.isSafeBranch(spec.baseBranch) ||
            isMain(spec.newBranch) ||
            isMaster(spec.newBranch)
        ) {
            spec.wipeSecrets()
            throw IllegalArgumentException("Invalid repo or branch for a coding job")
        }
        val (job, activeId) = admitJob(spec, jobId)
        if (job == null) {
            spec.wipeSecrets()
            throw IllegalStateException("A job for this repo and branch is already active ($activeId)")
        }
        launchJob(job, spec, jobId)
        return jobId
    }

    /** Read-only checkout of [repo] at [branch] for chat repo tools. The caller must run `close()` when the turn ends. */
    private fun openChatRepo(
        repo: String,
        branch: String,
    ): ChatRepoCheckout {
        toolWorkspacesRoot.mkdirs()
        val root = Files.createTempDirectory(toolWorkspacesRoot.toPath(), "chat-tools-").toFile()
        try {
            val tools =
                toolWorktreeFactory?.invoke(repo, branch, root)
                    ?: VpsLocalTools(root, envProvider = envProvider).also { it.prepareIsolatedToolWorktree(repo, branch) }
            return ChatRepoCheckout(tools) {
                runCatching { tools.cleanupIsolatedToolWorktree(repo) }
                root.deleteRecursively()
            }
        } catch (t: Throwable) {
            root.deleteRecursively()
            throw t
        }
    }

    /** Redacts secrets from chat text before it is stored for output or sent in an event. */
    private fun chatRedact(text: String): String =
        VpsLocalTools.redactShellOutput(
            text,
            listOfNotNull(chatModel?.apiKey, token, envProvider("GITHUB_TOKEN"), envProvider("GH_TOKEN"))
                .filter { it.isNotBlank() },
        )

    /**
     * Lifecycle hook for every job: mirrors the job into its chat thread, and once it is terminal records its lesson.
     * Each step is isolated, so a failure in one never blocks the job or the other step.
     */
    private fun onJobLifecycleChanged(job: VpsJobRegistry.Job) {
        runCatching {
            if (job.terminal && job.status != "interrupted") pendingJobStore.remove(job.id) else pendingJobStore.save(job)
            if (job.terminal && job.status != "interrupted") resumableRequests.remove(job.id)
        }.onFailure {
            System.err.println("[vps-pending-jobs] lifecycle persist skipped: ${it.javaClass.simpleName}")
        }
        runCatching {
            val lifecycle = lifecycleOf(job)
            runCatching { jobChatMirror.sync(lifecycle) }.onFailure { logJobHookFailure("chat", it) }
            if (lifecycle.terminal) {
                runCatching { jobLessonLog.record(lifecycle) }.onFailure { logJobHookFailure("lesson", it) }
            }
        }.onFailure { logJobHookFailure("lifecycle", it) }
    }

    private fun lifecycleOf(job: VpsJobRegistry.Job): VpsJobLifecycle {
        val summary = registry.summaryOf(job)
        return VpsJobLifecycle(
            jobId = job.id,
            repo = summary.repo,
            baseBranch = summary.baseBranch,
            branch = summary.newBranch,
            status = summary.status,
            terminal = summary.terminal,
            promptPreview = summary.promptPreview,
            prUrl = registry.prUrlOf(job),
            model = summary.model,
            costUsd = summary.costUsd,
            cacheHitPct = summary.cacheHitPct,
            lastError = summary.lastError,
            createdAtMs = summary.createdAtMs,
            finishedAtMs = summary.finishedAtMs,
        )
    }

    private fun logJobHookFailure(
        step: String,
        t: Throwable,
    ) {
        System.err.println("[vps-job-lifecycle] $step atlandı: ${t.javaClass.simpleName}")
    }

    private fun launchJob(
        job: VpsJobRegistry.Job,
        spec: VpsJobSpec,
        jobId: String,
    ) {
        job.scheduler = jobScheduler
        val jobSecrets =
            ArrayList<String>().apply {
                if (spec.githubToken.isNotBlank()) add(spec.githubToken)
                if (spec.apiKey.isNotBlank()) add(spec.apiKey)
                spec.bindings.forEach { b -> if (b.apiKey.isNotBlank()) add(b.apiKey) }
                spec.freeTierPool.forEach { ep -> if (ep.apiKey.isNotBlank()) add(ep.apiKey) }
                envProvider("GITHUB_TOKEN")?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
                envProvider("GH_TOKEN")?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
            }
        job.coroutine =
            jobScheduler.submit(
                id = jobId,
                needsSlot = spec.conversation == null,
                onQueued = { pos ->
                    job.status = "queued"
                    job.emit(
                        "queued",
                        JSONObject()
                            .put("jobId", jobId)
                            .put("queuePosition", pos)
                            .put("message", "İş kuyrukta bekliyor (konum $pos)."),
                    )
                },
                onPositionChanged = { pos ->
                    if (!job.terminal) {
                        job.emit(
                            "queued",
                            JSONObject()
                                .put("jobId", jobId)
                                .put("queuePosition", pos)
                                .put("message", "İş kuyrukta bekliyor (konum $pos)."),
                        )
                    }
                },
            ) {
                job.markStarted()
                registry.notifyLifecycleChanged(job)
                job.emit("status", JSONObject().put("message", "İş başladı: ${spec.repo}@${spec.baseBranch} → ${spec.newBranch}"))
                val ctx = VpsJobContext(job, registry)
                ctx.lessons =
                    runCatching { jobLessonLog.recent(limit = JobLessonLog.MAX_RECORDS) }
                        .onFailure { logJobHookFailure("lesson", it) }
                        .getOrDefault(emptyList())
                // Secrets are wiped BEFORE the job turns terminal, so anyone who sees
                // the terminal state (SSE clients, tests) never sees a live token.
                var outcome: Pair<String, JSONObject>
                try {
                    engine.run(ctx)
                    outcome = "completed" to JSONObject().put("summary", "İş tamamlandı.")
                } catch (ce: CancellationException) {
                    outcome = "cancelled" to JSONObject().put("message", "İş iptal edildi.")
                } catch (t: Throwable) {
                    val rawMsg = t.message ?: t.javaClass.simpleName
                    val safeMsg = VpsOutputRedactor.text(rawMsg, jobSecrets + token)
                    outcome = "error" to JSONObject().put("message", safeMsg)
                } finally {
                    jobSecrets.clear()
                    spec.wipeSecrets()
                }
                registry.finish(job, outcome.first, outcome.second)
            }
    }

    /**
     * A job started by the runner itself (background CI repair): same duplicate rule and queue as POST /v2/jobs.
     * Returns the job id, or null when a job for the same repo and branch is still active.
     */
    fun submitInternalJob(spec: VpsJobSpec): String? {
        val jobId = "job-" + UUID.randomUUID().toString().replace("-", "").take(12)
        val job =
            synchronized(jobCreationLock) {
                val duplicate =
                    registry.jobs.values.any { existing ->
                        !existing.terminal &&
                            existing.spec.repo.equals(spec.repo, ignoreCase = true) &&
                            existing.spec.newBranch.equals(spec.newBranch, ignoreCase = true)
                    }
                if (duplicate) null else registry.create(spec, jobId)
            } ?: return null
        launchJob(job, spec, jobId)
        return jobId
    }

    private fun launchAutopilotJob(job: VpsJobRegistry.Job) {
        val spec = job.spec
        job.scheduler = jobScheduler
        job.coroutine =
            jobScheduler.submit(
                id = job.id,
                onQueued = { pos ->
                    job.status = "queued"
                    job.emit(
                        "queued",
                        JSONObject()
                            .put("jobId", job.id)
                            .put("queuePosition", pos)
                            .put("message", "Autopilot işi kuyrukta bekliyor (konum $pos)."),
                    )
                },
                onPositionChanged = { pos ->
                    if (!job.terminal) {
                        job.emit(
                            "queued",
                            JSONObject()
                                .put("jobId", job.id)
                                .put("queuePosition", pos)
                                .put("message", "Autopilot işi kuyrukta bekliyor (konum $pos)."),
                        )
                    }
                },
            ) {
                job.markStarted()
                registry.notifyLifecycleChanged(job)
                val ctx = VpsJobContext(job, registry)
                try {
                    engine.run(ctx)
                    registry.finish(job, "completed", JSONObject().put("summary", "Autopilot işi tamamlandı."))
                } catch (ce: CancellationException) {
                    registry.finish(job, "cancelled", JSONObject().put("message", "İş iptal edildi."))
                } catch (t: Throwable) {
                    registry.finish(job, "error", JSONObject().put("message", t.message ?: t.javaClass.simpleName))
                } finally {
                    autopilotLedger.completeByJobId(job.id, if (job.terminal) job.status else "completed")
                    spec.wipeSecrets()
                }
            }
    }

    /**
     * P0: `/v2/autopilot/heal` asenkron ve doğrulamalıdır. `repo` (owner/repo) ve `baseBranch`
     * (güvenli git ref: '-' ile başlayamaz, '..'/yol kaçışı/kontrol karakteri içeremez, master
     * olamaz) iş oluşturulmadan ÖNCE reddedilir. Doğrulama geçince heal işlemi [scope] üzerinde
     * arka plana alınır (CI log çekme/tanılama HTTP thread'ini bloklamaz) ve yanıt hemen
     * `202 Accepted` + job/draft detayları ile döner. Sonuç `/v2/jobs/{jobId}` ve
     * `/v2/autopilot/status` üzerinden izlenir; kırmızı çizgiler sabittir
     * (`allowAutoMerge=false`, `blockMain=true`, yalnızca Draft PR).
     */
    private fun autopilotHeal(exchange: HttpExchange) {
        val obj = readBoundedJson(exchange, MAX_JOB_BODY_BYTES) ?: return
        val repo = obj.optString("repo").trim()
        if (repo.isBlank()) {
            sendJson(exchange, 422, JSONObject().put("ok", false).put("error", "repo alanı zorunlu").put("status", "INVALID"))
            return
        }
        if (!VpsLocalTools.isSafeRepository(repo)) {
            sendJson(
                exchange,
                422,
                JSONObject()
                    .put("ok", false)
                    .put("status", "INVALID")
                    .put("error", "repo 'owner/repo' biçiminde olmalı (geçersiz karakter veya yol kaçışı reddedilir)"),
            )
            return
        }
        val baseBranch = obj.optString("baseBranch").trim().ifBlank { "main" }
        if (!VpsLocalTools.isSafeBranch(baseBranch) || isMaster(baseBranch)) {
            sendJson(
                exchange,
                422,
                JSONObject()
                    .put("ok", false)
                    .put("status", "INVALID")
                    .put("error", "baseBranch güvenli bir git ref değil ('-' ile başlayamaz, '..' veya yol kaçışı içeremez, master olamaz)"),
            )
            return
        }
        val source =
            runCatching {
                AutopilotFailureSource.valueOf(obj.optString("source", "CI_RUN").trim().uppercase())
            }.getOrDefault(AutopilotFailureSource.CI_RUN)
        val attemptsRaw = obj.optInt("maxHealAttempts", VpsAutopilotHealer.DEFAULT_MAX_HEAL_ATTEMPTS)
        val log = obj.optString("log")
        val commitSha = obj.optString("commitSha")
        val githubToken =
            VpsJobSpec.resolveGithubToken(
                obj.optString("githubToken").trim().ifBlank { obj.optString("ghToken").trim() },
                envProvider,
            )
        val bindings = parseAutopilotBindings(obj)
        val apiKey = obj.optString("apiKey")
        val baseUrl = obj.optString("baseUrl")
        val model = obj.optString("model")
        val jobId =
            "job-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(12)
        // Async dispatch: heal() (CI log fetch, diagnosis, admission, job creation) runs in the
        // background; the HTTP thread returns 202 immediately and is never blocked.
        scope.launch {
            runCatching {
                autopilotHealer.heal(
                    repo = repo,
                    baseBranch = baseBranch,
                    log = log,
                    commitSha = commitSha,
                    githubToken = githubToken,
                    source = source,
                    maxHealAttempts = attemptsRaw,
                    bindings = bindings,
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    model = model,
                    jobId = jobId,
                )
            }
        }
        sendJson(
            exchange,
            202,
            JSONObject()
                .put("ok", true)
                .put("status", "queued")
                .put("jobId", jobId)
                .put("repo", repo)
                .put("baseBranch", baseBranch)
                .put("branchPrefix", "fix/autopilot-")
                .put("jobUrl", "/v2/jobs/$jobId")
                .put("statusUrl", "/v2/autopilot/status")
                .put("allowAutoMerge", false)
                .put("blockMain", true)
                .put("draftPr", true),
        )
    }

    /**
     * Parses optional heal `bindings` (JSONArray of role rows, or JSONObject role -> row),
     * mirroring `VpsJobSpec.fromJson` for `modelBindings`. Absent/blank roles are dropped;
     * apiKeys stay in memory only and are wiped with the job spec.
     */
    private fun parseAutopilotBindings(obj: JSONObject): List<VpsModelBinding> {
        val raw = obj.opt("bindings") ?: obj.opt("modelBindings") ?: return emptyList()

        fun row(
            role: String,
            b: JSONObject,
        ): VpsModelBinding? {
            val cleanRole = role.trim().lowercase()
            if (cleanRole.isBlank()) return null
            return VpsModelBinding(
                role = cleanRole,
                provider = b.optString("provider").trim().lowercase(),
                model = b.optString("model").trim(),
                baseUrl = b.optString("baseUrl").trim().trimEnd('/'),
                apiKey = b.optString("apiKey"),
                locked = b.optBoolean("locked", false),
                effort = LlmRequestParams.chosenEffort(b.optString("effort")),
            )
        }
        return when (raw) {
            is org.json.JSONArray -> {
                (0 until raw.length()).mapNotNull { i ->
                    val b = raw.optJSONObject(i) ?: return@mapNotNull null
                    row(b.optString("role"), b)
                }
            }

            is JSONObject -> {
                raw
                    .keys()
                    .asSequence()
                    .mapNotNull { role ->
                        val b = raw.optJSONObject(role) ?: return@mapNotNull null
                        row(role, b)
                    }.toList()
            }

            else -> {
                emptyList()
            }
        }
    }

    private fun runToolShell(exchange: HttpExchange) {
        val body = readToolJson(exchange) ?: return
        val repo = requiredString(body, "repo") ?: return badToolRequest(exchange, "repo alanı zorunlu")
        val branch = requiredString(body, "branch") ?: return badToolRequest(exchange, "branch alanı zorunlu")
        val command = requiredString(body, "command") ?: return badToolRequest(exchange, "command alanı zorunlu")
        val timeoutValue = body.opt("timeoutSec")
        if (timeoutValue !is Number || timeoutValue.toDouble() % 1.0 != 0.0) {
            return badToolRequest(exchange, "timeoutSec tam sayı olmalı")
        }
        val timeout = timeoutValue.toInt()
        if (timeout !in 1..VpsLocalTools.MAX_SHELL_TIMEOUT_SEC) {
            return badToolRequest(exchange, "timeoutSec 1..${VpsLocalTools.MAX_SHELL_TIMEOUT_SEC} aralığında olmalı")
        }
        val tools = openToolWorktree(exchange, repo, branch, shell = true) ?: return
        try {
            val result = tools.runShell(command, timeout)
            sendJson(
                exchange,
                200,
                JSONObject().put("ok", result.exitCode == 0).put("exitCode", result.exitCode).put("output", result.output),
            )
        } catch (t: Throwable) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", safeToolError(t.message ?: t.javaClass.simpleName)))
        } finally {
            tools.cleanupIsolatedToolWorktree(repo)
        }
    }

    private fun verifyToolWebUi(exchange: HttpExchange) {
        val body = readToolJson(exchange) ?: return
        val repo = requiredString(body, "repo") ?: return badToolRequest(exchange, "repo alanı zorunlu")
        val branch = requiredString(body, "branch") ?: return badToolRequest(exchange, "branch alanı zorunlu")
        val target = requiredString(body, "target") ?: return badToolRequest(exchange, "target alanı zorunlu")
        val captureOcr = body.opt("captureOcr")
        if (captureOcr !is Boolean) return badToolRequest(exchange, "captureOcr boolean olmalı")
        val tools = openToolWorktree(exchange, repo, branch, shell = false) ?: return
        try {
            val report = tools.verifyWebUi(target, captureOcr = captureOcr)
            val status =
                when {
                    report.startsWith("verify_web_ui OK") -> "pass"
                    report.startsWith("verify_web_ui FAIL") -> "fail"
                    else -> "unavailable"
                }
            sendJson(exchange, 200, JSONObject().put("ok", status != "fail").put("status", status).put("report", report))
        } catch (t: Throwable) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", safeToolError(t.message ?: t.javaClass.simpleName)))
        } finally {
            tools.cleanupIsolatedToolWorktree(repo)
        }
    }

    private fun runToolSecurityGate(exchange: HttpExchange) {
        val body = readToolJson(exchange) ?: return
        val repo = requiredString(body, "repo") ?: return badToolRequest(exchange, "repo alanı zorunlu")
        val branch = requiredString(body, "branch") ?: return badToolRequest(exchange, "branch alanı zorunlu")
        val baseline = body.optString("baseBranch").trim().takeIf { it.isNotBlank() } ?: "main"
        if (!VpsLocalTools.isSafeBranch(baseline) || branch.equals(baseline, ignoreCase = true)) {
            return badToolRequest(exchange, "baseBranch biçimi geçersiz veya branch ile aynı")
        }
        val tools = openToolWorktree(exchange, repo, branch, shell = false) ?: return
        try {
            val gate = tools.runSecurityLintGate(baselineBranch = baseline, autoFormatKtlint = false)
            val findings = JSONArray()
            gate.findings.forEach { finding ->
                findings.put(JSONObject().put("tool", finding.tool).put("status", finding.status).put("detail", finding.detail))
            }
            sendJson(
                exchange,
                if (gate.blocked) 422 else 200,
                JSONObject()
                    .put("ok", !gate.blocked)
                    .put("blocked", gate.blocked)
                    .put("findings", findings)
                    .put("feedback", gate.feedback)
                    .put("checklist", gate.checklist),
            )
        } catch (t: Throwable) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", safeToolError(t.message ?: t.javaClass.simpleName)))
        } finally {
            tools.cleanupIsolatedToolWorktree(repo)
        }
    }

    private fun openToolWorktree(
        exchange: HttpExchange,
        repo: String,
        branch: String,
        shell: Boolean,
    ): VpsLocalTools? {
        if (!VpsLocalTools.isSafeRepository(repo)) {
            badToolRequest(exchange, "repo biçimi geçersiz")
            return null
        }
        if (!VpsLocalTools.isSafeBranch(branch)) {
            badToolRequest(exchange, "branch biçimi geçersiz")
            return null
        }
        if (shell && (branch.equals("main", true) || branch.equals("master", true))) {
            sendJson(exchange, 403, JSONObject().put("ok", false).put("error", "KIRMIZI ÇİZGİ: main/master dalında shell çalıştırılamaz"))
            return null
        }
        var workspace: File? = null
        return try {
            toolWorkspacesRoot.mkdirs()
            val root = Files.createTempDirectory(toolWorkspacesRoot.toPath(), "tool-").toFile()
            workspace = root
            toolWorktreeFactory?.invoke(repo, branch, root) ?: VpsLocalTools(root, envProvider = envProvider).also {
                it.prepareIsolatedToolWorktree(repo, branch)
            }
        } catch (t: Throwable) {
            runCatching { workspace?.deleteRecursively() }
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", safeToolError(t.message ?: t.javaClass.simpleName)))
            null
        }
    }

    private fun readToolJson(exchange: HttpExchange): JSONObject? = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES)

    private fun readBoundedJson(
        exchange: HttpExchange,
        maxBytes: Int,
    ): JSONObject? {
        val contentLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "İstek gövdesi çok büyük"))
            return null
        }
        val bytes = exchange.requestBody.use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "İstek gövdesi çok büyük"))
            return null
        }
        val parsed = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
        if (parsed == null) sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Geçersiz JSON gövdesi"))
        return parsed
    }

    private fun requiredString(
        body: JSONObject,
        key: String,
    ): String? = (body.opt(key) as? String)?.takeIf { it.isNotBlank() }

    private fun badToolRequest(
        exchange: HttpExchange,
        message: String,
    ) {
        sendJson(exchange, 400, JSONObject().put("ok", false).put("error", message))
    }

    private fun safeToolError(message: String): String =
        VpsOutputRedactor
            .text(
                message,
                listOf(token) + listOf("GITHUB_TOKEN", "GH_TOKEN", "OPENAI_API_KEY", "ANTHROPIC_API_KEY", "GEMINI_API_KEY", "XAI_API_KEY")
                    .mapNotNull { envProvider(it)?.takeIf(String::isNotBlank) },
            ).take(1_000)

    private fun postRoomMessage(
        exchange: HttpExchange,
        room: String,
    ) {
        val body = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val sender = requiredString(body, "sender")
        val role = requiredString(body, "role")
        val text = requiredString(body, "body")
        if (sender == null || role == null || text == null) {
            badToolRequest(exchange, "sender, role ve body zorunludur")
            return
        }
        val rawLockAction = body.opt("lockAction")
        val rawLockResource = body.opt("lockResource")
        if ((rawLockAction != null && rawLockAction != JSONObject.NULL && rawLockAction !is String) ||
            (rawLockResource != null && rawLockResource != JSONObject.NULL && rawLockResource !is String)
        ) {
            badToolRequest(exchange, "lockAction ve lockResource metin olmalıdır")
            return
        }
        try {
            val message =
                agentRoomStore.append(
                    room = room,
                    sender = sender,
                    role = role,
                    body = text,
                    lockAction = rawLockAction as? String,
                    lockResource = rawLockResource as? String,
                )
            sendJson(exchange, 201, JSONObject().put("ok", true).put("message", message.toJson()))
        } catch (e: IllegalArgumentException) {
            badToolRequest(exchange, e.message ?: "Geçersiz oda mesajı")
        }
    }

    private fun getRoomMessages(
        exchange: HttpExchange,
        room: String,
    ) {
        try {
            val query = queryParameters(exchange)
            val limit = query["limit"]?.let { it.toIntOrNull() ?: throw IllegalArgumentException("Geçersiz limit") } ?: 50
            require(limit in 1..200) { "limit 1..200 olmalıdır" }
            val sinceMs = query["sinceMs"]?.let { raw -> raw.toLongOrNull() ?: throw IllegalArgumentException("Geçersiz sinceMs") }
            val messages =
                agentRoomStore.messages(
                    room = room,
                    limit = limit,
                    sinceId = query["sinceId"]?.takeIf { it.isNotBlank() },
                    sinceMs = sinceMs,
                )
            sendJson(
                exchange,
                200,
                JSONObject()
                    .put("ok", true)
                    .put("room", room)
                    .put("messages", JSONArray(messages.map { it.toJson() })),
            )
        } catch (e: IllegalArgumentException) {
            badToolRequest(exchange, e.message ?: "Geçersiz oda sorgusu")
        }
    }

    private fun streamRoomEvents(
        exchange: HttpExchange,
        room: String,
    ) {
        val subscription =
            try {
                val query = queryParameters(exchange)
                val tail = query["tail"]?.let { it.toIntOrNull() ?: throw IllegalArgumentException("Geçersiz tail") } ?: 0
                require(tail in 0..200) { "tail 0..200 olmalıdır" }
                agentRoomStore.subscribe(room) to tail
            } catch (e: IllegalArgumentException) {
                badToolRequest(exchange, e.message ?: "Geçersiz SSE isteği")
                return
            }
        val tail = subscription.second
        val subscriber = subscription.first
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-cache")
        exchange.responseHeaders.add("Connection", "keep-alive")
        exchange.responseHeaders.add("X-Accel-Buffering", "no")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody.bufferedWriter(Charsets.UTF_8)
        var lastId = 0L
        try {
            // Subscribe before reading the tail so a concurrent append cannot fall into a gap.
            val replay = if (tail > 0) agentRoomStore.messages(room, limit = tail) else emptyList()
            replay.forEach { message ->
                out.write("id: ${message.id}\nevent: message\ndata: ${message.toJson()}\n\n")
                lastId = maxOf(lastId, message.id.toLongOrNull() ?: lastId)
            }
            out.flush()
            while (true) {
                val message = subscriber.queue.poll(keepAliveMs, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (message == null) {
                    out.write(": keepalive\n\n")
                } else {
                    val id = message.id.toLongOrNull() ?: 0L
                    if (id > lastId) {
                        out.write("id: ${message.id}\nevent: message\ndata: ${message.toJson()}\n\n")
                        lastId = id
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // Client disconnected; the persistent history remains available via tail/messages.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            subscriber.close()
            runCatching { out.close() }
        }
    }

    private fun queryParameters(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery
            ?.split('&')
            ?.filter { it.isNotBlank() }
            ?.associate { part ->
                val split = part.indexOf('=')
                if (split < 0) decode(part) to "" else decode(part.substring(0, split)) to decode(part.substring(split + 1))
            }.orEmpty()

    private fun streamEvents(
        exchange: HttpExchange,
        jobId: String,
    ) {
        val query = queryParameters(exchange)
        val lastIdHeader =
            exchange.requestHeaders
                .getFirst("Last-Event-ID")
                ?.trim()
                ?.toLongOrNull()
                ?: query["afterEventId"]?.trim()?.toLongOrNull()
                ?: 0L
        val limitParam =
            query["limit"]
                ?.trim()
                ?.toIntOrNull()
                ?.coerceIn(1, VpsJobEventStore.DEFAULT_MAX_EVENTS_PER_JOB)
                ?: VpsJobEventStore.DEFAULT_READ_LIMIT
        val job = registry.jobs[jobId]
        if (job == null) {
            val persisted = registry.readPersistedEvents(jobId, afterEventId = lastIdHeader, limit = limitParam)
            if (persisted == null) {
                sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı"))
                return
            }
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-cache")
            exchange.responseHeaders.add("Connection", "keep-alive")
            exchange.responseHeaders.add("X-Accel-Buffering", "no")
            exchange.sendResponseHeaders(200, 0)
            val out = exchange.responseBody.bufferedWriter(Charsets.UTF_8)
            try {
                for (evt in persisted) {
                    out.write("id: ${evt.id}\nevent: ${evt.type}\ndata: ${evt.data}\n\n")
                }
                out.flush()
            } catch (_: IOException) {
                // İstemci düştü; Last-Event-ID ile yeniden bağlanacak.
            } finally {
                runCatching { out.close() }
            }
            return
        }
        var lastId = lastIdHeader
        // The reply as it is being written is for clients that ask for it; older ones show every event they do not know.
        val seen = if (exchange.requestHeaders.getFirst(LIVE_HEADER) == "1") LiveReply.Seen() else null
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-cache")
        exchange.responseHeaders.add("Connection", "keep-alive")
        exchange.responseHeaders.add("X-Accel-Buffering", "no")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody.bufferedWriter(Charsets.UTF_8)
        try {
            while (true) {
                val batch: List<VpsJobRegistry.StoredEvent>
                val live: JSONObject?
                synchronized(job.monitor) {
                    // Tek bekleme: keepalive periyodunda uyanıp boş tura düşer (yorum satırı gönderilir).
                    if (job.events.none { it.id > lastId } && !job.terminal && seen?.let(job.live::hasNewsFor) != true) {
                        job.monitor.wait(keepAliveMs)
                    }
                    batch = job.events.filter { it.id > lastId }
                    live = seen?.let(job.live::newsFor)
                }
                if (batch.isEmpty()) {
                    if (job.terminal) break
                    // Without an id: a client that comes back asks for the events after the last real one.
                    out.write(if (live == null) ": keepalive\n\n" else "event: live\ndata: $live\n\n")
                    out.flush()
                    continue
                }
                for (evt in batch) {
                    out.write("id: ${evt.id}\nevent: ${evt.type}\ndata: ${evt.data}\n\n")
                    lastId = evt.id
                }
                if (batch.none { it.terminal } && live != null) out.write("event: live\ndata: $live\n\n")
                out.flush()
                if (batch.any { it.terminal }) break
            }
        } catch (_: IOException) {
            // İstemci düştü; Last-Event-ID ile yeniden bağlanacak.
        } finally {
            runCatching { out.close() }
        }
    }

    private fun control(
        exchange: HttpExchange,
        jobId: String,
    ) {
        val job = registry.jobs[jobId]
        if (job == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı"))
            return
        }
        val bodyObj = readBoundedJson(exchange, MAX_TOOL_BODY_BYTES) ?: return
        val action = bodyObj.optString("action")
        if (action.trim().lowercase() == "resume" && job.status in setOf("error", "cancelled", "stopped", "interrupted")) {
            // Terminal işlerde control(resume) 409 yerine mevcut resume akışına delege edilir.
            resumeJob(exchange, jobId)
            return
        }
        if (action.trim().lowercase() == "cancel") {
            // Kuyruktaki iş hiç başlamadan kaldırılır; çalışan işin coroutine'i de iptal edilir.
            jobScheduler.cancel(jobId)
        }
        val outcome = registry.control(job, action)
        val code =
            when {
                outcome.ok -> 200
                action.isBlank() || action.trim().lowercase() !in setOf("pause", "resume", "cancel") -> 400
                else -> 409
            }
        sendJson(
            exchange,
            code,
            JSONObject()
                .put("ok", outcome.ok)
                .put("action", action)
                .put("status", outcome.status)
                .put("message", outcome.message),
        )
    }

    /**
     * A message for a running job (`POST /v2/jobs/{id}/messages {"text": ..., "images": [{"mime", "data"}]}`): the worker
     * reads it at its next turn, so the user can steer the work ("şunu da ekle", "dur, yanlış dosya") without starting a
     * new job that knows nothing of the current one. 409 once the job is finished: the app then starts a new job.
     */
    private fun postUserMessage(
        exchange: HttpExchange,
        jobId: String,
    ) {
        val job = registry.jobs[jobId]
        if (job == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "İş bulunamadı"))
            return
        }
        val body = readBoundedJson(exchange, MAX_JOB_BODY_BYTES) ?: return
        val text = body.optString("text").trim()
        if (text.isEmpty()) {
            sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Boş mesaj"))
            return
        }
        if (text.length > MAX_USER_MESSAGE_CHARS) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "Mesaj çok uzun (en çok $MAX_USER_MESSAGE_CHARS karakter)"))
            return
        }
        // Under the job's lock, because an ending job hands back what it did not read.
        val message = UserMessage(text, Picture.listFrom(body.optJSONArray("images")))
        val taken = synchronized(job.monitor) { !job.terminal && !job.spec.readOnly && job.inbox.add(message) }
        if (!taken) {
            sendJson(exchange, 409, JSONObject().put("ok", false).put("status", job.status).put("error", "İş artık mesaj almıyor"))
            return
        }
        job.emit("user_message", JSONObject().put("message", "Mesaj çalışan işe iletildi; bir sonraki turda okunacak."))
        sendJson(exchange, 200, JSONObject().put("ok", true).put("status", job.status))
    }

    /** `POST /v2/chat/sessions`: body fields are all optional. Returns 201 with the new session id. */
    private fun createChatSession(exchange: HttpExchange) {
        val body = readOptionalJson(exchange, MAX_CHAT_BODY_BYTES) ?: return
        fun invalid(message: String): Unit = sendJson(exchange, 422, JSONObject().put("ok", false).put("error", message))

        val repo =
            when (val raw = body.opt("repo")) {
                null, JSONObject.NULL -> null
                !is String -> return invalid("repo must be a string")
                else -> raw.trim().ifBlank { null }?.also { if (!VpsLocalTools.isSafeRepository(it)) return invalid("repo must look like owner/repo") }
            }
        val baseBranch =
            when (val raw = body.opt("baseBranch")) {
                null, JSONObject.NULL -> null
                !is String -> return invalid("baseBranch must be a string")
                else -> raw.trim().ifBlank { null }?.also { if (!VpsLocalTools.isSafeBranch(it)) return invalid("baseBranch is not a safe git ref") }
            }
        val modelProfile =
            when (val raw = body.opt("modelProfile")) {
                null, JSONObject.NULL -> null
                !is String -> return invalid("modelProfile must be a string")
                else -> raw.trim().takeIf { it.isNotEmpty() }?.also { if (it.length > MAX_MODEL_PROFILE_CHARS) return invalid("modelProfile is too long") }
            }
        val maxBudgetUsd =
            when (val raw = body.opt("maxBudgetUsd")) {
                null, JSONObject.NULL -> null
                !is Number -> return invalid("maxBudgetUsd must be a number")
                else -> raw.toDouble().takeIf { it.isFinite() && it >= 0.0 }
                    ?: return invalid("maxBudgetUsd must be a finite number of at least 0")
            }
        val session = chatService.createSession(repo, baseBranch, modelProfile, maxBudgetUsd)
        sendJson(
            exchange,
            201,
            JSONObject().put("ok", true).put("sessionId", session.id).put("createdAtMs", session.createdAtMs),
        )
    }

    /** `GET /v2/chat/sessions?limit=N`: newest first, default 50, at most 200. */
    private fun listChatSessions(exchange: HttpExchange) {
        val limit = queryParameters(exchange)["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 50
        val arr = JSONArray()
        chatService.listSessions().take(limit).forEach { s ->
            arr.put(
                JSONObject()
                    .put("sessionId", s.id)
                    .put("createdAtMs", s.createdAtMs)
                    .put("repo", s.repo ?: JSONObject.NULL)
                    .put("baseBranch", s.baseBranch ?: JSONObject.NULL)
                    .put("messageCount", s.messages.size),
            )
        }
        sendJson(exchange, 200, JSONObject().put("ok", true).put("sessions", arr))
    }

    /** Dispatches `/v2/chat/sessions/{id}[/action]`. Session ids are not decoded again: the path is already decoded. */
    private fun routeChatSession(
        exchange: HttpExchange,
        path: String,
    ) {
        val match = CHAT_SESSION_PATH.matchEntire(path)
        if (match == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta"))
            return
        }
        val sessionId = match.groupValues[1]
        when (match.groupValues[2] to exchange.requestMethod) {
            "" to "GET" -> getChatSession(exchange, sessionId)
            "" to "DELETE" -> deleteChatSession(exchange, sessionId)
            "messages" to "POST" -> postChatMessage(exchange, sessionId)
            "events" to "GET" -> streamChatEvents(exchange, sessionId)
            "cancel" to "POST" -> cancelChatTurn(exchange, sessionId)
            "confirm" to "POST" -> confirmChatTurn(exchange, sessionId)
            else -> sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Bilinmeyen uç nokta"))
        }
    }

    private fun getChatSession(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        val session = chatService.getSession(sessionId)
        if (session == null) {
            sendChatSessionNotFound(exchange)
            return
        }
        sendJson(
            exchange,
            200,
            JSONObject()
                .put("ok", true)
                .put("sessionId", session.id)
                .put("messages", chatMessagesJson(session))
                .put("costUsd", ChatSessionService.COST_USD)
                .put("lastEventId", chatService.lastEventId(session.id)),
        )
    }

    /** Only user and assistant text is shown. Tool-call rounds stay internal to the model. */
    private fun chatMessagesJson(session: ChatSession): JSONArray {
        val arr = JSONArray()
        session.messages.forEach { m ->
            val visible =
                when (m.role) {
                    "user" -> true
                    "assistant" -> m.toolCalls.isEmpty() && m.content.isNotBlank()
                    else -> false
                }
            if (!visible) return@forEach
            val obj =
                JSONObject()
                    .put("role", m.role)
                    .put("text", chatRedact(m.content))
                    .put("turnId", m.turnId ?: JSONObject.NULL)
                    .put("atMs", m.createdAtMs)
            if (m.role == "user") obj.put("clientMessageId", m.clientMessageId ?: JSONObject.NULL)
            if (m.role == "assistant") obj.put("route", m.route ?: JSONObject.NULL)
            arr.put(obj)
        }
        return arr
    }

    private fun deleteChatSession(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        if (!chatService.delete(sessionId)) {
            sendChatSessionNotFound(exchange)
            return
        }
        sendJson(exchange, 200, JSONObject().put("ok", true))
    }

    /** `POST .../messages`: returns 202 with the turn id; the answer arrives on the events stream. */
    private fun postChatMessage(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        if (!chatService.sessionExists(sessionId)) {
            sendChatSessionNotFound(exchange)
            return
        }
        val body = readBoundedJson(exchange, MAX_CHAT_BODY_BYTES) ?: return
        val text = body.opt("text") as? String ?: return badToolRequest(exchange, "text alanı zorunlu")
        if (text.isBlank()) return badToolRequest(exchange, "text boş olamaz")
        if (text.length > MAX_CHAT_TEXT_CHARS) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "text en fazla $MAX_CHAT_TEXT_CHARS karakter olabilir"))
            return
        }
        val clientMessageId = (body.opt("clientMessageId") as? String)?.trim()
        if (clientMessageId.isNullOrEmpty() || clientMessageId.length > MAX_CLIENT_MESSAGE_ID_CHARS) {
            return badToolRequest(exchange, "clientMessageId zorunlu (1..$MAX_CLIENT_MESSAGE_ID_CHARS karakter)")
        }
        when (val outcome = chatService.sendMessage(sessionId, text, clientMessageId)) {
            is ChatSendOutcome.Accepted ->
                sendJson(
                    exchange,
                    202,
                    JSONObject().put("ok", true).put("turnId", outcome.turnId).put("clientMessageId", outcome.clientMessageId),
                )

            is ChatSendOutcome.Busy ->
                sendJson(
                    exchange,
                    409,
                    JSONObject().put("ok", false).put("error", "turn_in_progress").put("turnId", outcome.turnId),
                )

            ChatSendOutcome.NotFound -> sendChatSessionNotFound(exchange)
        }
    }

    /**
     * `GET .../events`: SSE stream for every turn of the session. Replays events above `Last-Event-ID` (or
     * `?afterEventId=`), then streams new ones until the client disconnects or the session is deleted.
     */
    private fun streamChatEvents(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        if (!chatService.sessionExists(sessionId)) {
            sendChatSessionNotFound(exchange)
            return
        }
        var cursor =
            exchange.requestHeaders.getFirst("Last-Event-ID")?.trim()?.toLongOrNull()
                ?: queryParameters(exchange)["afterEventId"]?.trim()?.toLongOrNull()
                ?: 0L
        exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-cache")
        exchange.responseHeaders.add("Connection", "keep-alive")
        exchange.responseHeaders.add("X-Accel-Buffering", "no")
        exchange.sendResponseHeaders(200, 0)
        val out = exchange.responseBody.bufferedWriter(Charsets.UTF_8)
        try {
            while (chatService.sessionExists(sessionId)) {
                val events = chatService.awaitEvents(sessionId, cursor, keepAliveMs)
                if (events.isEmpty()) {
                    out.write(": keepalive\n\n")
                } else {
                    for (event in events) {
                        out.write("id: ${event.id}\nevent: ${event.type}\ndata: ${event.data}\n\n")
                        cursor = event.id
                    }
                }
                out.flush()
            }
        } catch (_: IOException) {
            // The client disconnected. Reconnecting with Last-Event-ID replays what it missed.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            runCatching { out.close() }
        }
    }

    private fun cancelChatTurn(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        if (!chatService.sessionExists(sessionId)) {
            sendChatSessionNotFound(exchange)
            return
        }
        val turnId = chatService.cancel(sessionId)
        sendJson(
            exchange,
            200,
            JSONObject().put("ok", true).put("cancelled", turnId != null).put("turnId", turnId ?: JSONObject.NULL),
        )
    }

    /** `POST .../confirm {turnId, accept}`: answers the `confirmation_required` of a coding job. */
    private fun confirmChatTurn(
        exchange: HttpExchange,
        sessionId: String,
    ) {
        if (!chatService.sessionExists(sessionId)) {
            sendChatSessionNotFound(exchange)
            return
        }
        val body = readBoundedJson(exchange, MAX_CHAT_BODY_BYTES) ?: return
        val turnId = (body.opt("turnId") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return badToolRequest(exchange, "turnId zorunlu")
        val accept = body.opt("accept") as? Boolean ?: return badToolRequest(exchange, "accept boolean olmalı")
        when (chatService.confirm(sessionId, turnId, accept)) {
            ChatConfirmOutcome.OK -> sendJson(exchange, 200, JSONObject().put("ok", true).put("turnId", turnId).put("accept", accept))
            ChatConfirmOutcome.NO_PENDING ->
                sendJson(exchange, 409, JSONObject().put("ok", false).put("error", "no_pending_confirmation").put("turnId", turnId))
            ChatConfirmOutcome.NOT_FOUND -> sendChatSessionNotFound(exchange)
        }
    }

    private fun sendChatSessionNotFound(exchange: HttpExchange) {
        sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "session_not_found"))
    }

    /** Like [readBoundedJson], but an empty body counts as `{}`. Returns null after sending an error response. */
    private fun readOptionalJson(
        exchange: HttpExchange,
        maxBytes: Int,
    ): JSONObject? {
        val contentLength = exchange.requestHeaders.getFirst("Content-Length")?.toLongOrNull()
        if (contentLength != null && contentLength > maxBytes) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "İstek gövdesi çok büyük"))
            return null
        }
        val bytes = exchange.requestBody.use { it.readNBytes(maxBytes + 1) }
        if (bytes.size > maxBytes) {
            sendJson(exchange, 413, JSONObject().put("ok", false).put("error", "İstek gövdesi çok büyük"))
            return null
        }
        if (bytes.isEmpty() || bytes.toString(Charsets.UTF_8).isBlank()) return JSONObject()
        val parsed = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
        if (parsed == null) sendJson(exchange, 400, JSONObject().put("ok", false).put("error", "Geçersiz JSON gövdesi"))
        return parsed
    }

    private fun sendJson(
        exchange: HttpExchange,
        code: Int,
        obj: JSONObject,
    ) {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun sendPicture(
        exchange: HttpExchange,
        jobId: String,
        number: Int,
    ) {
        val bytes = registry.pictures?.read(jobId, number)
        if (bytes == null) {
            sendJson(exchange, 404, JSONObject().put("ok", false).put("error", "Görsel bulunamadı"))
            return
        }
        exchange.responseHeaders.add("Content-Type", PictureFile.typeOf(bytes) ?: "application/octet-stream")
        exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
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

        /** Loopback only: the public side is Caddy (TLS) in front of it. */
        const val DEFAULT_HOST = "127.0.0.1"

        /** Shortest accepted SANDBOX_TOKEN (32 random bytes hex-encode to 64 characters). */
        const val MIN_TOKEN_CHARS = 32
        const val MAX_HTTP_THREADS = 96

        /** Room for ten pictures of the size the phone makes them. */
        const val MAX_JOB_BODY_BYTES = 12 * 1024 * 1024
        private const val RESTART_INTERRUPTION_REASON = "runner restarted; resubmit the job"
        private const val MAX_TOOL_BODY_BYTES = 32 * 1024
        /**
         * Scope a route needs. READ: GET on the status, list and stream routes. JOBS: READ plus creating, controlling and
         * messaging jobs. ADMIN: everything else, including shells, verify, security gate, merge, release, deploy,
         * autopilot, gardener, benchmarks and chat. Unknown routes default to ADMIN.
         */
        internal fun requiredScope(method: String, rawPath: String): TokenScope {
            val path = rawPath.trimEnd('/')
            if (method == "GET") {
                if (path in READ_GET_PATHS) return TokenScope.READ
                if (DETAIL_PATH.matches(path) || EVENTS_PATH.matches(path) || REPORT_PATH.matches(path) ||
                    PICTURE_PATH.matches(path) || ROOM_MESSAGES_PATH.matches(path) || FILM_PATH.matches(path)
                ) {
                    return TokenScope.READ
                }
                return TokenScope.ADMIN
            }
            if (method == "POST") {
                if (path in JOB_POST_PATHS) return TokenScope.JOBS
                if (CONTROL_PATH.matches(path) || MESSAGES_PATH.matches(path) || RESUME_PATH.matches(path) || CLIPS_PATH.matches(path)) return TokenScope.JOBS
            }
            return TokenScope.ADMIN
        }

        private val READ_GET_PATHS =
            setOf(
                "/health",
                "/v2/health",
                "/v2/jobs",
                "/v2/jobs/health",
                "/v2/jobs/ci-parity",
                "/v2/rooms/status",
                "/v2/queue",
                "/v2/films",
            )
        private const val MAX_ABILITIES_BYTES = 8 * 1024 * 1024
        private const val MAX_COLAB_BYTES = 8 * 1024
        private val JOB_POST_PATHS = setOf("/v2/jobs", "/v2/jobs/go-back", "/v2/jobs/warm")
        private val EVENTS_PATH = Regex("^/v2/jobs/([^/]+)/events$")
        private val CONTROL_PATH = Regex("^/v2/jobs/([^/]+)/control$")
        /** Asks the event stream for `live` events, which carry what the model is writing right now. */
        private const val LIVE_HEADER = "X-Tessera-Live"
        private val MESSAGES_PATH = Regex("^/v2/jobs/([^/]+)/messages$")
        private val PICTURE_PATH = Regex("^/v2/jobs/([^/]+)/pictures/(\\d{1,3})$")
        private val CLIPS_PATH = Regex("^/v2/films/([^/]+)/clips$")
        private val FILM_PATH = Regex("^/v2/films/([^/]+)/([^/]+)$")
        private val REPORT_PATH = Regex("^/v2/jobs/([^/]+)/report$")
        private val RESUME_PATH = Regex("^/v2/jobs/([^/]+)/resume$")
        private val DETAIL_PATH = Regex("^/v2/jobs/([^/]+)$")
        private val ROOM_MESSAGES_PATH = Regex("^/v2/rooms/([^/]+)/messages$")
        private val ROOM_EVENTS_PATH = Regex("^/v2/rooms/([^/]+)/events$")
        private val CHAT_SESSION_PATH = Regex("^/v2/chat/sessions/([^/]+)(?:/(messages|events|cancel|confirm))?$")
        const val MAX_CHAT_BODY_BYTES = 128 * 1024
        const val MAX_CHAT_TEXT_CHARS = 16_000
        const val MAX_CLIENT_MESSAGE_ID_CHARS = 128
        const val MAX_MODEL_PROFILE_CHARS = 64

        /** Three documents of the size the phone attaches, and what the user says about them. */
        const val MAX_USER_MESSAGE_CHARS = 200_000
    }
}
