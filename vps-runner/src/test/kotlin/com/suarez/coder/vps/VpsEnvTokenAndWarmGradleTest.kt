package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 1) `GITHUB_TOKEN` / `GH_TOKEN` ortam değişkeni fallback'i ve maskeleme.
 * 2) Sıcak Gradle daemon: `--no-daemon` eklenmez/filtrelenir, `--build-cache` eklenir.
 */
class VpsEnvTokenAndWarmGradleTest {
    @get:Rule val tmp = TemporaryFolder()

    private var server: VpsHttpServer? = null
    private var github: MockWebServer? = null

    @After
    fun tearDown() {
        server?.stop()
        server = null
        github?.shutdown()
        github = null
    }

    @Test
    fun fromJson_githubToken_bosken_GITHUB_TOKEN_ve_GH_TOKEN_fallback_kullanilir() {
        val body =
            JSONObject()
                .put("repo", "Suarez1907/coder")
                .put("baseBranch", "ccr-cb1cf617-73w6ci")
                .put("prompt", "test")

        val fromGithubEnv =
            VpsJobSpec.fromJson(body, "job-1") { k ->
                when (k) {
                    "GITHUB_TOKEN" -> "ghp_from_github_token_env"
                    "GH_TOKEN" -> "ghp_from_gh_token_env"
                    else -> null
                }
            }
        assertEquals("ghp_from_github_token_env", fromGithubEnv.githubToken)

        val fromGhEnv =
            VpsJobSpec.fromJson(body, "job-2") { k ->
                when (k) {
                    "GITHUB_TOKEN" -> "   "
                    "GH_TOKEN" -> "ghp_from_gh_token_only"
                    else -> null
                }
            }
        assertEquals("ghp_from_gh_token_only", fromGhEnv.githubToken)

        val explicit =
            VpsJobSpec.fromJson(
                JSONObject(body.toString()).put("githubToken", "ghp_explicit_body"),
                "job-3",
            ) { k -> if (k == "GITHUB_TOKEN") "ghp_env_ignored" else null }
        assertEquals("ghp_explicit_body", explicit.githubToken)
    }

