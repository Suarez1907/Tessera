package com.suarez.coder.vps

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
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class VpsRepoGardenerHttpTest {
    private var server: VpsHttpServer? = null
    private val client =
        OkHttpClient
            .Builder()
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    @After fun tearDown() {
        server?.stop()
        server = null
    }

    private val idleEngine =
        object : VpsJobEngine {
            override suspend fun run(ctx: VpsJobContext) {
                ctx.emit("noop", JSONObject().put("message", "hazır"))
            }
        }

    private fun start(): VpsHttpServer {
        val s =
            VpsHttpServer(
                requestedPort = 0,
                host = "127.0.0.1",
                token = "sekret",
                engine = idleEngine,
                toolWorkspacesRoot = Files.createTempDirectory("gardener-http-").toFile(),
            )
        s.start()
        server = s
        return s
    }

    private fun url(
        s: VpsHttpServer,
        path: String,
    ) = "http://127.0.0.1:${s.port}$path"

    private fun get(
        s: VpsHttpServer,
        path: String,
        auth: String? = "Bearer sekret",
    ): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path))
        if (auth != null) b.header("Authorization", auth)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    private fun post(
        s: VpsHttpServer,
        path: String,
        body: String,
        auth: String? = "Bearer sekret",
    ): Pair<Int, String> {
        val b = Request.Builder().url(url(s, path)).post(body.toRequestBody("application/json".toMediaType()))
        if (auth != null) b.header("Authorization", auth)
        client.newCall(b.build()).execute().use { return it.code to (it.body?.string() ?: "") }
    }

    @Test fun statusRequiresAuthAndCarriesRedLines() {
        val s = start()
        assertEquals(401, get(s, "/v2/gardener/status", auth = null).first)
        val (code, body) = get(s, "/v2/gardener/status")
        assertEquals(200, code)
        val o = JSONObject(body)
        assertTrue(o.getBoolean("ok"))
        assertFalse(o.getBoolean("running"))
        assertFalse(o.getBoolean("allowAutoMerge"))
        assertTrue(o.getBoolean("blockMain"))
    }

    @Test fun pauseBlocksRunUnlessForced() {
        val s = start()
        val (pauseCode, _) = post(s, "/v2/gardener/pause", JSONObject().put("reason", "hold").toString())
        assertEquals(200, pauseCode)
        val (code, body) = post(s, "/v2/gardener/run", JSONObject().put("repo", "Suarez1907/Tessera").toString())
        assertEquals(409, code)
        assertEquals("PAUSED", JSONObject(body).getString("status"))
        val (resumeCode, _) = post(s, "/v2/gardener/resume", "{}")
        assertEquals(200, resumeCode)
        assertFalse(JSONObject(get(s, "/v2/gardener/status").second).getBoolean("paused"))
    }

    @Test fun invalidRepoAndModeRejected() {
        val s = start()
        val (c1, _) = post(s, "/v2/gardener/run", JSONObject().put("repo", "../evil").toString())
        assertEquals(422, c1)
        val (c2, _) =
            post(
                s,
                "/v2/gardener/run",
                JSONObject().put("repo", "Suarez1907/Tessera").put("mode", "NOPE").toString(),
            )
        assertEquals(422, c2)
    }

    @Test fun reportsDefaultLimitAndEmpty() {
        val s = start()
        val (code, body) = get(s, "/v2/gardener/reports")
        assertEquals(200, code)
        val o = JSONObject(body)
        assertEquals(10, o.getInt("limit"))
        assertEquals(0, o.getJSONArray("reports").length())
        val (code2, body2) = get(s, "/v2/gardener/reports?limit=999")
        assertEquals(200, code2)
        assertEquals(20, JSONObject(body2).getInt("limit"))
    }

    @Test fun runnerPausedRejectionIsStructured() {
        val dir = Files.createTempDirectory("gardener-runner-").toFile()
        val ledger = GardenerLedger(clock = { 0L })
        ledger.pause("hold")
        val runner = VpsRepoGardenerRunner(ledger = ledger, workspacesRoot = dir)
        val outcome =
            runner.runOnce(
                com.suarez.coder.gardener
                    .GardenerRunConfig(repo = "o/r"),
                force = false,
            )
        assertTrue(outcome is VpsRepoGardenerRunner.Outcome.Paused)
        assertEquals("hold", (outcome as VpsRepoGardenerRunner.Outcome.Paused).reason)
        dir.deleteRecursively()
    }

    @Test fun runnerReleasesRunningStateWhenSetupFails() {
        val dir = Files.createTempDirectory("gardener-runner-").toFile()
        val runner = VpsRepoGardenerRunner(
            ledger = GardenerLedger(),
            workspacesRoot = dir,
            clock = { error("clock unavailable") },
        )
        val config = com.suarez.coder.gardener.GardenerRunConfig(repo = "o/r")

        assertTrue(runner.runOnce(config) is VpsRepoGardenerRunner.Outcome.Failed)
        assertFalse(runner.isRunning())
        assertEquals("", runner.currentRunId)
        assertTrue(runner.runOnce(config) is VpsRepoGardenerRunner.Outcome.Failed)
        dir.deleteRecursively()
    }

    @Test fun runOnceSucceedsWhenWorkspacesRootDoesNotExistYet() {
        val parent = Files.createTempDirectory("gardener-runner-missing-root-").toFile()
        val missingRoot = File(parent, "not-yet-created/gardener-worktrees")
        assertFalse(missingRoot.exists())
        val ledger = GardenerLedger(clock = { 0L })
        val workdirs = mutableListOf<Pair<File, Boolean>>()
        val runner =
            VpsRepoGardenerRunner(
                ledger = ledger,
                workspacesRoot = missingRoot,
                toolsFactory = { root ->
                    VpsLocalTools(
                        root = root,
                        commandRunner =
                            VpsLocalTools.CommandRunner { args, workdir ->
                                workdirs += workdir to workdir.exists()
                                // Mirror the real ProcessBuilder failure mode: git cannot
                                // start when its working directory does not exist.
                                check(workdir.exists()) {
                                    "Cannot run program \"git\": No such file or directory"
                                }
                                when {
                                    args.contains("clone") -> {
                                        File(args.last()).mkdirs()
                                    }

                                    args.contains("worktree") && args.contains("add") -> {
                                        root.mkdirs()
                                        File(root, "Main.kt").writeText("object Main\n")
                                    }
                                }
                                VpsLocalTools.CommandResult(0, "")
                            },
                        envProvider = { null },
                    )
                },
            )
        val outcome =
            runner.runOnce(
                com.suarez.coder.gardener
                    .GardenerRunConfig(repo = "Suarez1907/Tessera"),
            )
        assertTrue(
            "runOnce must succeed on a fresh deployment, got: $outcome",
            outcome is VpsRepoGardenerRunner.Outcome.Completed,
        )
        assertTrue(missingRoot.exists())
        assertTrue(workdirs.isNotEmpty())
        assertTrue(
            "every git working directory must exist when invoked: $workdirs",
            workdirs.all { it.second },
        )
        parent.deleteRecursively()
    }
}
