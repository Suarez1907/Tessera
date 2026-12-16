package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Opt-in Safe Auto-Merge + Automated GitHub Release (Part 1, `:vps-runner`):
 * Swarm mirror prune guard, [VpsJobSpec] allowAutoMerge/readOnly/waitForCi kuralları,
 * squash merge, release tag hesabı, release yayınlama, HTTP uçları ve Wheel 5-kapı akışı.
 */
class VpsAutoMergeAndReleaseTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var github: MockWebServer
    private lateinit var llm: MockWebServer
    private var httpServer: VpsHttpServer? = null
    private val client =
        OkHttpClient
            .Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    private val fakeToken = "ghp_" + "synthetic-test-token-1234567890"

    @Before
    fun setUp() {
        github = MockWebServer()
        github.start()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse().setResponseCode(200).setBody(chatCompletion("""{"summary":"ok","done":true,"actions":[]}"""))
            }
        llm.start()
    }

    @After
    fun tearDown() {
        httpServer?.stop()
        httpServer = null
        github.shutdown()
        llm.shutdown()
    }

    private fun chatCompletion(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .toString()

    private fun specJson(extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/vps-automerge-test")
            .put("prompt", "görev")
            .apply(extra)

    private fun toolsAt(root: File): VpsLocalTools =
        VpsLocalTools(
            root = root,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )

    // ------------------------------------------------------------------ 0) mirror prune guard

    @Test
    fun prepareSubWorktreeDoesNotFetchPruneWhenMirrorExists() {
        val parent = tmp.newFolder("swarm-parent")
        val root = File(parent, "job-root").apply { mkdirs() }
        // mirrorName("Suarez1907/Tessera") = "Suarez1907-Tessera-mirror.git"
        val mirror = File(parent, "Suarez1907-Tessera-mirror.git").apply { mkdirs() }
        val log = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    log += args
                    VpsLocalTools.CommandResult(0, "")
                },
                envProvider = { null },
            )
        val subDir = File(parent, "sub-worktree")
        tools.prepareSubWorktree("Suarez1907/Tessera", "main", "", "feat/vps-sub-1", subDir)
        assertTrue("mirror var: $mirror", mirror.exists())
        assertFalse(
            "fetch --prune çalışmamalı: $log",
            log.any { it.contains("fetch") && it.contains("--prune") },
        )
        assertFalse(
            "MIRROR_FETCH_REFSPECS kullanılmamalı: $log",
            log.any { args -> args.any { it.contains("refs/heads/*") } },
        )
        assertFalse("clone çalışmamalı: $log", log.any { it.contains("clone") })
        // Yalnızca oluşturulan alt dal silinir.
        assertTrue(
            "update-ref -d yalnızca hedef dal için: $log",
            log.any {
                it.contains("update-ref") && it.contains("-d") && it.contains("refs/heads/feat/vps-sub-1")
            },
        )
        assertFalse(
            "kardeş/entegrasyon dalları silinmemeli: $log",
            log.any {
                it.contains("update-ref") && it.any { ref -> ref.contains("feat/vps-") && !ref.contains("feat/vps-sub-1") }
            },
        )
        assertTrue(
            "worktree add -b çalışmalı: $log",
            log.any { it.contains("worktree") && it.contains("add") && it.contains("-b") },
        )
    }

    // ------------------------------------------------------------------ 1) VpsJobSpec kuralları

    @Test
    fun allowAutoMergeDefaultsOffAndBlockMainAlwaysTrue() {
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-1", envProvider = { null })
        assertFalse(spec.allowAutoMerge)
        assertFalse(spec.effectiveAllowAutoMerge())
        assertFalse(spec.autoRelease)
        assertEquals("", spec.releaseTag)
        assertTrue(spec.blockMain)
    }

    @Test
    fun allowAutoMergeParsedAndForcesWaitForCi() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("allowAutoMerge", true)
                    put("autoRelease", true)
                    put("releaseTag", "v2.0.0")
                    put("waitForCi", false)
                },
                jobId = "job-2",
                envProvider = { null },
            )
        assertTrue(spec.allowAutoMerge)
        assertTrue(spec.effectiveAllowAutoMerge())
        assertTrue(spec.autoRelease)
        assertEquals("v2.0.0", spec.releaseTag)
        assertTrue("effectiveAllowAutoMerge=true iken waitForCi zorunlu true", spec.effectiveWaitForCi())
        assertTrue(spec.blockMain)
    }

    @Test
    fun allowAutoMergeDisabledForReadOnly() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("allowAutoMerge", true)
                    put("readOnly", true)
                },
                jobId = "job-3",
                envProvider = { null },
            )
        assertTrue(spec.allowAutoMerge)
        assertFalse(spec.effectiveAllowAutoMerge())
        assertFalse(spec.effectiveWaitForCi())
        assertTrue(spec.blockMain)
    }

    // ------------------------------------------------------------------ 2) squash merge + release

    @Test
    fun squashMergePullRequestSuccess() =
        runBlocking {
            github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"node_id":"PR_42"}"""))
            github.enqueue(
                MockResponse().setResponseCode(200).setBody("""{"merged":true,"sha":"abc1234merge"}"""),
            )
            val tools = toolsAt(tmp.newFolder("merge-ok"))
            val result =
                tools.squashMergePullRequest("Suarez1907/Tessera", 42, "feat(vps): iş", fakeToken)
            assertTrue(result.merged)
            assertEquals("abc1234merge", result.sha)
            assertEquals(200, result.httpCode)
            assertEquals("GET", github.takeRequest().method)
            val req = github.takeRequest()
            assertEquals("PUT", req.method)
            assertEquals("/repos/Suarez1907/Tessera/pulls/42/merge", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertEquals("squash", body.getString("merge_method"))
            assertEquals("feat(vps): iş", body.getString("commit_title"))
            assertEquals("Bearer $fakeToken", req.getHeader("Authorization"))
        }

    @Test
    fun squashMergePullRequestFailureRedactsToken() =
        runBlocking {
            github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"node_id":"PR_7"}"""))
            github.enqueue(
                MockResponse().setResponseCode(405).setBody("""{"message":"Pull Request is not mergeable $fakeToken"}"""),
            )
            val tools = toolsAt(tmp.newFolder("merge-fail"))
            val result = tools.squashMergePullRequest("Suarez1907/Tessera", 7, "t", fakeToken)
            assertFalse(result.merged)
            assertEquals(405, result.httpCode)
            assertFalse("token sızmamalı: ${result.message}", result.message.contains(fakeToken))
        }

    @Test
    fun computeNextPatchTagCases() {
        assertEquals("v1.4.3", VpsLocalTools.computeNextPatchTag("v1.4.2"))
        assertEquals("v1.4.3", VpsLocalTools.computeNextPatchTag("1.4.2"))
        assertEquals("v0.1.0", VpsLocalTools.computeNextPatchTag(null))
        assertEquals("v0.1.0", VpsLocalTools.computeNextPatchTag(""))
        assertEquals("v0.1.0", VpsLocalTools.computeNextPatchTag("   "))
        assertEquals("v0.1.0", VpsLocalTools.computeNextPatchTag("not-a-tag"))
        assertEquals("v0.0.10", VpsLocalTools.computeNextPatchTag("v0.0.9"))
    }

    @Test
    fun publishGitHubReleaseWithExplicitTag() =
        runBlocking {
            github.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"tag_name":"v2.0.0","html_url":"https://github.com/Suarez1907/Tessera/releases/tag/v2.0.0"}"""),
            )
            val tools = toolsAt(tmp.newFolder("release-ok"))
            val result =
                tools.publishGitHubRelease(
                    repo = "Suarez1907/Tessera",
                    targetBranch = "main",
                    requestedTag = "v2.0.0",
                    releaseName = "Sürüm 2",
                    body = "notlar",
                    githubToken = fakeToken,
                )
            assertTrue(result.published)
            assertEquals("v2.0.0", result.tagName)
            assertTrue(result.htmlUrl.contains("/releases/tag/v2.0.0"))
            assertEquals(201, result.httpCode)
            val req = github.takeRequest()
            assertEquals("POST", req.method)
            assertEquals("/repos/Suarez1907/Tessera/releases", req.path)
            val body = JSONObject(req.body.readUtf8())
            assertEquals("v2.0.0", body.getString("tag_name"))
            assertEquals("main", body.getString("target_commitish"))
            assertTrue(body.getBoolean("generate_release_notes"))
            assertFalse(body.getBoolean("draft"))
        }

    @Test
    fun publishGitHubReleaseComputesNextPatchWhenTagBlank() =
        runBlocking {
            github.enqueue(MockResponse().setResponseCode(200).setBody("""{"tag_name":"v1.4.2"}"""))
            github.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"tag_name":"v1.4.3","html_url":"https://github.com/Suarez1907/Tessera/releases/tag/v1.4.3"}"""),
            )
            val tools = toolsAt(tmp.newFolder("release-auto"))
            val result =
                tools.publishGitHubRelease(
                    repo = "Suarez1907/Tessera",
                    requestedTag = "",
                    githubToken = fakeToken,
                )
            assertTrue(result.published)
            assertEquals("v1.4.3", result.tagName)
            val latestReq = github.takeRequest()
            assertEquals("/repos/Suarez1907/Tessera/releases/latest", latestReq.path)
            val postReq = github.takeRequest()
            assertEquals("v1.4.3", JSONObject(postReq.body.readUtf8()).getString("tag_name"))
        }

    @Test
    fun publishGitHubReleaseDefaultsToV010WhenNoLatest() =
        runBlocking {
            github.enqueue(MockResponse().setResponseCode(404).setBody("""{"message":"Not Found"}"""))
            github.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"tag_name":"v0.1.0","html_url":"https://github.com/Suarez1907/Tessera/releases/tag/v0.1.0"}"""),
            )
            val tools = toolsAt(tmp.newFolder("release-first"))
            val result = tools.publishGitHubRelease(repo = "Suarez1907/Tessera", githubToken = fakeToken)
            assertTrue(result.published)
            assertEquals("v0.1.0", result.tagName)
        }

    // ------------------------------------------------------------------ 4) HTTP uçları

    private fun startHttpServer(): VpsHttpServer {
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    ctx.emit("noop", JSONObject().put("message", "hazır"))
                }
            }
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                engine = engine,
                toolWorkspacesRoot = tmp.newFolder("http-tools"),
                githubApiBase = github.url("/").toString().trimEnd('/'),
            )
        s.start()
        httpServer = s
        return s
    }

    private fun postJson(
        s: VpsHttpServer,
        path: String,
        body: String,
        auth: String? = "Bearer sekret",
    ): Pair<Int, String> {
        val b = Request.Builder().url("http://127.0.0.1:${s.port}$path").post(body.toRequestBody("application/json".toMediaType()))
        if (auth != null) b.header("Authorization", auth)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    @Test
    fun httpMergeEndpointMergesAndRequiresAuth() {
        val s = startHttpServer()
        github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"node_id":"PR_42"}"""))
        github.enqueue(MockResponse().setResponseCode(200).setBody("""{"merged":true,"sha":"deadbeef1"}"""))
        val (code, body) =
            postJson(
                s,
                "/v2/pulls/merge",
                JSONObject()
                    .put("repo", "Suarez1907/Tessera")
                    .put("prNumber", 42)
                    .put("commitTitle", "feat(vps): iş")
                    .put("githubToken", fakeToken)
                    .toString(),
            )
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertTrue(o.getBoolean("merged"))
        assertEquals(42, o.getInt("prNumber"))
        assertEquals("deadbeef1", o.getString("mergeSha"))
        github.takeRequest() // draft/ready preflight
        val req = github.takeRequest()
        assertEquals("/repos/Suarez1907/Tessera/pulls/42/merge", req.path)

        val (noAuthCode, _) =
            postJson(
                s,
                "/v2/pulls/merge",
                JSONObject().put("repo", "Suarez1907/Tessera").put("prNumber", 42).toString(),
                auth = null,
            )
        assertEquals(401, noAuthCode)
    }

    @Test
    fun httpMergeEndpointValidatesInput() {
        val s = startHttpServer()
        val (badRepo, _) =
            postJson(
                s,
                "/v2/pulls/merge",
                JSONObject()
                    .put("repo", "geçersiz")
                    .put("prNumber", 1)
                    .put("githubToken", fakeToken)
                    .toString(),
            )
        assertEquals(422, badRepo)
        val (badPr, _) =
            postJson(
                s,
                "/v2/pulls/merge",
                JSONObject()
                    .put("repo", "Suarez1907/Tessera")
                    .put("prNumber", 0)
                    .put("githubToken", fakeToken)
                    .toString(),
            )
        assertEquals(422, badPr)
    }

    @Test
    fun httpReleaseEndpointPublishesAndRequiresAuth() {
        val s = startHttpServer()
        github.enqueue(
            MockResponse()
                .setResponseCode(201)
                .setBody("""{"tag_name":"v3.0.0","html_url":"https://github.com/Suarez1907/Tessera/releases/tag/v3.0.0"}"""),
        )
        val (code, body) =
            postJson(
                s,
                "/v2/releases/publish",
                JSONObject()
                    .put("repo", "Suarez1907/Tessera")
                    .put("tagName", "v3.0.0")
                    .put("githubToken", fakeToken)
                    .toString(),
            )
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("published"))
        assertEquals("v3.0.0", o.getString("tagName"))
        assertTrue(o.getString("releaseUrl").contains("v3.0.0"))
        val req = github.takeRequest()
        assertEquals("/repos/Suarez1907/Tessera/releases", req.path)
        assertTrue(JSONObject(req.body.readUtf8()).getBoolean("generate_release_notes"))

        val (noAuthCode, _) =
            postJson(
                s,
                "/v2/releases/publish",
                JSONObject().put("repo", "Suarez1907/Tessera").toString(),
                auth = null,
            )
        assertEquals(401, noAuthCode)
    }

    // ------------------------------------------------------------------ 3) Wheel 5-kapı akışı

    private fun binding(
        role: String,
        model: String,
    ): VpsModelBinding =
        VpsModelBinding(
            role = role,
            provider = "test",
            model = model,
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            apiKey = "sk-" + "test-key-123456",
        )

    private fun fakeTools(
        dir: File,
        gitLog: CopyOnWriteArrayList<List<String>>,
    ): VpsLocalTools {
        val runner =
            VpsLocalTools.CommandRunner { args, _ ->
                gitLog += args
                val out =
                    when {
                        args.contains("rev-parse") && args.contains("HEAD") -> "abc1234\n"
                        args.contains("status") -> " M Hello.kt\n"
                        args.contains("diff") && args.contains("--stat") -> " Hello.kt | 2 +-\n"
                        args.contains("--quiet") -> ""
                        else -> ""
                    }
                VpsLocalTools.CommandResult(0, out)
            }
        return VpsLocalTools(
            root = dir,
            commandRunner = runner,
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
            githubApiBase = github.url("/").toString().trimEnd('/'),
            envProvider = { null },
        )
    }

    private fun runWheelJob(
        allowAutoMerge: Boolean,
        ciGreen: Boolean,
        autoRelease: Boolean = false,
    ): Pair<VpsJobRegistry.Job, CopyOnWriteArrayList<List<String>>> =
        runBlocking {
            val workdir = tmp.newFolder("wheel-${System.nanoTime()}").apply { mkdirs() }
            File(workdir, "Hello.kt").writeText("package demo\nfun hello() = \"hi\"\n")
            val gitLog = CopyOnWriteArrayList<List<String>>()
            // GitHub: PR aç (draft=false bekleniyor auto-merge'de) + CI check-runs + merge/release
            github.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"number":9,"html_url":"https://github.com/Suarez1907/Tessera/pull/9","draft":false}"""),
            )
            if (!allowAutoMerge) {
                // Auto-ready preflight happens before CI watch for Draft PR delivery.
                github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"node_id":"PR_9"}"""))
            }
            if (ciGreen) {
                github.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """{"check_runs":[{"id":1,"name":"ci","status":"completed","conclusion":"success"}]}""",
                        ),
                )
            } else {
                github.enqueue(
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(
                            """{"check_runs":[{"id":1,"name":"ci","status":"completed","conclusion":"failure"}]}""",
                        ),
                )
            }
            if (allowAutoMerge) {
                // squashMergePullRequest performs its own Draft preflight before PUT /merge.
                github.enqueue(MockResponse().setResponseCode(200).setBody("""{"draft":false,"node_id":"PR_9"}"""))
            }
            github.enqueue(MockResponse().setResponseCode(200).setBody("""{"merged":true,"sha":"merge-sha-9"}"""))
            github.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"tag_name":"v1.0.0","html_url":"https://github.com/Suarez1907/Tessera/releases/tag/v1.0.0"}"""),
            )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/vps-automerge-wheel",
                    prompt = "Hello.kt doğrula",
                    enableCriticReview = false,
                    bindings = listOf(binding("planner", "m1"), binding("implementer", "m2")),
                    githubToken = fakeToken,
                    apiKey = "sk-" + "fallback-123456",
                    baseUrl = llm.url("/v1").toString().trimEnd('/'),
                    model = "fallback-model",
                    allowAutoMerge = allowAutoMerge,
                    autoRelease = autoRelease,
                    releaseTag = "v1.0.0",
                    maxCiRepairCycles = 0,
                )
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tmp.root,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 4,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir -> fakeTools(dir, gitLog) },
                    ciWatcher =
                        VpsGitHubCiWatcher(
                            githubApiBase = github.url("/").toString().trimEnd('/'),
                            envProvider = { null },
                            sleeper = {},
                            maxWaitMs = 5_000L,
                        ),
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-wheel-${System.nanoTime()}")
            runner.run(VpsJobContext(job, registry))
            job to gitLog
        }

    @Test
    fun wheelAutoMergeMergesOnGreenCi() {
        val (job, _) = runWheelJob(allowAutoMerge = true, ciGreen = true)
        assertEquals("completed", job.status)
        val events = job.events
        val terminal = JSONObject(events.last().data)
        assertTrue(
            "merged=true bekleniyordu: $terminal; autoMerge=" +
                events.filter { it.type == "auto_merge" }.joinToString { it.data },
            terminal.getBoolean("merged"),
        )
        assertEquals("merge-sha-9", terminal.getString("mergeSha"))
        assertEquals(9, terminal.getInt("prNumber"))
        assertTrue(terminal.getBoolean("allowAutoMerge"))
        assertTrue("auto_merge SSE bekleniyordu: ${events.map { it.type }}", events.any { it.type == "auto_merge" })
        val autoMerge = JSONObject(events.first { it.type == "auto_merge" }.data)
        assertTrue(autoMerge.getBoolean("merged"))
        assertEquals(9, autoMerge.getInt("prNumber"))
        // PR draft=false açılmalı (merge edilebilsin diye)
        val prReq = github.takeRequest()
        assertEquals("/repos/Suarez1907/Tessera/pulls", prReq.path)
        assertFalse(JSONObject(prReq.body.readUtf8()).getBoolean("draft"))
    }

    @Test
    fun wheelAutoMergeBlocksOnRedCi() {
        val (job, _) = runWheelJob(allowAutoMerge = true, ciGreen = false)
        assertEquals("completed", job.status)
        val events = job.events
        val terminal = JSONObject(events.last().data)
        assertFalse(terminal.getBoolean("merged"))
        assertTrue(events.any { it.type == "auto_merge" })
        val autoMerge = JSONObject(events.first { it.type == "auto_merge" }.data)
        assertFalse(autoMerge.getBoolean("merged"))
        assertTrue(autoMerge.getString("reason").contains("GREEN"))
        // Merge isteği gitmemeli: PR + check-runs (+ RED detayları) dışında merge PUT'u yok.
        val paths = mutableListOf<String?>()
        while (github.requestCount > 0 && paths.size < 10) {
            val req = github.takeRequest(100, TimeUnit.MILLISECONDS) ?: break
            paths += "${req.method} ${req.path}"
        }
        assertFalse("merge PUT gitmemeli: $paths", paths.any { it?.contains("/merge") == true })
    }

    @Test
    fun wheelAutoMergeDisabledWhenAllowAutoMergeFalse() {
        val (job, _) = runWheelJob(allowAutoMerge = false, ciGreen = true)
        assertEquals("completed", job.status)
        val events = job.events
        val terminal = JSONObject(events.last().data)
        assertFalse(terminal.getBoolean("merged"))
        assertFalse(terminal.getBoolean("allowAutoMerge"))
        assertFalse("auto_merge olmamalı: ${events.map { it.type }}", events.any { it.type == "auto_merge" })
        val prReq = github.takeRequest()
        assertTrue(JSONObject(prReq.body.readUtf8()).getBoolean("draft"))
    }

    @Test
    fun wheelAutoReleasePublishesAfterMerge() {
        val (job, _) = runWheelJob(allowAutoMerge = true, ciGreen = true, autoRelease = true)
        assertEquals("completed", job.status)
        val events = job.events
        val terminal = JSONObject(events.last().data)
        assertTrue(terminal.getBoolean("merged"))
        assertEquals("v1.0.0", terminal.getString("releaseTag"))
        assertTrue(terminal.getString("releaseUrl").contains("v1.0.0"))
        assertTrue(events.any { it.type == "release_published" })
    }
}
