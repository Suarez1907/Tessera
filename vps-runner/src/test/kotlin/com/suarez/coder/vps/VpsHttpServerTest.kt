package com.suarez.coder.vps

import com.suarez.coder.vps.evolution.LessonCategory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * Port 0 üzerinde GERÇEK [VpsHttpServer] ayağa kaldırır ve `/v2/jobs*` sözleşmesini
 * (health, main engeli, auth, Last-Event-ID replay, keepalive, pause/resume/cancel) doğrular.
 */
class VpsHttpServerTest {

    private var server: VpsHttpServer? = null
    private val client = OkHttpClient.Builder()
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    @After
    fun tearDown() {
        server?.stop()
        server = null
    }

    private fun start(engine: VpsJobEngine, token: String = "sekret", keepAliveMs: Long = 100L): VpsHttpServer {
        val s = VpsHttpServer(requestedPort = 0, host = "127.0.0.1", token = token, toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(), engine = engine, keepAliveMs = keepAliveMs)
        s.start()
        server = s
        return s
    }

    private fun url(s: VpsHttpServer, path: String) = "http://127.0.0.1:${s.port}$path"

    private fun get(s: VpsHttpServer, path: String, auth: String? = "Bearer sekret", lastEventId: String? = null): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path))
        if (auth != null) b.header("Authorization", auth)
        if (lastEventId != null) b.header("Last-Event-ID", lastEventId)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun post(s: VpsHttpServer, path: String, body: String, auth: String? = "Bearer sekret"): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path))
            .post(body.toRequestBody("application/json".toMediaType()))
        if (auth != null) b.header("Authorization", auth)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun jobBody(baseBranch: String = "ccr-cb1cf617-73w6ci"): String = JSONObject()
        .put("repo", "Suarez1907/coder")
        .put("baseBranch", baseBranch)
        .put("prompt", "test işi")
        .put("modelBindings", org.json.JSONArray())
        .put("redLines", JSONObject().put("allowAutoMerge", false).put("blockMain", true))
        .toString()

    private fun awaitTerminal(s: VpsHttpServer, jobId: String, timeoutMs: Long = 8_000L) {
        val job = s.registry.jobs[jobId]!!
        val t0 = System.currentTimeMillis()
        while (!job.terminal && System.currentTimeMillis() - t0 < timeoutMs) Thread.sleep(20)
        assertTrue("İş zamanında sonlanmadı", job.terminal)
    }

    private val idleEngine = object : VpsJobEngine {
        override suspend fun run(ctx: VpsJobContext) {
            ctx.emit("noop", JSONObject().put("message", "hazır"))
        }
    }

    @Test
    fun aChatGoesBackOnARouteOfItsOwn() {
        val specs = CopyOnWriteArrayList<VpsJobSpec>()
        val s =
            start(
                object : VpsJobEngine {
                    override suspend fun run(ctx: VpsJobContext) {
                        specs += ctx.spec
                    }
                },
            )
        val chat = """{"id":"c1","message":"","history":[{"role":"user","text":"hi"}],"wentBack":{"at":1}}"""
        val (code, response) = post(s, "/v2/jobs/go-back", JSONObject(jobBody("main")).put("newBranch", "feat/back").put("conversation", JSONObject(chat)).toString())
        assertEquals(response, 200, code)
        awaitTerminal(s, JSONObject(response).getString("jobId"))
        assertTrue(specs.single().conversation!!.goesBackOnly)

        assertEquals("there is no chat to go back in", 400, post(s, "/v2/jobs/go-back", jobBody("main")).first)
        assertEquals(1, specs.size)
    }

    @Test
    fun terminal_failure_is_available_to_the_next_job_at_start() {
        val root = java.nio.file.Files.createTempDirectory("vps-lessons-").toFile()
        val received = CopyOnWriteArrayList<LessonCategory>()
        val started = CountDownLatch(1)
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    if (ctx.spec.prompt == "first") throw IllegalStateException("tests failed")
                    received.addAll(ctx.lessons.map { it.category })
                    started.countDown()
                }
            }
        val s = VpsHttpServer(requestedPort = 0, host = "127.0.0.1", token = "sekret", engine = engine, toolWorkspacesRoot = root)
        s.start()
        server = s
        try {
            val first = JSONObject(jobBody("main")).put("newBranch", "feat/first").put("prompt", "first")
            val (code, response) = post(s, "/v2/jobs", first.toString())
            assertEquals(200, code)
            val firstId = JSONObject(response).getString("jobId")
            awaitTerminal(s, firstId)
            runBlocking { s.registry.jobs[firstId]!!.coroutine?.join() }
            val second = JSONObject(jobBody("main")).put("newBranch", "feat/second").put("prompt", "second")
            assertEquals(200, post(s, "/v2/jobs", second.toString()).first)
            assertTrue(started.await(8, TimeUnit.SECONDS))
            assertTrue(received.contains(LessonCategory.TEST_FAILURE))
        } finally {
            s.stop()
            server = null
            root.deleteRecursively()
        }
    }

    private fun startWithToolFactory(factory: (String, String, File) -> VpsLocalTools): VpsHttpServer {
        val s = VpsHttpServer(
            requestedPort = 0,
            host = "127.0.0.1",
            token = "sekret",
            engine = idleEngine,
            toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-http-tools-").toFile(),
            toolWorktreeFactory = factory,
        )
        s.start()
        server = s
        return s
    }

    private fun toolBody(repo: String = "Suarez1907/coder", branch: String = "feat/tool-test"): JSONObject =
        JSONObject().put("repo", repo).put("branch", branch)

    @Test
    fun health_ve_bearer_auth() {
        val s = start(idleEngine)
        val (noAuthCode, _) = get(s, "/v2/jobs/health", auth = null)
        assertEquals(401, noAuthCode)
        val (wrongCode, _) = get(s, "/v2/jobs/health", auth = "Bearer yanlis")
        assertEquals(401, wrongCode)
        val (code, body) = get(s, "/v2/jobs/health")
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertEquals("vps_persistent", o.getString("mode"))
        assertEquals("kotlin_core", o.getString("engine"))
        assertEquals(4, o.getInt("version"))
        assertEquals(0, o.getInt("activeJobs"))
        assertTrue(o.has("installedTools"))
        assertTrue(o.getJSONArray("installedTools").length() >= 0)
    }

    @Test
    fun health_includes_non_empty_commit_sha() {
        val s = start(idleEngine)
        val (code, body) = get(s, "/v2/health")
        assertEquals(200, code)
        val sha = JSONObject(body).getString("commitSha")
        assertTrue("commitSha must be non-empty: '$sha'", sha.isNotBlank())
        assertTrue("commitSha must be a 7-12 char hex SHA or 'unknown': '$sha'", sha == "unknown" || sha.matches(Regex("[0-9a-f]{7,12}")))
    }

    @Test
    fun main_dali_engellenir() {
        val s = start(idleEngine)
        // baseBranch=main serbest: main'den feat/vps-* dalına Draft PR açılabilir.
        val (baseCode, baseBody) = post(
            s, "/v2/jobs",
            JSONObject(jobBody(baseBranch = "main")).put("newBranch", "feat/vps-test").toString(),
        )
        assertEquals(200, baseCode)
        assertEquals("feat/vps-test", JSONObject(baseBody).getString("branch"))
        // newBranch=main/master hâlâ engellenir.
        val (code2, _) = post(s, "/v2/jobs", JSONObject(jobBody()).put("newBranch", "main").toString())
        assertEquals(400, code2)
        val (code3, _) = post(s, "/v2/jobs", JSONObject(jobBody()).put("newBranch", "master").toString())
        assertEquals(400, code3)
        assertEquals(1, s.registry.jobs.size)
    }

    @Test
    fun last_event_id_ile_sse_tekrar_oynatma() {
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("progress", JSONObject().put("message", "adım-1"))
                ctx.emit("progress", JSONObject().put("message", "adım-2"))
                ctx.complete("completed", JSONObject().put("summary", "bitti"))
            }
        }
        val s = start(engine)
        val (code, body) = post(s, "/v2/jobs", jobBody())
        assertEquals(200, code)
        val jobId = JSONObject(body).getString("jobId")
        awaitTerminal(s, jobId)

        // Tüm akış: id'ler artan, terminal olay akışı kapatır.
        val (fullCode, full) = get(s, "/v2/jobs/$jobId/events")
        assertEquals(200, fullCode)
        assertTrue(full.contains("id: 1\n"))
        assertTrue(full.contains("event: completed"))
        assertTrue(full.contains("\"terminal\":true"))

        // Last-Event-ID: 2 → yalnızca 3+ olaylar tekrar oynatılır.
        val (replayCode, replay) = get(s, "/v2/jobs/$jobId/events", lastEventId = "2")
        assertEquals(200, replayCode)
        assertFalse(replay.contains("id: 1\n"))
        assertFalse(replay.contains("id: 2\n"))
        assertTrue(replay.contains("id: 3\n"))
        assertTrue(replay.contains("event: completed"))

        val (missing, _) = get(s, "/v2/jobs/yok/events")
        assertEquals(404, missing)
    }

    @Test
    fun keepalive_yorumu_gonderilir() {
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                delay(450)
                ctx.complete("completed", JSONObject().put("summary", "yavaş iş"))
            }
        }
        val s = start(engine, keepAliveMs = 100L)
        val (_, body) = post(s, "/v2/jobs", jobBody())
        val jobId = JSONObject(body).getString("jobId")
        val (code, stream) = get(s, "/v2/jobs/$jobId/events")
        assertEquals(200, code)
        assertTrue("keepalive bekleniyordu:\n$stream", stream.contains(": keepalive"))
        assertTrue(stream.contains("event: completed"))
    }

    @Test
    fun theReplyIsShownWhileItGrowsToClientsThatAskForIt() {
        val watched = CountDownLatch(1)
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("progress", JSONObject().put("message", "adım-1"))
                watched.await(5, TimeUnit.SECONDS)
                val reply = com.suarez.coder.vps.llm.OpenAiStreamAccumulator()
                ctx.live.begin()
                for (word in listOf("Mer", "haba")) {
                    delay(150)
                    reply.add(JSONObject("""{"choices":[{"delta":{"content":"$word"}}]}"""))
                    ctx.live.update(reply)
                }
                delay(150)
                ctx.complete("completed", JSONObject().put("summary", "bitti"))
            }
        }
        val s = start(engine)
        val jobId = JSONObject(post(s, "/v2/jobs", jobBody()).second).getString("jobId")
        val answers =
            listOf("1", "0").map {
                client.newCall(Request.Builder().url(url(s, "/v2/jobs/$jobId/events")).header("Authorization", "Bearer sekret").header("X-Tessera-Live", it).build()).execute()
            }
        watched.countDown()
        val (live, plain) = answers.map { answer -> answer.use { it.body!!.string() } }

        val pieces = Regex("event: live\ndata: (.*)\n").findAll(live).map { JSONObject(it.groupValues[1]) }.toList()
        val text = pieces.fold("") { shown, piece -> shown.take(piece.getInt("offset")) + piece.getString("text") }
        assertEquals(live, "Merhaba", text)
        assertEquals(listOf(0, 0, 3), pieces.map { it.getInt("offset") })
        assertTrue(live, live.trimEnd().lines().last().contains("bitti"))
        assertFalse(plain, plain.contains("event: live"))
        assertTrue(plain, plain.contains("event: completed"))
        assertFalse("a live piece is no stored event", get(s, "/v2/jobs/$jobId/events").second.contains("Merhaba"))
    }

    @Test
    fun pause_resume_cancel_kontrolu() {
        val ticks = AtomicInteger(0)
        val engine = object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                while (true) {
                    ctx.checkpoint()
                    ticks.incrementAndGet()
                    delay(20)
                }
            }
        }
        val s = start(engine)
        val (_, body) = post(s, "/v2/jobs", jobBody())
        val jobId = JSONObject(body).getString("jobId")
        Thread.sleep(150)
        assertTrue(ticks.get() > 0)

        // pause → sayaç durur
        val (pauseCode, pauseBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"pause"}""")
        assertEquals(200, pauseCode)
        assertEquals("paused", JSONObject(pauseBody).getString("status"))
        Thread.sleep(120)
        val frozen = ticks.get()
        Thread.sleep(150)
        assertEquals("pause sırasında ilerleme olmamalı", frozen, ticks.get())

        // resume → sayaç yeniden artar
        val (resumeCode, resumeBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"resume"}""")
        assertEquals(200, resumeCode)
        assertEquals("running", JSONObject(resumeBody).getString("status"))
        Thread.sleep(150)
        assertTrue(ticks.get() > frozen)

        // cancel → terminal cancelled olayı SSE'den okunur
        val (cancelCode, cancelBody) = post(s, "/v2/jobs/$jobId/control", """{"action":"cancel"}""")
        assertEquals(200, cancelCode)
        assertEquals("cancelled", JSONObject(cancelBody).getString("status"))
        awaitTerminal(s, jobId)
        val (_, stream) = get(s, "/v2/jobs/$jobId/events")
        assertTrue(stream.contains("event: cancelled"))

        // Bilinmeyen komut / iş
        val (badAction, _) = post(s, "/v2/jobs/$jobId/control", """{"action":"uç"}""")
        assertEquals(400, badAction)
        val (badJob, _) = post(s, "/v2/jobs/yok/control", """{"action":"pause"}""")
        assertEquals(404, badJob)
    }

    @Test
    fun token_bos_ise_sunucu_kapali_kalir() {
        val s = start(idleEngine, token = "")
        assertEquals(401, get(s, "/v2/jobs/health", auth = null).first)
        assertEquals(401, get(s, "/v2/jobs/health", auth = "Bearer ").first)
        assertEquals(401, post(s, "/v2/pulls/merge", "{}", auth = null).first)
    }

    @Test
    fun tool_shell_requires_auth_and_reuses_blocklist_redaction_and_output_cap() {
        val secret = "ghp_" + "VpsTool" + "SecretValue123"
        val s = startWithToolFactory { _, _, root ->
            VpsLocalTools(
                root = root,
                envProvider = { key -> if (key == "GITHUB_TOKEN") secret else null },
                shellRunner = { _, _, _ -> VpsLocalTools.CommandResult(0, secret + "x".repeat(40_000)) },
                toolLookup = { false },
            )
        }
        val shellPath = "/v2/jobs/tools/shell"
        val blockedBody = toolBody().put("command", "sudo whoami").put("timeoutSec", 10).toString()
        val (unauthorized, _) = post(s, shellPath, blockedBody, auth = null)
        assertEquals(401, unauthorized)

        val (blockedCode, blockedRaw) = post(s, shellPath, blockedBody)
        assertEquals(200, blockedCode)
        val blocked = JSONObject(blockedRaw)
        assertEquals(126, blocked.getInt("exitCode"))
        assertTrue(blocked.getString("output").contains("ENGELLENDİ"))

        val outputBody = toolBody().put("command", "printf output").put("timeoutSec", 60).toString()
        val (code, raw) = post(s, shellPath, outputBody)
        assertEquals(200, code)
        val output = JSONObject(raw).getString("output")
        assertFalse(output.contains(secret))
        assertTrue(output.contains("***REDACTED***"))
        assertTrue(output.length <= VpsLocalTools.OUTPUT_CAP + 128)
    }

    @Test
    fun tool_endpoints_refuse_shell_on_main_master_and_bound_body_size() {
        val createdBranches = mutableListOf<String>()
        val s = startWithToolFactory { _, branch, root ->
            createdBranches += branch
            VpsLocalTools(root, toolLookup = { false })
        }
        for (branch in listOf("main", "master")) {
            val body = toolBody(branch = branch).put("command", "touch marker").put("timeoutSec", 5).toString()
            val (code, raw) = post(s, "/v2/jobs/tools/shell", body)
            assertEquals(403, code)
            assertTrue(JSONObject(raw).getString("error").contains("main/master"))
        }
        assertTrue(createdBranches.isEmpty())

        val invalidRepo = toolBody(repo = "../outside", branch = "feat/test")
            .put("command", "echo hi").put("timeoutSec", 5).toString()
        assertEquals(400, post(s, "/v2/jobs/tools/shell", invalidRepo).first)
        val invalidBranch = toolBody(branch = "feat/../main")
            .put("command", "echo hi").put("timeoutSec", 5).toString()
        assertEquals(400, post(s, "/v2/jobs/tools/shell", invalidBranch).first)
        assertTrue(createdBranches.isEmpty())

        val huge = toolBody().put("command", "x".repeat(40_000)).put("timeoutSec", 1).toString()
        val (code, raw) = post(s, "/v2/jobs/tools/shell", huge)
        assertEquals(413, code)
        assertTrue(JSONObject(raw).getString("error").contains("çok büyük"))
        assertTrue(createdBranches.isEmpty())
    }

    @Test
    fun tool_routes_still_require_auth_when_legacy_token_is_empty() {
        val s = start(idleEngine, token = "")
        val body = toolBody().put("command", "echo hi").put("timeoutSec", 1).toString()
        val (code, _) = post(s, "/v2/jobs/tools/shell", body, auth = null)
        assertEquals(401, code)
    }

    @Test
    fun verify_ui_and_security_gate_endpoints_return_structured_results() {
        val s = startWithToolFactory { _, _, root ->
            VpsLocalTools(
                root = root,
                commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                toolLookup = { false },
            )
        }
        val verify = toolBody().put("target", "http://127.0.0.1:8080/").put("captureOcr", true).toString()
        val (verifyCode, verifyRaw) = post(s, "/v2/jobs/tools/verify-web-ui", verify)
        assertEquals(200, verifyCode)
        val verifyResult = JSONObject(verifyRaw)
        assertEquals("unavailable", verifyResult.getString("status"))
        assertTrue(verifyResult.getString("report").contains("Playwright"))

        val (gateCode, gateRaw) = post(s, "/v2/jobs/tools/security-gate", toolBody().toString())
        assertEquals(200, gateCode)
        val gate = JSONObject(gateRaw)
        assertFalse(gate.getBoolean("blocked"))
        assertTrue(gate.getJSONArray("findings").length() >= 3)
        val tools = (0 until gate.getJSONArray("findings").length()).map {
            gate.getJSONArray("findings").getJSONObject(it).getString("tool")
        }
        assertTrue(tools.containsAll(listOf("gitleaks", "actionlint", "ktlint")))
    }

    @Test
    fun failed_tool_worktree_setup_cleans_temporary_directory() {
        val workspaces = java.nio.file.Files.createTempDirectory("vps-http-tool-cleanup-").toFile()
        val s = VpsHttpServer(
            requestedPort = 0,
            host = "127.0.0.1",
            token = "sekret",
            engine = idleEngine,
            toolWorkspacesRoot = workspaces,
            toolWorktreeFactory = { _, _, _ -> throw IllegalStateException("simulated setup failure") },
        )
        s.start()
        server = s
        try {
            val (code, _) = post(
                s,
                "/v2/jobs/tools/security-gate",
                toolBody().put("baseBranch", "main").toString(),
            )
            assertEquals(400, code)
            assertTrue(workspaces.listFiles().orEmpty().none { it.name.startsWith("tool-") })
        } finally {
            workspaces.deleteRecursively()
        }
    }

    @Test
    fun security_gate_http_scans_committed_changes_against_main() {
        val calls = CopyOnWriteArrayList<List<String>>()
        val s = startWithToolFactory { _, _, root ->
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    calls += args
                    when {
                        args.take(4) == listOf("git", "diff", "--name-only", "main...HEAD") ->
                            VpsLocalTools.CommandResult(0, "src/Committed.kt\n.github/workflows/ci.yml\n")
                        args.take(3) == listOf("git", "diff", "main...HEAD") ->
                            VpsLocalTools.CommandResult(0, "committed Kotlin and workflow diff")
                        args.firstOrNull() == "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
                envProvider = { null },
                toolLookup = { it in setOf("gitleaks", "actionlint", "ktlint") },
            )
        }

        val (code, raw) = post(s, "/v2/jobs/tools/security-gate", toolBody().toString())

        assertEquals(200, code)
        assertFalse(JSONObject(raw).getBoolean("blocked"))
        assertTrue(calls.any { it.take(4) == listOf("git", "diff", "--name-only", "main...HEAD") })
        assertTrue(calls.any { it.firstOrNull() == "actionlint" && it.contains(".github/workflows/ci.yml") })
        assertTrue(calls.any { it.firstOrNull() == "ktlint" && it.contains("src/Committed.kt") })
    }

    // ---- GET /v2/jobs (iş listesi) ----

    private fun createAndWait(
        s: VpsHttpServer,
        body: String = jobBody(),
    ): String {
        val (code, raw) = post(s, "/v2/jobs", body)
        assertEquals(200, code)
        val jobId = JSONObject(raw).getString("jobId")
        awaitTerminal(s, jobId)
        return jobId
    }

    @Test
    fun jobs_listesi_auth_gerekli() {
        val s = start(idleEngine)
        val (noAuthCode, noAuthBody) = get(s, "/v2/jobs", auth = null)
        assertEquals(401, noAuthCode)
        assertFalse("401 gövdesi iş listesi sızdırmamalı", noAuthBody.contains("\"jobs\""))
        val (wrongCode, _) = get(s, "/v2/jobs", auth = "Bearer yanlis")
        assertEquals(401, wrongCode)

        val (code, body) = get(s, "/v2/jobs")
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertEquals(0, o.getJSONArray("jobs").length())
    }

    @Test
    fun jobs_listesi_yeniden_eskiye_sirali_ve_tam_alanli() {
        val s = start(idleEngine)
        val ids =
            (1..3).map { i ->
                val id = createAndWait(s, JSONObject(jobBody()).put("prompt", "iş $i").toString())
                // createdAtMs ayrışsın: aynı milisaniyede bile deterministik tie-break jobId desc.
                Thread.sleep(15)
                id
            }

        val (code, body) = get(s, "/v2/jobs")
        assertEquals(200, code)
        val jobs = JSONObject(body).getJSONArray("jobs")
        assertEquals(3, jobs.length())
        assertEquals(ids.reversed(), (0 until jobs.length()).map { jobs.getJSONObject(it).getString("jobId") })

        val first = jobs.getJSONObject(0)
        listOf(
            "jobId",
            "repo",
            "baseBranch",
            "newBranch",
            "status",
            "terminal",
            "createdAtMs",
            "startedAtMs",
            "finishedAtMs",
            "promptPreview",
        ).forEach { field -> assertTrue("Alan eksik: $field", first.has(field)) }
        assertEquals("Suarez1907/coder", first.getString("repo"))
        assertEquals("completed", first.getString("status"))
        assertTrue(first.getBoolean("terminal"))
        assertTrue(first.getLong("finishedAtMs") >= first.getLong("startedAtMs"))
        assertTrue(first.getLong("startedAtMs") >= first.getLong("createdAtMs"))
        assertEquals("iş 3", first.getString("promptPreview"))

        var prev = Long.MAX_VALUE
        for (i in 0 until jobs.length()) {
            val createdAt = jobs.getJSONObject(i).getLong("createdAtMs")
            assertTrue("newest-first sıralama bozuldu", createdAt <= prev)
            prev = createdAt
        }
    }

    @Test
    fun jobs_limit_clamp_ve_gecersiz_limit() {
        val s = start(idleEngine)
        repeat(3) { createAndWait(s) }

        assertEquals(2, JSONObject(get(s, "/v2/jobs?limit=2").second).getJSONArray("jobs").length())
        // limit > 50 → 50'ye clamp'lenir (elde 3 iş var; hepsi döner, hata yok).
        val capped = JSONObject(get(s, "/v2/jobs?limit=999").second).getJSONArray("jobs")
        assertEquals(3, capped.length())
        assertTrue(capped.length() <= 50)
        // limit < 1 → varsayılan (20): mevcut 3 işin tamamı döner.
        assertEquals(3, JSONObject(get(s, "/v2/jobs?limit=0").second).getJSONArray("jobs").length())
        // Sayı olmayan limit → 400.
        assertEquals(400, get(s, "/v2/jobs?limit=abc").first)
    }

    @Test
    fun jobs_promptPreview_sirlari_maskeler_ve_160_karakteri_asmaz() {
        val s = start(idleEngine)
        // Sentetik işaretleyici çalışma zamanında kurulur; diff'te sır-benzeri literal bırakılmaz.
        val sahteHexDeger = "abcdef0123456789".repeat(2)
        val promptMetni = "Deploy et: Bearer $sahteHexDeger " + "uzun bir prompt ".repeat(30)
        createAndWait(s, JSONObject(jobBody()).put("prompt", promptMetni).toString())

        val (code, body) = get(s, "/v2/jobs")
        assertEquals(200, code)
        val preview = JSONObject(body).getJSONArray("jobs").getJSONObject(0).getString("promptPreview")
        assertTrue("Önizleme 160 karakteri aşamaz: ${preview.length}", preview.length <= 160)
        assertFalse("Bearer token'ı sızdı", preview.contains(sahteHexDeger))
        assertTrue("Prompt'un başlangıcı görünür olmalı", preview.startsWith("Deploy et:"))
    }

    @Test
    fun registry_snapshot_spec_tokenini_promptPreview_icinde_maskeler() {
        val registry = VpsJobRegistry()
        val sahteDeger = "TEST-SENKRETIK-" + "1234567890"
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/coder",
                baseBranch = "main",
                newBranch = "feat/vps-preview",
                prompt = "Deploy için $sahteDeger değerini kullan.",
                githubToken = sahteDeger,
            )
        registry.create(spec, "job-preview1")
        val preview = registry.snapshot(10).single().promptPreview
        assertFalse("spec.githubToken önizlemede sızdı", preview.contains(sahteDeger))
        assertTrue("Token maskelenmeli", preview.contains("REDACTED"))
    }

    // ---- P0-3: /v2/autopilot/heal async + repo/branch doğrulama ----

    /** İzole ledger: paylaşılan /opt/workspaces yerine geçici toolWorkspacesRoot (testler arası cooldown sızıntısı olmaz). */
    private fun startIsolated(engine: VpsJobEngine): VpsHttpServer {
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                engine = engine,
                keepAliveMs = 100L,
                toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-heal-").toFile(),
            )
        s.start()
        server = s
        return s
    }

    private fun healBody(
        repo: String = "Suarez1907/coder",
        baseBranch: String = "main",
        log: String = "e: file:///x/Foo.kt:42:10 Unresolved reference: bar",
    ): JSONObject =
        JSONObject()
            .put("repo", repo)
            .put("baseBranch", baseBranch)
            .put("log", log)

    @Test
    fun autopilot_heal_dogrulanmis_istegi_bloklamadan_202_ile_kabul_eder() {
        val s = startIsolated(idleEngine)
        val t0 = System.currentTimeMillis()
        val (code, body) = post(s, "/v2/autopilot/heal", healBody().toString())
        val elapsed = System.currentTimeMillis() - t0
        assertEquals(202, code)
        assertTrue("Yanıt ${elapsed}ms'de döndü; endpoint bloklamamalı", elapsed < 3_000)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertEquals("queued", o.getString("status"))
        assertTrue(o.getString("jobId").startsWith("job-"))
        assertEquals("Suarez1907/coder", o.getString("repo"))
        assertEquals("main", o.getString("baseBranch"))
        assertEquals("fix/autopilot-", o.getString("branchPrefix"))
        assertEquals("/v2/jobs/${o.getString("jobId")}", o.getString("jobUrl"))
        assertEquals("/v2/autopilot/status", o.getString("statusUrl"))
        assertFalse(o.getBoolean("allowAutoMerge"))
        assertTrue(o.getBoolean("blockMain"))
        assertTrue(o.getBoolean("draftPr"))
    }

    @Test
    fun autopilot_heal_async_sonuc_arka_planda_job_olarak_gorunur() {
        val s = startIsolated(idleEngine)
        val (code, body) =
            post(
                s,
                "/v2/autopilot/heal",
                healBody(repo = "testorg/async-heal", log = "e: file:///y/Bar.kt:7:3 Unresolved reference: baz").toString(),
            )
        assertEquals(202, code)
        val jobId = JSONObject(body).getString("jobId")
        val t0 = System.currentTimeMillis()
        while (!s.registry.jobs.containsKey(jobId) && System.currentTimeMillis() - t0 < 5_000) Thread.sleep(20)
        val job = s.registry.jobs[jobId]
        assertTrue("Heal job'u arka planda oluşturulmadı", job != null)
        assertTrue(job!!.spec.newBranch.startsWith("fix/autopilot-"))
        assertFalse(job.spec.allowAutoMerge)
        assertTrue(job.spec.blockMain)
    }

    @Test
    fun autopilot_heal_gecersiz_repo_422() {
        val s = startIsolated(idleEngine)
        for (repo in listOf("", "   ", "tekparca", "a/b/c", "-x/repo", "owner/../../etc", "ow ner/repo")) {
            val (code, body) = post(s, "/v2/autopilot/heal", healBody(repo = repo).toString())
            assertEquals("repo='$repo' reddedilmeli", 422, code)
            assertEquals("INVALID", JSONObject(body).getString("status"))
            assertFalse(JSONObject(body).getBoolean("ok"))
        }
        assertTrue("Geçersiz repo job oluşturamaz", s.registry.jobs.isEmpty())
    }

    @Test
    fun autopilot_heal_guvensiz_branch_422() {
        val s = startIsolated(idleEngine)
        for (branch in listOf("-flag", "feat/..", "feat/../../etc", "a b", "master", "MASTER", "feat~1", "feat^2", "refs/x", "a\\b")) {
            val (code, body) = post(s, "/v2/autopilot/heal", healBody(baseBranch = branch).toString())
            assertEquals("baseBranch='$branch' reddedilmeli", 422, code)
            assertEquals("INVALID", JSONObject(body).getString("status"))
        }
        assertTrue("Güvensiz branch job oluşturamaz", s.registry.jobs.isEmpty())
    }

    @Test
    fun autopilot_heal_auth_gerekli() {
        val s = startIsolated(idleEngine)
        val (code, _) = post(s, "/v2/autopilot/heal", healBody().toString(), auth = null)
        assertEquals(401, code)
    }
}