    @Test
    fun post_v2_jobs_bos_githubToken_ile_env_fallback_alir_ve_hata_mesajinda_maskeler() {
        val envSecret = "ghp_env_server_secret_98765"
        val capturedToken = AtomicReference<String>("")
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) {
                    capturedToken.set(ctx.spec.githubToken)
                    throw IllegalStateException("push hatası: token=$envSecret")
                }
            }
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                toolWorkspacesRoot = java.nio.file.Files.createTempDirectory("vps-tools-").toFile(),
                engine = engine,
                envProvider = { k -> if (k == "GITHUB_TOKEN") envSecret else null },
            )
        s.start()
        server = s

        val client =
            OkHttpClient
                .Builder()
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build()
        val reqBody =
            JSONObject()
                .put("repo", "Suarez1907/coder")
                .put("baseBranch", "ccr-cb1cf617-73w6ci")
                .put("prompt", "env fallback testi")
                .put("githubToken", "")
                .put("modelBindings", JSONArray())
                .toString()
        val req =
            Request
                .Builder()
                .url("http://127.0.0.1:${s.port}/v2/jobs")
                .header("Authorization", "Bearer sekret")
                .post(reqBody.toRequestBody("application/json".toMediaType()))
                .build()
        val jobId =
            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
                JSONObject(resp.body!!.string()).getString("jobId")
            }

        val job = s.registry.jobs[jobId]!!
        val deadline = System.currentTimeMillis() + 5_000L
        while (!job.terminal && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue("İş zamanında sonlanmalı", job.terminal)
        assertEquals(envSecret, capturedToken.get())
        assertEquals("finally'de token silinmeli", "", job.spec.githubToken)

        val errEvent = job.events.last()
        assertEquals("error", errEvent.type)
        val errMsg = JSONObject(errEvent.data).getString("message")
        assertFalse("Ortam token'ı SSE hata mesajına sızmamalı: $errMsg", errMsg.contains(envSecret))
        assertTrue("Hata mesajında maskelenmiş ifade olmalı: $errMsg", errMsg.contains("***REDACTED***"))
    }

    @Test
    fun commitPushAndDraftPr_env_fallback_ile_push_ve_draft_pr_acar_ve_hatalarda_maskeler() =
        runBlocking {
            val envSecret = "ghp_env_push_and_pr_token_42"
            val gh = MockWebServer()
            gh.enqueue(
                MockResponse()
                    .setResponseCode(201)
                    .setBody("""{"number":99,"html_url":"https://github.com/Suarez1907/coder/pull/99","draft":true}"""),
            )
            gh.start()
            github = gh

            val workdir = tmp.newFolder("env-push-pr")
            val recorded = CopyOnWriteArrayList<List<String>>()
            val recordedEnvironments = CopyOnWriteArrayList<Map<String, String>>()
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner =
                        object : VpsLocalTools.CommandRunner {
                            override fun run(
                                args: List<String>,
                                workdir: java.io.File,
                            ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                            override fun run(
                                args: List<String>,
                                workdir: java.io.File,
                                environment: Map<String, String>,
                            ): VpsLocalTools.CommandResult {
                                recorded += args
                                recordedEnvironments += environment
                                return VpsLocalTools.CommandResult(0, "")
                            }
                        },
                    githubApiBase = gh.url("/").toString().trimEnd('/'),
                    envProvider = { k -> if (k == "GITHUB_TOKEN") envSecret else null },
                )
            tools.writeFile("Demo.kt", "fun ok() = 42\n")

            val prUrl =
                tools.commitPushAndDraftPr(
                    message = "fix: env token fallback",
                    newBranch = "fix/vps-runner-env-github-token-and-warm-gradle",
                    baseBranch = "main",
                    repo = "Suarez1907/coder",
                    githubToken = "",
                    proofSummary = "Proof: 0/0",
                )
            assertEquals("https://github.com/Suarez1907/coder/pull/99", prUrl)

            val pushCmd =
                recorded.firstOrNull { it.size >= 2 && it[0] == "git" && it[1] == "push" }
                    ?: throw AssertionError("git push komutu bekleniyordu")
            val pushIndex = recorded.indexOf(pushCmd)
            assertEquals(
                listOf(
                    "git",
                    "push",
                    "https://github.com/Suarez1907/coder.git",
                    "HEAD:refs/heads/fix/vps-runner-env-github-token-and-warm-gradle",
                    // Runner-owned fix/ branch: overwritten only with a lease on what the remote had.
                    "--force-with-lease=refs/heads/fix/vps-runner-env-github-token-and-warm-gradle:",
                ),
                pushCmd,
            )
            assertFalse(pushCmd.any { it.contains(envSecret) })
            val authConfig =
                recordedEnvironments[pushIndex]["GIT_CONFIG_VALUE_0"]
                    ?: throw AssertionError("Komuta özel Git kimlik doğrulaması bekleniyordu")
            val decodedAuth =
                java.util.Base64
                    .getDecoder()
                    .decode(authConfig.substringAfter("basic "))
                    .toString(Charsets.UTF_8)
            assertEquals("x-access-token:$envSecret", decodedAuth)

            val prReq = gh.takeRequest(2, TimeUnit.SECONDS)
            assertNotNull("GitHub Draft PR isteği bekleniyordu", prReq)
            assertEquals("Bearer $envSecret", prReq!!.getHeader("Authorization"))
            val prJson = JSONObject(prReq.body.readUtf8())
            assertTrue(prJson.getBoolean("draft"))

            // Hata durumunda env fallback token maskelenmeli.
            val failDir = tmp.newFolder("env-push-fail")
            val failingTools =
                VpsLocalTools(
                    root = failDir,
                    commandRunner = { args, _ ->
                        if (args.size >= 2 && args[0] == "git" && args[1] == "push") {
                            VpsLocalTools.CommandResult(
                                128,
                                "fatal: unable to access 'https://x-access-token:$envSecret@github.com/Suarez1907/coder.git/': 403 ($envSecret)",
                            )
                        } else {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    },
                    githubApiBase = gh.url("/").toString().trimEnd('/'),
                    envProvider = { k -> if (k == "GH_TOKEN") envSecret else null },
                )
            failingTools.writeFile("Fail.kt", "val fail = 1\n")
            val err =
                runCatching {
                    failingTools.commitPushAndDraftPr(
                        message = "fix: fail mask",
                        newBranch = "fix/fail-mask",
                        baseBranch = "main",
                        repo = "Suarez1907/coder",
                        githubToken = "",
                        proofSummary = "Proof: 0/0",
                    )
                }.exceptionOrNull()
            assertNotNull(err)
            val msg = err!!.message.orEmpty()
            assertFalse("GH_TOKEN hata mesajına sızmamalı: $msg", msg.contains(envSecret))
            assertTrue("Maskeli ifade bekleniyordu: $msg", msg.contains("***REDACTED***"))
        }

    @Test
    fun runGradle_noDaemon_olmadan_buildCache_ile_kurulur_ve_noDaemon_filtrelenir() {
        val workdir = tmp.newFolder("warm-gradle")
        val recorded = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = workdir,
                commandRunner = { args, _ ->
                    recorded += args
                    VpsLocalTools.CommandResult(0, "BUILD SUCCESSFUL")
                },
                envProvider = { null },
            )

        val r1 = tools.runGradle(":vps-runner:test")
        assertEquals(0, r1.exitCode)
        assertEquals(listOf("./gradlew", ":vps-runner:test", "--build-cache", "--parallel"), recorded[0])
        assertFalse("--no-daemon olmamalı", recorded[0].contains("--no-daemon"))

        // Görev metninde veya ek argümanlarda --no-daemon gelse dahi filtrelenmeli.
        tools.runGradle(":vps-runner:test --no-daemon --stacktrace")
        assertEquals(
            listOf("./gradlew", ":vps-runner:test", "--stacktrace", "--build-cache", "--parallel"),
            recorded[1],
        )

        tools.runGradle(":vps-runner:test", extraArgs = listOf("--no-daemon", "--build-cache"))
        assertEquals(listOf("./gradlew", ":vps-runner:test", "--build-cache", "--parallel"), recorded[2])
        assertEquals(1, recorded[2].count { it == "--build-cache" })
        assertEquals(1, recorded[2].count { it == "--parallel" })

        // --parallel zaten verildiyse tekil kalır; --no-parallel açıkça verildiyse eklenmez.
        tools.runGradle(":vps-runner:test", extraArgs = listOf("--parallel"))
        assertEquals(1, recorded[3].count { it == "--parallel" })
        tools.runGradle(":vps-runner:test --parallel")
        assertEquals(1, recorded[4].count { it == "--parallel" })
        tools.runGradle(":vps-runner:test", extraArgs = listOf("--no-parallel"))
        assertFalse(recorded[5].contains("--parallel"))
        assertTrue(recorded[5].contains("--no-parallel"))
        tools.runGradle(":vps-runner:test --no-parallel")
        assertFalse(recorded[6].contains("--parallel"))

        // Yalnızca --no-daemon veya geçersiz karakter reddedilir.
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand("--no-daemon") }.isFailure)
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand("test; rm -rf /") }.isFailure)
    }

    @Test
    fun test_filter_accepts_gradle_wildcards_and_nested_classes_but_not_shell_characters() {
        val cmd = VpsLocalTools.buildGradleCommand(":core:test", tests = "*.HandoffBudgetTest")
        assertTrue(cmd.containsAll(listOf("--tests", "*.HandoffBudgetTest")))
        assertTrue(VpsLocalTools.buildGradleCommand(":core:test", tests = "com.x.Outer\$Inner.method").contains("com.x.Outer\$Inner.method"))
        // The wildcard is allowed only as a test filter, never in a task or option.
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand(":core:*") }.isFailure)
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand(":core:test", tests = "Foo;rm") }.isFailure)
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand(":core:test", tests = "Foo`id`") }.isFailure)
    }
}
