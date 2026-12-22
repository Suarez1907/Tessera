package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VpsBulletproofCompletionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var workRoot: File
    private val llmQueue = ConcurrentLinkedQueue<MockResponse>()
    private val recordedLlmRequests = CopyOnWriteArrayList<RecordedRequest>()
    private val githubRequests = CopyOnWriteArrayList<RecordedRequest>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        workRoot = tmp.newFolder("workspaces")
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recordedLlmRequests += request
                    val response =
                        llmQueue.poll()
                            ?: MockResponse().setResponseCode(200).setBody(textChatJson("Done."))
                    // Socket-policy responses (e.g. DISCONNECT_AT_START) have no body.
                    writtenPaths += FakeWorkerChanges.writtenPathsInReply(response.getBody()?.clone()?.readUtf8().orEmpty())
                    return response
                }
            }
        llm.start()

        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    githubRequests += request
                    return when {
                        request.method == "GET" && request.path.orEmpty().contains("/pulls") -> {
                            MockResponse().setResponseCode(200).setBody("[]")
                        }

                        request.method == "POST" && request.path.orEmpty().contains("/pulls") -> {
                            MockResponse()
                                .setResponseCode(201)
                                .setBody("""{"number":77,"html_url":"https://github.com/Suarez1907/Tessera/pull/77","draft":true}""")
                        }

                        else -> {
                            MockResponse().setResponseCode(200).setBody("{}")
                        }
                    }
                }
            }
        github.start()
    }

    @After
    fun tearDown() {
        runCatching { llm.shutdown() }
        runCatching { github.shutdown() }
    }

    @Test
    fun fix1_existingMirrorsFetchExplicitHeadsAndTagsRefspecs() {
        val jobRoot = File(workRoot, "job-fix1").apply { mkdirs() }
        File(workRoot, "Tessera-mirror.git").mkdirs()
        File(workRoot, "Suarez1907-Tessera-mirror.git").mkdirs()

        val commands = CopyOnWriteArrayList<List<String>>()
        val runner =
            VpsLocalTools.CommandRunner { args, _ ->
                commands += args
                VpsLocalTools.CommandResult(0, "")
            }

        val jobTools = VpsLocalTools(root = jobRoot, commandRunner = runner, envProvider = { null })
        jobTools.prepareWorktree("Suarez1907/Tessera", "main", "ghp_fix1_token_123456", targetBranch = "fix/refspec-test")

        val isoRoot = File(workRoot, "tool-fix1")
        val isoTools = VpsLocalTools(root = isoRoot, commandRunner = runner, envProvider = { null })
        isoTools.prepareIsolatedToolWorktree("Suarez1907/Tessera", "fix/refspec-test", "ghp_fix1_token_123456")

        val mirrorFetches =
            commands.filter { args ->
                args.contains("fetch") && args.contains("--prune")
            }
        assertEquals(2, mirrorFetches.size)
        for (cmd in mirrorFetches) {
            assertTrue("Expected +refs/heads/*:refs/heads/* in $cmd", cmd.contains("+refs/heads/*:refs/heads/*"))
            assertTrue("Expected +refs/tags/*:refs/tags/* in $cmd", cmd.contains("+refs/tags/*:refs/tags/*"))
        }
    }

    @Test
    fun fix2_rebaseOntoBaseUsesAuthEnvAndFetchHeadAndRedactsTokenErrors() {
        val dir = File(workRoot, "job-rebase").apply { mkdirs() }
        val secretToken = "***REDACTED***etToken123456"
        val commands = CopyOnWriteArrayList<Pair<List<String>, Map<String, String>>>()

        val tools =
            VpsLocalTools(
                root = dir,
                commandRunner =
                    object : VpsLocalTools.CommandRunner {
                        override fun run(
                            args: List<String>,
                            workdir: File,
                        ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                        override fun run(
                            args: List<String>,
                            workdir: File,
                            environment: Map<String, String>,
                        ): VpsLocalTools.CommandResult {
                            commands += args to environment
                            return when {
                                args.contains("rev-list") -> VpsLocalTools.CommandResult(0, "2\n")
                                args.getOrNull(1) == "diff" -> VpsLocalTools.CommandResult(0, "vps-runner/A.kt\n")
                                else -> VpsLocalTools.CommandResult(0, "")
                            }
                        }
                    },
                envProvider = { null },
            )

        val result = tools.rebaseOntoBase("main", repo = "Suarez1907/Tessera", githubToken = secretToken)

        assertEquals(VpsLocalTools.RebaseResult.Kind.CLEAN, result.kind)
        assertTrue(result.codeFilesChanged)

        val (fetchArgs, fetchEnv) = commands.first { it.first.getOrNull(1) == "fetch" }
        assertEquals(listOf("git", "fetch", "https://github.com/Suarez1907/Tessera.git", "main"), fetchArgs)
        assertFalse("Raw token must never appear in fetch argv", fetchArgs.any { it.contains(secretToken) })
        val expectedHeader =
            "AUTHORIZATION: basic " +
                Base64.getEncoder().encodeToString("x-access-token:$secretToken".toByteArray(Charsets.UTF_8))
        assertEquals("1", fetchEnv["GIT_CONFIG_COUNT"])
        assertEquals("http.https://github.com/.extraheader", fetchEnv["GIT_CONFIG_KEY_0"])
        assertEquals(expectedHeader, fetchEnv["GIT_CONFIG_VALUE_0"])

        val (revListArgs, _) = commands.first { it.first.getOrNull(1) == "rev-list" }
        assertEquals(listOf("git", "rev-list", "--count", "HEAD..FETCH_HEAD"), revListArgs)

        val (rebaseArgs, _) = commands.first { it.first.getOrNull(1) == "rebase" }
        assertEquals(listOf("git", "rebase", "--autostash", "FETCH_HEAD"), rebaseArgs)

        val failingTools =
            VpsLocalTools(
                root = dir,
                commandRunner = { _, _ ->
                    VpsLocalTools.CommandResult(128, "fatal: could not read from ***REDACTED***github.com")
                },
                envProvider = { null },
            )
        val err = failingTools.rebaseOntoBase("main", repo = "Suarez1907/Tessera", githubToken = secretToken)
        assertEquals(VpsLocalTools.RebaseResult.Kind.ERROR, err.kind)
        assertFalse("Secret must be masked on fetch error", err.summary.contains(secretToken))
        assertTrue(err.summary.contains("***REDACTED***"))
    }

    @Test
    fun fix3_criticRetriesOnceOnUnavailableAndDegradesCleanlyWhenStillUnavailableWhileHighBlocks() =
        runBlocking {
            // 1) First Critic returns UNAVAILABLE, second returns PASS -> completes cleanly without degraded warning
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write Demo.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"Demo.kt","content":"fun demo() = 1\n"}"""))
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("not-json-attempt-1"))
            llmQueue += MockResponse().setResponseCode(200).setBody(criticChatJson("PASS"))

            val jobRecovered =
                runRunnerJob(
                    jobId = "job-critic-recover",
                    includeCritic = true,
                    enableCriticReview = true,
                )
            assertEquals("completed", jobRecovered.status)
            assertEquals(1, githubRequests.count { it.method == "POST" })
            val recoverEvents = jobRecovered.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
            assertTrue(recoverEvents.any { it.optString("status") == "RETRYING" })
            assertTrue(recoverEvents.any { it.optString("status") == "PASS" })
            assertFalse(recoverEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })

            // 2) Both Critic attempts return UNAVAILABLE -> opens Draft PR with UNAVAILABLE_DEGRADED warning
            githubRequests.clear()
            recordedLlmRequests.clear()
            llmQueue.clear()
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write Demo2.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"Demo2.kt","content":"fun demo2() = 2\n"}"""))
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("bad-json-1"))
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("bad-json-2"))

            val jobDegraded =
                runRunnerJob(
                    jobId = "job-critic-degraded",
                    includeCritic = true,
                    enableCriticReview = true,
                )
            assertEquals("completed", jobDegraded.status)
            val prPost = githubRequests.firstOrNull { it.method == "POST" }
            assertNotNull(prPost)
            val prJson = JSONObject(prPost!!.body.readUtf8())
            assertTrue(prJson.getBoolean("draft"))
            assertTrue(prJson.getString("body").contains("UNAVAILABLE_DEGRADED"))
            assertTrue(prJson.getString("body").contains("allowAutoMerge=false"))
            val degradedEvent =
                jobDegraded.events
                    .filter { it.type == "critic_review" }
                    .map { JSONObject(it.data) }
                    .firstOrNull { it.optString("status") == "UNAVAILABLE_DEGRADED" }
            assertNotNull(degradedEvent)
            assertFalse(degradedEvent!!.getBoolean("allowAutoMerge"))

            // 3) Real HIGH finding with 0 repair cycles still strictly blocks push
            githubRequests.clear()
            recordedLlmRequests.clear()
            llmQueue.clear()
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write Bad.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"Bad.kt","content":"fun bad() = 0\n"}"""))
            llmQueue +=
                MockResponse().setResponseCode(200).setBody(
                    criticChatJson(
                        verdict = "FIX_REQUIRED",
                        severity = "HIGH",
                        file = "Bad.kt",
                        issue = "Unsafe logic",
                        fix = "Return safe value",
                    ),
                )

            val highErr =
                runCatching {
                    runRunnerJob(
                        jobId = "job-critic-high-block",
                        includeCritic = true,
                        enableCriticReview = true,
                        maxCriticCycles = 0,
                    )
                }.exceptionOrNull()
            assertNotNull(highErr)
            assertEquals(0, githubRequests.count { it.method == "POST" })
        }

    @Test
    fun fix4_ktlintLoopsCapAtOneRepairTurnThenWarnWhileGitleaksAndActionlintStillBlock() =
        runBlocking {
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write Dirty.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"src/Dirty.kt","content":"fun dirty() = 1\n"}"""))
            // Repair turn after first ktlint block
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"src/Dirty.kt","content":"fun dirty() = 2\n"}"""))

            val job =
                runRunnerJob(
                    jobId = "job-ktlint-cap",
                    includeCritic = false,
                    enableCriticReview = false,
                    maxWorkerTurns = 6,
                    toolLookup = { it == "ktlint" },
                    gitRunnerOverride = { args, _ ->
                        when {
                            args.firstOrNull() == "ktlint" && args.contains("--format") -> {
                                VpsLocalTools.CommandResult(1, "unfixable format")
                            }

                            args.firstOrNull() == "ktlint" -> {
                                VpsLocalTools.CommandResult(1, "src/Dirty.kt:1:1: Wildcard import / style warning")
                            }

                            else -> FakeWorkerChanges.commandResult(args, writtenPaths)
                        }
                    },
                )

            assertEquals("completed", job.status)
            assertEquals("Expected exact 3 LLM calls (1 plan + 1 write + 1 capped repair)", 3, recordedLlmRequests.size)
            val warnEvents =
                job.events
                    .filter { it.type == "security_gate" }
                    .map { JSONObject(it.data) }
                    .filter { !it.optBoolean("blocked", true) && it.optBoolean("ktlintWarnOnly", false) }
            assertTrue("Expected non-blocking ktlintWarnOnly event", warnEvents.isNotEmpty())
            val prBody = JSONObject(githubRequests.first { it.method == "POST" }.body.readUtf8()).getString("body")
            assertTrue(prBody.contains("- KtLint: warn (exit=1)"))

            // Even with allowKtlintWarnOnly=true, Gitleaks and Actionlint failures must STILL block!
            val gitleaksDir = tmp.newFolder("gitleaks-still-blocks")
            val gitleaksTools =
                VpsLocalTools(
                    root = gitleaksDir,
                    commandRunner = { args, _ ->
                        when (args.firstOrNull()) {
                            "gitleaks" -> VpsLocalTools.CommandResult(1, "leaks found: 1\n")
                            "ktlint" -> VpsLocalTools.CommandResult(1, "style warn")
                            else -> VpsLocalTools.CommandResult(0, "")
                        }
                    },
                    envProvider = { null },
                    toolLookup = { it == "gitleaks" || it == "ktlint" },
                )
            gitleaksTools.writeFile("src/A.kt", "fun a() = 1\n")
            val gitleaksGate = gitleaksTools.runSecurityLintGate(gradleSummary = "exit=0", allowKtlintWarnOnly = true)
            assertTrue("Gitleaks must still block when allowKtlintWarnOnly=true", gitleaksGate.blocked)
            assertFalse(gitleaksGate.ktlintWarnOnly)
            assertFalse(gitleaksGate.blockedOnlyByKtlint)
        }

    @Test
    fun fix5_forceWithLeaseResolvesLsRemoteShaForExistingAndMissingRemoteBranch() =
        runBlocking {
            val existingDir = File(workRoot, "lease-existing").apply { mkdirs() }
            val existingCommands = CopyOnWriteArrayList<Pair<List<String>, Map<String, String>>>()
            val expectedSha = "deadbeefdeadbeefdeadbeefdeadbeefdeadbeef"
            val existingTools =
                VpsLocalTools(
                    root = existingDir,
                    commandRunner =
                        object : VpsLocalTools.CommandRunner {
                            override fun run(
                                args: List<String>,
                                workdir: File,
                            ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                            override fun run(
                                args: List<String>,
                                workdir: File,
                                environment: Map<String, String>,
                            ): VpsLocalTools.CommandResult {
                                existingCommands += args to environment
                                return when {
                                    args.getOrNull(1) == "ls-remote" -> {
                                        VpsLocalTools.CommandResult(0, "$expectedSha\trefs/heads/fix/existing-lease\n")
                                    }

                                    args.getOrNull(1) == "rev-parse" -> {
                                        VpsLocalTools.CommandResult(0, "1111222233334444555566667777888899990000\n")
                                    }

                                    else -> {
                                        VpsLocalTools.CommandResult(0, "")
                                    }
                                }
                            }
                        },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            existingTools.writeFile("A.kt", "fun a() = 1\n")
            existingTools.commitPushAndDraftPr(
                message = "fix: existing lease",
                newBranch = "fix/existing-lease",
                baseBranch = "main",
                repo = "Suarez1907/Tessera",
                githubToken = "ghp_lease_token_123456",
                proofSummary = "proof",
                forceWithLease = true,
            )

            val (lsRemoteArgs, lsRemoteEnv) = existingCommands.first { it.first.getOrNull(1) == "ls-remote" }
            assertEquals(
                listOf("git", "ls-remote", "https://github.com/Suarez1907/Tessera.git", "refs/heads/fix/existing-lease"),
                lsRemoteArgs,
            )
            assertEquals("http.https://github.com/.extraheader", lsRemoteEnv["GIT_CONFIG_KEY_0"])

            val (pushArgsExisting, _) = existingCommands.first { it.first.getOrNull(1) == "push" }
            assertEquals(
                listOf(
                    "git",
                    "push",
                    "https://github.com/Suarez1907/Tessera.git",
                    "HEAD:refs/heads/fix/existing-lease",
                    "--force-with-lease=refs/heads/fix/existing-lease:$expectedSha",
                ),
                pushArgsExisting,
            )

            // When branch does not exist remotely yet -> empty expected SHA after colon
            val freshDir = File(workRoot, "lease-fresh").apply { mkdirs() }
            val freshCommands = CopyOnWriteArrayList<List<String>>()
            val freshTools =
                VpsLocalTools(
                    root = freshDir,
                    commandRunner = { args, _ ->
                        freshCommands += args
                        VpsLocalTools.CommandResult(0, "")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            freshTools.writeFile("B.kt", "fun b() = 2\n")
            freshTools.commitPushAndDraftPr(
                message = "fix: fresh lease",
                newBranch = "fix/fresh-lease",
                baseBranch = "main",
                repo = "Suarez1907/Tessera",
                githubToken = "ghp_lease_token_123456",
                proofSummary = "proof",
                forceWithLease = true,
            )
            val pushArgsFresh = freshCommands.first { it.getOrNull(1) == "push" }
            assertTrue(pushArgsFresh.contains("--force-with-lease=refs/heads/fix/fresh-lease:"))
        }

    @Test
    fun fix6_gitAddExcludesLocalGradleBuildAndIdeaInRealGitRepo() =
        runBlocking {
            val repoDir = File(workRoot, "real-git-add").apply { mkdirs() }
            assertEquals(0, VpsLocalTools.DefaultCommandRunner.run(listOf("git", "init"), repoDir).exitCode)
            assertEquals(
                0,
                VpsLocalTools.DefaultCommandRunner
                    .run(
                        listOf("git", "config", "user.email", "test@tessera.local"),
                        repoDir,
                    ).exitCode,
            )
            assertEquals(
                0,
                VpsLocalTools.DefaultCommandRunner
                    .run(
                        listOf("git", "config", "user.name", "Tessera Test"),
                        repoDir,
                    ).exitCode,
            )
            File(repoDir, "README.md").writeText("init\n")
            assertEquals(0, VpsLocalTools.DefaultCommandRunner.run(listOf("git", "add", "README.md"), repoDir).exitCode)
            assertEquals(0, VpsLocalTools.DefaultCommandRunner.run(listOf("git", "commit", "-m", "init"), repoDir).exitCode)
            assertEquals(0, VpsLocalTools.DefaultCommandRunner.run(listOf("git", "branch", "-M", "main"), repoDir).exitCode)
            assertEquals(0, VpsLocalTools.DefaultCommandRunner.run(listOf("git", "checkout", "-b", "fix/exclude-test"), repoDir).exitCode)

            // Create excluded directories + one real code change
            File(repoDir, ".local/bin").apply { mkdirs() }.resolve("gh").writeText("bin")
            File(repoDir, ".gradle/8.0").apply { mkdirs() }.resolve("lock").writeText("lock")
            File(repoDir, "build/outputs").apply { mkdirs() }.resolve("app.apk").writeText("apk")
            File(repoDir, ".idea").apply { mkdirs() }.resolve("misc.xml").writeText("<idea/>")

            val hybridRunner =
                object : VpsLocalTools.CommandRunner {
                    override fun run(
                        args: List<String>,
                        workdir: File,
                    ): VpsLocalTools.CommandResult = run(args, workdir, emptyMap())

                    override fun run(
                        args: List<String>,
                        workdir: File,
                        environment: Map<String, String>,
                    ): VpsLocalTools.CommandResult =
                        if (args.getOrNull(1) == "push") {
                            VpsLocalTools.CommandResult(0, "")
                        } else {
                            VpsLocalTools.DefaultCommandRunner.run(args, workdir, environment)
                        }
                }
            val tools =
                VpsLocalTools(
                    root = repoDir,
                    commandRunner = hybridRunner,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            tools.writeFile("src/RealFix.kt", "fun realFix() = true\n")

            tools.commitPushAndDraftPr(
                message = "fix: exclude tool caches",
                newBranch = "fix/exclude-test",
                baseBranch = "main",
                repo = "Suarez1907/Tessera",
                githubToken = "",
                proofSummary = "proof",
            )

            val committedFiles =
                VpsLocalTools.DefaultCommandRunner
                    .run(listOf("git", "show", "--name-only", "--format=", "HEAD"), repoDir)
                    .output
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()

            assertEquals(setOf("src/RealFix.kt"), committedFiles)
        }

    @Test
    fun fix7_worktreeCleanedAfterDraftPrRetainedOnFailureAndOrphansOlderThan24hPruned() =
        runBlocking {
            val mirrorDir = File(workRoot, "Tessera-mirror.git").apply { mkdirs() }
            val recordedMirrorCmds = CopyOnWriteArrayList<List<String>>()

            // 1) Clean completion with Draft PR removes the job worktree & runs worktree remove/prune
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write Cleanup.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"Cleanup.kt","content":"fun clean() = 1\n"}"""))

            val completedJobId = "job-clean-draft-pr"
            val job =
                runRunnerJob(
                    jobId = completedJobId,
                    includeCritic = false,
                    enableCriticReview = false,
                    gitRunnerOverride = { args, _ ->
                        if (args.contains("worktree")) recordedMirrorCmds += args
                        FakeWorkerChanges.commandResult(args, writtenPaths)
                    },
                )
            assertEquals("completed", job.status)
            val cleanedWorktree = File(workRoot, completedJobId)
            assertFalse("Completed job worktree should be deleted", cleanedWorktree.exists())
            assertTrue("Mirror must remain intact", mirrorDir.isDirectory)
            assertTrue(
                "Expected git worktree remove --force on mirror: $recordedMirrorCmds",
                recordedMirrorCmds.any { it.contains("worktree") && it.contains("remove") && it.contains("--force") },
            )
            assertTrue(
                "Expected git worktree prune on mirror: $recordedMirrorCmds",
                recordedMirrorCmds.any { it.contains("worktree") && it.contains("prune") },
            )

            // 2) Failed job retains its worktree for recovery
            llmQueue.clear()
            writtenPaths.clear() // the failing job runs on a fresh worktree with no earlier changes
            llmQueue += MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized"}""")
            val failedJobId = "job-retain-on-fail"
            val failedErr =
                runCatching {
                    runRunnerJob(
                        jobId = failedJobId,
                        includeCritic = false,
                        enableCriticReview = false,
                    )
                }.exceptionOrNull()
            assertNotNull(failedErr)
            assertTrue("Failed job worktree must be retained", File(workRoot, failedJobId).isDirectory)

            // 3) pruneOrphanedWorktrees removes >24h old job-* dirs while keeping fresh job-* & mirror dirs
            val now = 10_000_000_000L
            val orphanOld =
                File(workRoot, "job-orphan-old").apply {
                    mkdirs()
                    resolve("tmp.txt").writeText("old")
                }
            val orphanFresh =
                File(workRoot, "job-orphan-fresh").apply {
                    mkdirs()
                    resolve("tmp.txt").writeText("fresh")
                }
            orphanOld.setLastModified(now - VpsLocalTools.ORPHAN_WORKTREE_MAX_AGE_MS - 60_000L)
            orphanFresh.setLastModified(now - 60_000L)

            val helperTools =
                VpsLocalTools(
                    root = File(workRoot, "helper"),
                    commandRunner = { args, _ ->
                        if (args.contains("worktree")) recordedMirrorCmds += args
                        VpsLocalTools.CommandResult(0, "")
                    },
                    envProvider = { null },
                )
            val prunedCount = helperTools.pruneOrphanedWorktrees(workRoot, repo = "Suarez1907/Tessera", nowMs = now)
            assertEquals(1, prunedCount)
            assertFalse(orphanOld.exists())
            assertTrue(orphanFresh.exists())
            assertTrue(mirrorDir.exists())
        }

    @Test
    fun fix8And9_commandRunnerAndShellRunnerTimeOutWithoutDeadlockAndKillDescendantTrees() {
        val cmdRunner = VpsLocalTools.createCommandRunner(timeoutMs = 1_500L)
        val cmdStart = System.currentTimeMillis()
        val cmdRes =
            cmdRunner.run(
                listOf("bash", "-c", "sleep 30 & cpid=\$!; echo CHILD_PID:\$cpid; wait \$cpid"),
                workRoot,
            )
        val cmdElapsed = System.currentTimeMillis() - cmdStart
        assertEquals(124, cmdRes.exitCode)
        assertTrue("Expected timeout quickly without readText deadlock, took ${cmdElapsed}ms", cmdElapsed < 5_000L)
        assertTrue(cmdRes.output.contains("[ZAMAN AŞIMI:"))
        val cmdChildPid =
            Regex("""CHILD_PID:(\d+)""")
                .find(cmdRes.output)
                ?.groupValues
                ?.getOrNull(1)
                ?.toLongOrNull()
        assertNotNull("Expected child PID in output: ${cmdRes.output}", cmdChildPid)
        val cmdChildAlive = ProcessHandle.of(cmdChildPid!!).map { it.isAlive }.orElse(false)
        assertFalse("Descendant process $cmdChildPid should have been killed forcibly", cmdChildAlive)

        val shellRes =
            VpsLocalTools.DefaultShellRunner.run(
                "sleep 30 & spid=\$!; echo SHELL_PID:\$spid; wait \$spid",
                workRoot,
                5,
            )
        assertEquals(124, shellRes.exitCode)
        assertTrue(shellRes.output.contains("[ZAMAN AŞIMI: 5s]"))
        val shellChildPid =
            Regex("""SHELL_PID:(\d+)""")
                .find(shellRes.output)
                ?.groupValues
                ?.getOrNull(1)
                ?.toLongOrNull()
        assertNotNull("Expected shell child PID in output: ${shellRes.output}", shellChildPid)
        val shellChildAlive = ProcessHandle.of(shellChildPid!!).map { it.isAlive }.orElse(false)
        assertFalse("Shell descendant process $shellChildPid should have been killed forcibly", shellChildAlive)
    }

    @Test
    fun fix10_ciWatcherUsesResolvedEnvTokenFallback() =
        runBlocking {
            val envSecret = "ghp_env_ci_watcher_secret_789"
            val capturedToken = AtomicBoolean(false)
            val sawExpectedToken = AtomicBoolean(false)

            val fakeWatcher =
                VpsGitHubCiWatcher(
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { if (it == "GITHUB_TOKEN") envSecret else null },
                    sleeper = { },
                )

            // Verify when spec.githubToken starts blank, envProvider supplies it through VpsWheelJobRunner
            github.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        val auth = request.getHeader("Authorization").orEmpty()
                        if (path.contains("check-runs")) {
                            capturedToken.set(true)
                            if (auth == "Bearer $envSecret") sawExpectedToken.set(true)
                            return MockResponse()
                                .setResponseCode(200)
                                .setBody("""{"check_runs":[{"id":1,"name":"ci","status":"completed","conclusion":"success"}]}""")
                        }
                        if (request.method == "POST" && path.contains("/pulls")) {
                            return MockResponse()
                                .setResponseCode(201)
                                .setBody("""{"number":88,"html_url":"https://github.com/Suarez1907/Tessera/pull/88","draft":true}""")
                        }
                        return MockResponse().setResponseCode(200).setBody("[]")
                    }
                }

            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write CiFallback.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"CiFallback.kt","content":"fun ci() = 1\n"}"""))

            val job =
                runRunnerJob(
                    jobId = "job-ci-env-fallback",
                    githubToken = "",
                    waitForCi = true,
                    includeCritic = false,
                    enableCriticReview = false,
                    ciWatcher = fakeWatcher,
                    envProvider = { key -> if (key == "GITHUB_TOKEN") envSecret else null },
                )
            assertEquals("completed", job.status)
            assertTrue("CI watcher must have polled check-runs", capturedToken.get())
            assertTrue("CI watcher must receive resolved GITHUB_TOKEN", sawExpectedToken.get())
        }

    @Test
    fun fix11_llmRetriesTransient429_503_AndEmptyChoicesWithBackoffAndNeverRetries401Or403() =
        runBlocking {
            // Pure delay calculation checks
            assertEquals(2_000L, VpsWheelJobRunner.resolveLlmRetryDelayMs(0, 503, null))
            assertEquals(5_000L, VpsWheelJobRunner.resolveLlmRetryDelayMs(1, 502, null))
            assertEquals(12_000L, VpsWheelJobRunner.resolveLlmRetryDelayMs(2, 500, null))
            assertEquals(7_000L, VpsWheelJobRunner.resolveLlmRetryDelayMs(0, 429, "7"))
            assertEquals(90_000L, VpsWheelJobRunner.resolveLlmRetryDelayMs(0, 429, "120"))

            // End-to-end runner transient retry test: 429 (Retry-After: 45s, within the 90s cap), 503, empty choices, then 200 OK
            val sleepDelays = CopyOnWriteArrayList<Long>()
            llmQueue += MockResponse().setResponseCode(429).addHeader("Retry-After", "45").setBody("""{"error":"rate limit"}""")
            // The planner's retry after the Retry-After wait is also rate limited. Only this second 429 fails over.
            llmQueue += MockResponse().setResponseCode(429).addHeader("Retry-After", "45").setBody("""{"error":"rate limit"}""")
            llmQueue += MockResponse().setResponseCode(503).setBody("""{"error":"overloaded"}""")
            llmQueue += MockResponse().setResponseCode(200).setBody("""{"choices":[]}""")
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write RetryOk.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"RetryOk.kt","content":"fun ok() = 1\n"}"""))

            val job =
                runRunnerJob(
                    jobId = "job-llm-retry-ok",
                    includeCritic = false,
                    enableCriticReview = false,
                    retrySleeper = { sleepDelays += it },
                )
            assertEquals("completed", job.status)
            // B5: the planner's first 429 (Retry-After 45s, within the 90s cap) is waited out once on the same model.
            // A second 429 then fails over. The 503 and empty-choices retries follow on the failover model. The 429 cap is still covered by resolveLlmRetryDelayMs above.
            assertEquals(listOf(45_000L, 2_000L, 5_000L), sleepDelays.toList())
            val planner429Failover = job.events.filter { it.type == "model_budget_routed" }.map { org.json.JSONObject(it.data) }
            assertTrue(planner429Failover.any { it.optString("reason") == "instant_failover_429" && it.optString("role") == "planner" })
            val retryEvents = job.events.filter { it.type == "llm_retry" }
            // The Retry-After wait, the 503 retry and the empty-choices retry.
            assertEquals(3, retryEvents.size)
            assertTrue(retryEvents.none { it.terminal })

            // Transient socket disconnect/IOException retries up to 3 times with 2s->5s->12s and recovers
            sleepDelays.clear()
            recordedLlmRequests.clear()
            llmQueue.clear()
            writtenPaths.clear() // fresh worktree for the next job
            llmQueue += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
            llmQueue += MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: write NetRecover.kt"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"NetRecover.kt","content":"fun net() = 1\n"}"""))

            val netJob =
                runRunnerJob(
                    jobId = "job-llm-net-retry",
                    includeCritic = false,
                    enableCriticReview = false,
                    retrySleeper = { sleepDelays += it },
                )
            assertEquals("completed", netJob.status)
            assertEquals(listOf(2_000L, 5_000L), sleepDelays.toList())

            // Non-transient auth errors (401 and 403) MUST NOT retry (1 request per worker attempt: outer + inner fallback)
            for (authCode in listOf(401, 403)) {
                sleepDelays.clear()
                recordedLlmRequests.clear()
                llmQueue.clear()
                llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: edit File.kt"))
                llmQueue += MockResponse().setResponseCode(authCode).setBody("""{"error":"forbidden"}""")
                llmQueue += MockResponse().setResponseCode(authCode).setBody("""{"error":"forbidden"}""")
                val err =
                    runCatching {
                        runRunnerJob(
                            jobId = "job-auth-$authCode",
                            includeCritic = false,
                            enableCriticReview = false,
                            retrySleeper = { sleepDelays += it },
                        )
                    }.exceptionOrNull()
                assertTrue("HTTP $authCode should fail with IOException: $err", err is IOException)
                assertTrue(err!!.message.orEmpty().contains("LLM HTTP $authCode"))
                assertEquals("HTTP $authCode must not retry (delays=$sleepDelays)", 0, sleepDelays.size)
                assertEquals("HTTP $authCode must make 1 planner + 1 outer + 1 inner request (zero retries)", 3, recordedLlmRequests.size)
            }
        }

    @Test
    fun fix12_perMirrorReentrantLockSerializesConcurrentOperationsOnSameMirror() {
        val activeSameMirror = AtomicInteger(0)
        val maxConcurrentSameMirror = AtomicInteger(0)
        val mirrorA = File(workRoot, "Tessera-mirror.git")
        val mirrorB = File(workRoot, "Other-mirror.git")
        assertNotEquals(VpsLocalTools.mirrorLockFor(mirrorA), VpsLocalTools.mirrorLockFor(mirrorB))

        val threadCount = 6
        val pool = Executors.newFixedThreadPool(threadCount)
        val ready = CountDownLatch(threadCount)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threadCount)
        val errors = CopyOnWriteArrayList<Throwable>()

        try {
            repeat(threadCount) { idx ->
                pool.execute {
                    ready.countDown()
                    go.await(5, TimeUnit.SECONDS)
                    runCatching {
                        val jobRoot = File(workRoot, "concurrent-job-$idx").apply { mkdirs() }
                        val tools =
                            VpsLocalTools(
                                root = jobRoot,
                                commandRunner = { args, _ ->
                                    if (args.contains("clone") || args.contains("fetch") || args.contains("worktree")) {
                                        val cur = activeSameMirror.incrementAndGet()
                                        maxConcurrentSameMirror.accumulateAndGet(cur, ::maxOf)
                                        Thread.sleep(25L)
                                        activeSameMirror.decrementAndGet()
                                    }
                                    VpsLocalTools.CommandResult(0, "")
                                },
                                envProvider = { null },
                            )
                        tools.prepareWorktree("Suarez1907/Tessera", "main", "", targetBranch = "fix/concurrent-$idx")
                    }.onFailure { errors += it }
                    done.countDown()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(15, TimeUnit.SECONDS))
            assertTrue("Unexpected concurrency errors: $errors", errors.isEmpty())
            assertEquals("Same mirror ops must never overlap", 1, maxConcurrentSameMirror.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun fix13_vpsJobRegistryCapsTerminalJobsAt50WhilePreservingAllActiveJobs() {
        val registry = VpsJobRegistry()
        val dummySpec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "fix/registry-cap",
                prompt = "test",
            )

        val activeIds = (1..5).map { "active-$it" }
        activeIds.forEach { registry.create(dummySpec, it) }

        for (i in 1..65) {
            val id = "term-${i.toString().padStart(2, '0')}"
            val job = registry.create(dummySpec, id)
            registry.finish(job, if (i % 2 == 0) "completed" else "error")
        }

        assertEquals(5, registry.activeJobCount())
        assertEquals(VpsJobRegistry.MAX_TERMINAL_JOBS, registry.jobs.values.count { it.terminal })
        assertEquals(5 + VpsJobRegistry.MAX_TERMINAL_JOBS, registry.jobs.size)
        for (activeId in activeIds) {
            assertTrue("Active job $activeId must never be evicted", registry.jobs.containsKey(activeId))
        }
        for (oldIdx in 1..15) {
            val evictedId = "term-${oldIdx.toString().padStart(2, '0')}"
            assertNull("Oldest terminal job $evictedId must be evicted", registry.jobs[evictedId])
        }
        for (recentIdx in 16..65) {
            val keptId = "term-${recentIdx.toString().padStart(2, '0')}"
            assertNotNull("Recent terminal job $keptId must be kept", registry.jobs[keptId])
        }
    }

    @Test
    fun fix14_http400StripsUnsupportedReasoningEffortAndTemperatureAndRetriesOnce() =
        runBlocking {
            // 1) HTTP 400 rejecting reasoning_effort strips reasoning_effort (keeps temperature) and succeeds
            llmQueue +=
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"Unsupported parameter: 'reasoning_effort' is not supported"}}""")
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: ok without reasoning_effort"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"NoEffort.kt","content":"fun f() = 1\n"}"""))

            val jobNoEffort =
                runRunnerJob(
                    jobId = "job-400-reasoning-effort",
                    includeCritic = false,
                    enableCriticReview = false,
                )
            assertEquals("completed", jobNoEffort.status)
            assertEquals(3, recordedLlmRequests.size)
            val firstReq = JSONObject(recordedLlmRequests[0].body.readUtf8())
            val retryReq = JSONObject(recordedLlmRequests[1].body.readUtf8())
            assertTrue(firstReq.has("reasoning_effort"))
            assertFalse("reasoning_effort should be stripped after HTTP 400", retryReq.has("reasoning_effort"))

            // 2) HTTP 400 rejecting temperature strips temperature and succeeds
            recordedLlmRequests.clear()
            llmQueue.clear()
            llmQueue +=
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"'temperature' is not supported with this model"}}""")
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: ok without temperature"))
            llmQueue +=
                MockResponse()
                    .setResponseCode(
                        200,
                    ).setBody(workerDoneJson("write_file", """{"path":"NoTemp.kt","content":"fun t() = 2\n"}"""))

            val jobNoTemp =
                runRunnerJob(
                    jobId = "job-400-temperature",
                    includeCritic = false,
                    enableCriticReview = false,
                )
            assertEquals("completed", jobNoTemp.status)
            val firstTempReq = JSONObject(recordedLlmRequests[0].body.readUtf8())
            val retryTempReq = JSONObject(recordedLlmRequests[1].body.readUtf8())
            assertTrue(firstTempReq.has("temperature"))
            assertFalse("temperature should be stripped after HTTP 400", retryTempReq.has("temperature"))
            assertTrue("reasoning_effort should remain when only temperature rejected", retryTempReq.has("reasoning_effort"))

            // 3) Unrelated HTTP 400 on worker (outer+inner) does NOT retry each call
            recordedLlmRequests.clear()
            llmQueue.clear()
            llmQueue += MockResponse().setResponseCode(200).setBody(textChatJson("Plan: ok"))
            llmQueue += MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Invalid messages array"}}""")
            llmQueue += MockResponse().setResponseCode(400).setBody("""{"error":{"message":"Invalid messages array"}}""")
            val unrelatedErr =
                runCatching {
                    runRunnerJob(
                        jobId = "job-400-unrelated",
                        includeCritic = false,
                        enableCriticReview = false,
                    )
                }.exceptionOrNull()
            assertTrue(unrelatedErr is IOException)
            assertEquals(3, recordedLlmRequests.size)
        }

    private suspend fun runRunnerJob(
        jobId: String,
        githubToken: String = "ghp_runner_test_token_123456",
        waitForCi: Boolean = false,
        includeCritic: Boolean = false,
        enableCriticReview: Boolean = false,
        maxCriticCycles: Int = 1,
        maxWorkerTurns: Int = 4,
        ciWatcher: VpsGitHubCiWatcher? = null,
        envProvider: (String) -> String? = { null },
        toolLookup: (String) -> Boolean = { false },
        gitRunnerOverride: ((List<String>, File) -> VpsLocalTools.CommandResult)? = null,
        retrySleeper: suspend (Long) -> Unit = { },
    ): VpsJobRegistry.Job {
        val baseUrl = llm.url("/v1").toString().trimEnd('/')
        val apiBase = github.url("/").toString().trimEnd('/')
        val bindings =
            buildList {
                add(VpsModelBinding("planner", "openai", "planner-m", baseUrl, "sk-plan-key", locked = true))
                add(VpsModelBinding("implementer", "openai", "gpt-5.4", baseUrl, "sk-work-key"))
                if (includeCritic) add(VpsModelBinding("critic", "openai", "critic-m", baseUrl, "sk-crit-key"))
            }
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "fix/$jobId",
                prompt = "Run bulletproof completion test for $jobId",
                bindings = bindings,
                githubToken = githubToken,
                apiKey = "sk-fallback-key",
                baseUrl = baseUrl,
                model = "gpt-5.4",
                maxWorkerTurns = maxWorkerTurns,
                autoRebase = false,
                waitForCi = waitForCi,
                enableCriticReview = enableCriticReview,
                maxCriticReviewCycles = maxCriticCycles,
                branchPrefix = "fix/",
            )
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = workRoot,
                gradleTask = "testDebugUnitTest",
                maxWorkerTurns = maxWorkerTurns,
                githubApiBase = apiBase,
                envProvider = envProvider,
                ciWatcher = ciWatcher,
                pacingSleeper = { },
                toolsFactory = { _, dir ->
                    dir.mkdirs()
                    if (waitForCi) {
                        File(dir, ".github/workflows").mkdirs()
                        File(dir, ".github/workflows/ci.yml").writeText("name: CI\non: [pull_request]\n")
                    }
                    markKtlintEnforced(dir)
                    VpsLocalTools(
                        root = dir,
                        commandRunner = { args, wd ->
                            gitRunnerOverride?.invoke(args, wd) ?: defaultMockGit(args)
                        },
                        gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                        githubApiBase = apiBase,
                        envProvider = envProvider,
                        toolLookup = toolLookup,
                    )
                },
                retrySleeper = retrySleeper,
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, jobId)
        runner.run(VpsJobContext(job, registry))
        return job
    }

    private fun defaultMockGit(args: List<String>): VpsLocalTools.CommandResult =
        when {
            args.getOrNull(1) == "rev-parse" -> VpsLocalTools.CommandResult(0, "0123456789abcdef0123456789abcdef01234567\n")
            args.getOrNull(1) == "diff" && args.contains("--name-only") -> FakeWorkerChanges.commandResult(args, writtenPaths)
            // A real change, so the pre-Critic guard sees a non-empty diff and the Critic runs as the test expects.
            args.getOrNull(1) == "diff" ->
                VpsLocalTools.CommandResult(
                    0,
                    "diff --git a/vps-runner/A.kt b/vps-runner/A.kt\n--- a/vps-runner/A.kt\n+++ b/vps-runner/A.kt\n" +
                        "@@ -1 +1 @@\n-fun a() = 1\n+fun a() = 2\n",
                )
            args.getOrNull(1) == "status" -> VpsLocalTools.CommandResult(0, "")
            else -> VpsLocalTools.CommandResult(0, "")
        }

    private fun textChatJson(content: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", content),
                    ),
                ),
            ).put(
                "usage",
                JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20),
            ).toString()

    private fun workerDoneJson(
        tool: String,
        argsJson: String,
    ): String {
        val action = JSONObject(argsJson).put("tool", tool)
        val payload =
            JSONObject()
                .put("summary", "done")
                .put("done", true)
                .put("actions", JSONArray().put(action))
        return textChatJson(payload.toString())
    }

    private fun criticChatJson(
        verdict: String,
        severity: String = "LOW",
        file: String = "Sample.kt",
        issue: String = "",
        fix: String = "",
    ): String {
        val findings = JSONArray()
        if (issue.isNotBlank()) {
            findings.put(
                JSONObject()
                    .put("severity", severity)
                    .put("file", file)
                    .put("issue", issue)
                    .put("fix", fix),
            )
        }
        val payload = JSONObject().put("verdict", verdict).put("findings", findings).toString()
        return textChatJson(payload)
    }
}
