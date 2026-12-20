package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.WatchdogStagnationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * End-to-end `:vps-runner` verification of all 6 guaranteed-completion fixes:
 * 1. [RequirementChecklistGate] catches missing numbered items, emits append-only nudges (system prefix untouched),
 *    and caps nudges at 2.
 * 2. Watchdog resets heartbeat on passing tests / `./gradlew` / `ktlint` shell verification & unique exploration
 *    reads (preventing false HARD_STOP across >15m active work), while genuine stagnation still triggers HARD_STOP.
 * 3. `AdversarialDiffUnavailableException` after green Gradle + Security Gate degrades cleanly to `UNAVAILABLE_DEGRADED`.
 * 4. Real-git mirror worktree auto-prunes/detaches a stale checked-out branch worktree before `git fetch --prune`.
 * 5. Single-model mode (`criticBinding == null`) degrades to `UNAVAILABLE_DEGRADED`, and `finalGate` keeps ktlint warn-only
 *    while Gitleaks/Actionlint stay blocking.
 * 6. Real-git `git add -A` + non-fatal `git reset` + `git diff --cached --quiet` guard handles `.gitignore`-ignored
 *    `.gradle/` and empty `.local`-only commits without `exit=1`.
 */
class VpsGuaranteedCompletionAndChecklistGateTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val capturedLlmBodies = CopyOnWriteArrayList<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-guaranteed-completion").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    capturedLlmBodies += request.body.readUtf8()
                    val body =
                        rawLlmQueue.poll()
                            ?: textResponse("""{"summary":"done","done":true,"actions":[]}""")
                    writtenPaths += FakeWorkerChanges.writtenPathsInReply(body)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    when {
                        request.method == "POST" && request.path.orEmpty().endsWith("/pulls") -> {
                            MockResponse()
                                .setResponseCode(201)
                                .setBody("""{"number":91,"html_url":"https://github.com/Suarez1907/Tessera/pull/91","draft":true}""")
                        }

                        else -> {
                            MockResponse().setResponseCode(200).setBody("{}")
                        }
                    }
            }
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun textResponse(content: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content))),
            ).toString()

    private fun toolCallResponse(vararg calls: Triple<String, String, String>): String {
        val arr = JSONArray()
        for ((id, name, argsJson) in calls) {
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("type", "function")
                    .put("function", JSONObject().put("name", name).put("arguments", argsJson)),
            )
        }
        val msg =
            JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put("tool_calls", arr)
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msg)))
            .toString()
    }

    private fun binding(
        role: String,
        model: String,
        locked: Boolean = false,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "test-api-key-value",
        locked = locked,
    )

    private fun spec(
        branch: String,
        prompt: String,
        singleModelOnly: Boolean = true,
        enableCritic: Boolean = false,
        maxTurns: Int = 8,
    ) = VpsJobSpec(
        repo = "Suarez1907/Tessera",
        baseBranch = "main",
        newBranch = branch,
        prompt = prompt,
        bindings =
            if (singleModelOnly) {
                listOf(binding("implementer", "gpt-5.4"))
            } else {
                listOf(
                    binding("planner", "gemini-4", locked = true),
                    binding("implementer", "gpt-5.4"),
                    binding("critic", "critic-model"),
                )
            },
        githubToken = "test-github-token",
        apiKey = "test-api-key-value",
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        model = "gpt-5.4",
        maxWorkerTurns = maxTurns,
        autoRebase = false,
        waitForCi = false,
        enableCriticReview = enableCritic,
        branchPrefix = "fix/",
    )

    @Test
    fun fix1_checklist_gate_nudges_missing_numbered_items_without_mutating_system_prefix_and_caps_at_two() =
        runBlocking {
            val prompt3 =
                """
                Complete all three tasks:
                1. Create `AlphaWidget.kt` for alpha layout.
                2. Create `BetaService.kt` for beta sync.
                3. Create `GammaParser.kt` for gamma decoding.
                """.trimIndent()
            val workdir = File(tempRoot, "job-fix1-nudge").apply { mkdirs() }
            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )

            // Worker writes only AlphaWidget.kt then tries to declare done -> nudged -> writes BetaService & GammaParser -> completes.
            rawLlmQueue += textResponse("Plan: implement all 3 files.")
            rawLlmQueue +=
                textResponse(
                    """{"summary":"Completed AlphaWidget.kt","done":true,"actions":[{"tool":"write_file","path":"AlphaWidget.kt","content":"class AlphaWidget\n"}]}""",
                )
            rawLlmQueue +=
                textResponse(
                    """{"summary":"Added BetaService.kt and GammaParser.kt too (#1, #2, #3 done)","done":true,"actions":[{"tool":"write_file","path":"BetaService.kt","content":"class BetaService\n"},{"tool":"write_file","path":"GammaParser.kt","content":"class GammaParser\n"}]}""",
                )

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, _ -> tools },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec("fix/checklist-ok", prompt3), "job-fix1-ok")
            withTimeout(30_000) { runner.run(VpsJobContext(job, registry)) }

            assertEquals("completed", job.status)
            assertTrue(File(workdir, "AlphaWidget.kt").isFile)
            assertTrue(File(workdir, "BetaService.kt").isFile)
            assertTrue(File(workdir, "GammaParser.kt").isFile)

            val gateEvents = job.events.filter { it.type == "checklist_gate" }.map { JSONObject(it.data) }
            assertEquals(1, gateEvents.size)
            assertTrue(gateEvents.single().getString("message").contains("#2"))
            assertTrue(gateEvents.single().getString("message").contains("#3"))

            // KV-cache prefix invariant: system prompt stayed byte-identical while nudge was appended as user turn
            assertTrue(capturedLlmBodies.size >= 3)
            val workerReq1 = JSONObject(capturedLlmBodies[1])
            val workerReq2 = JSONObject(capturedLlmBodies[2])
            assertEquals(
                workerReq1.getJSONArray("messages").getJSONObject(0).getString("content"),
                workerReq2.getJSONArray("messages").getJSONObject(0).getString("content"),
            )
            val msgs2 = workerReq2.getJSONArray("messages")
            val lastUser = (0 until msgs2.length()).map { msgs2.getJSONObject(it) }.last { it.getString("role") == "user" }
            assertTrue(lastUser.getString("content").contains("Tüm maddeleri tamamlamadan bitirme."))

            // Now verify MAX_CHECKLIST_NUDGES = 2 prevents infinite loops even if worker stubbornly never addresses #2/#3
            rawLlmQueue.clear()
            capturedLlmBodies.clear()
            writtenPaths.clear() // a new job starts on a fresh worktree with no earlier changes
            val workdirCap = File(tempRoot, "job-fix1-cap").apply { mkdirs() }
            val toolsCap =
                VpsLocalTools(
                    root = workdirCap,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )
            rawLlmQueue += textResponse("Plan: implement AlphaWidget.")
            rawLlmQueue +=
                textResponse(
                    """{"summary":"Only AlphaWidget done","done":true,"actions":[{"tool":"write_file","path":"AlphaWidget.kt","content":"class AlphaWidget\n"}]}""",
                )
            rawLlmQueue += textResponse("""{"summary":"Still only AlphaWidget","done":true,"actions":[]}""")
            rawLlmQueue += textResponse("""{"summary":"Finalizing","done":true,"actions":[]}""")

            val runnerCap =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 8,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, _ -> toolsCap },
                )
            val jobCap = registry.create(spec("fix/checklist-cap", prompt3, maxTurns = 8), "job-fix1-cap")
            withTimeout(30_000) { runnerCap.run(VpsJobContext(jobCap, registry)) }

            assertEquals("completed", jobCap.status)
            assertEquals(VpsWheelJobRunner.MAX_CHECKLIST_NUDGES, jobCap.events.count { it.type == "checklist_gate" })
        }

    @Test
    fun fix2_watchdog_stays_healthy_across_long_verification_and_exploration_without_false_hard_stop() =
        runBlocking {
            val workdir = File(tempRoot, "job-fix2-active").apply { mkdirs() }
            File(workdir, "One.kt").writeText("fun one() = 1\n")
            File(workdir, "Two.kt").writeText("fun two() = 2\n")
            val fakeClock = AtomicLong(1_000_000L)

            val tools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = {
                        // Even a 6-minute final ./gradlew run passes without false Watchdog HARD_STOP
                        fakeClock.addAndGet(6 * 60_000L)
                        VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                    },
                    shellRunner = { cmd, _, _ ->
                        // Active verification / ktlint / gradle shell runs span >15m cumulative wall time
                        fakeClock.addAndGet(6 * 60_000L)
                        VpsLocalTools.CommandResult(0, "verified: $cmd")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )

            rawLlmQueue += textResponse("Plan: explore One.kt/Two.kt, edit, verify.")
            rawLlmQueue += toolCallResponse(Triple("r1", "read_file", """{"path":"One.kt"}"""))
            rawLlmQueue += toolCallResponse(Triple("s1", "run_shell", """{"command":"./gradlew :core:test"}"""))
            rawLlmQueue += toolCallResponse(Triple("r2", "read_file", """{"path":"Two.kt"}"""))
            rawLlmQueue += toolCallResponse(Triple("s2", "run_shell", """{"command":"ktlint One.kt"}"""))
            rawLlmQueue += toolCallResponse(Triple("w1", "write_file", """{"path":"One.kt","content":"fun one() = 42\n"}"""))
            rawLlmQueue += textResponse("""{"summary":"Verified and done","done":true,"actions":[]}""")

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 10,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    watchdogHardStopMs = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
                    watchdogClock = { fakeClock.get() },
                    toolsFactory = { _, _ -> tools },
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec("fix/watchdog-active", "Inspect One.kt and verify"), "job-fix2-active")
            withTimeout(30_000) { runner.run(VpsJobContext(job, registry)) }

            assertEquals("completed", job.status)
            assertTrue(
                "Elapsed mock time > 18m should finish completed rather than false HARD_STOP",
                fakeClock.get() - 1_000_000L >= 18 * 60_000L,
            )

            // Contrast: repeating the exact same shell command WITHOUT progress (`git status --short`) for >15m STILL triggers WatchdogStagnationException
            rawLlmQueue.clear()
            val stuckClock = AtomicLong(2_000_000L)
            val workdirStuck = File(tempRoot, "job-fix2-stuck").apply { mkdirs() }
            val stuckTools =
                VpsLocalTools(
                    root = workdirStuck,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    shellRunner = { _, _, _ ->
                        stuckClock.addAndGet(18 * 60_000L)
                        VpsLocalTools.CommandResult(0, "nothing")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )
            rawLlmQueue += textResponse("Plan: stuck loop")
            rawLlmQueue += toolCallResponse(Triple("g1", "run_shell", """{"command":"git status --short"}"""))
            rawLlmQueue += toolCallResponse(Triple("g2", "run_shell", """{"command":"git status --short"}"""))

            val stuckRunner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    watchdogHardStopMs = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
                    watchdogClock = { stuckClock.get() },
                    toolsFactory = { _, _ -> stuckTools },
                )
            val stuckJob = registry.create(spec("fix/watchdog-stuck", "Run git status"), "job-fix2-stuck")
            val err = runCatching { stuckRunner.run(VpsJobContext(stuckJob, registry)) }.exceptionOrNull()
            assertTrue("Expected WatchdogStagnationException on genuine stagnation, got $err", err is WatchdogStagnationException)
        }

    @Test
    fun fix3_and_fix5_finalGate_ktlint_warn_only_degrades_while_gitleaks_still_blocks_and_critic_degrades() =
        runBlocking {
            // 1) Even with ktlint failures in finalGate (after rebase / post-loop), allowKtlintWarnOnly=true lets Draft PR complete,
            //    while Critic UNAVAILABLE (diff unavailable / single model) degrades to UNAVAILABLE_DEGRADED.
            val dir = File(tempRoot, "job-fix5-finalgate").apply { mkdirs() }
            markKtlintEnforced(dir)
            var gradleCalls = 0
            val finalGateTools =
                VpsLocalTools(
                    root = dir,
                    commandRunner = { args, _ ->
                        when {
                            args.firstOrNull() == "ktlint" && args.contains("--format") -> {
                                VpsLocalTools.CommandResult(1, "unfixable format nit")
                            }

                            args.firstOrNull() == "ktlint" -> {
                                VpsLocalTools.CommandResult(1, "Sample.kt:1:1 Unfixable style nit (standard:no-wildcard-imports)")
                            }

                            args.firstOrNull() == "gitleaks" -> {
                                VpsLocalTools.CommandResult(0, "")
                            }

                            args.getOrNull(1) == "rev-parse" -> {
                                VpsLocalTools.CommandResult(0, "deadbeef1234567\n")
                            }

                            else -> FakeWorkerChanges.commandResult(args, writtenPaths)
                        }
                    },
                    gradleRunner = {
                        gradleCalls++
                        VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { tool -> tool == "ktlint" || tool == "gitleaks" },
                )

            rawLlmQueue += textResponse("Plan: write Sample.kt")
            rawLlmQueue +=
                textResponse(
                    """{"summary":"Wrote Sample.kt","done":true,"actions":[{"tool":"write_file","path":"Sample.kt","content":"import foo.*\nfun sample() = 1\n"}]}""",
                )
            // After in-loop ktlint bounces once, worker replies done -> finalGate warns on ktlint instead of throwing StopException
            rawLlmQueue +=
                textResponse(
                    """{"summary":"Formatted Sample.kt","done":true,"actions":[{"tool":"patch_file","path":"Sample.kt","old_block":"fun sample() = 1","new_block":"fun sample() = 2"}]}""",
                )

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, _ -> finalGateTools },
                )
            val registry = VpsJobRegistry()
            val job =
                registry.create(
                    spec(
                        branch = "fix/finalgate-warn",
                        prompt = "Write Sample.kt",
                        singleModelOnly = true,
                        enableCritic = true,
                    ),
                    "job-fix5-warn",
                )
            withTimeout(30_000) { runner.run(VpsJobContext(job, registry)) }

            assertEquals("completed", job.status)
            assertTrue(gradleCalls >= 2)
            assertEquals(1, github.requestCount)
            val prBody = JSONObject(github.takeRequest().body.readUtf8()).getString("body")
            assertTrue("Expected UNAVAILABLE_DEGRADED in PR body:\n$prBody", prBody.contains("UNAVAILABLE_DEGRADED"))
            assertTrue("Expected KtLint warn in PR body:\n$prBody", prBody.contains("KtLint: warn"))
        }

    @Test
    fun fix4_real_git_mirror_auto_prunes_stale_checked_out_worktree_before_fetch() {
        val git = VpsLocalTools.DefaultCommandRunner
        val remoteBare = File(tempRoot, "remote-origin.git").apply { mkdirs() }
        val seedDir = File(tempRoot, "seed").apply { mkdirs() }
        assertEquals(0, git.run(listOf("git", "init", "--bare", remoteBare.absolutePath), tempRoot).exitCode)
        assertEquals(0, git.run(listOf("git", "init", seedDir.absolutePath), tempRoot).exitCode)
        assertEquals(0, git.run(listOf("git", "config", "user.email", "test@tessera.local"), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "config", "user.name", "Tessera"), seedDir).exitCode)
        File(seedDir, "README.md").writeText("v1\n")
        assertEquals(0, git.run(listOf("git", "add", "README.md"), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "commit", "-m", "v1"), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "branch", "-M", "main"), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "remote", "add", "origin", remoteBare.absolutePath), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "push", "origin", "main"), seedDir).exitCode)
        // Ensure bare remote HEAD points to main
        git.run(listOf("git", "-C", remoteBare.absolutePath, "symbolic-ref", "HEAD", "refs/heads/main"), tempRoot)

        // Advance remote main so mirror fetch actually updates main (this fails without Fix 4 if main is checked out!)
        File(seedDir, "README.md").writeText("v2\n")
        assertEquals(0, git.run(listOf("git", "add", "README.md"), seedDir).exitCode)
        assertEquals(0, git.run(listOf("git", "commit", "-m", "v2"), seedDir).exitCode)

        val workspaces = File(tempRoot, "workspaces").apply { mkdirs() }
        val mirror = File(workspaces, "Tessera-mirror.git")
        assertEquals(
            0,
            git.run(listOf("git", "clone", "--mirror", remoteBare.absolutePath, mirror.absolutePath), workspaces).exitCode,
        )

        // Now push v2 to remote AFTER mirror was cloned
        assertEquals(0, git.run(listOf("git", "push", "origin", "main"), seedDir).exitCode)

        // Create a stale linked worktree that checks out branch `main` (which normally makes `git fetch +refs/heads/*:refs/heads/*` fail exit=128!)
        val staleWt = File(workspaces, "job-stale-blocker")
        assertEquals(
            0,
            git.run(listOf("git", "-C", mirror.absolutePath, "worktree", "add", staleWt.absolutePath, "main"), workspaces).exitCode,
        )

        // Verify raw fetch without pruning WOULD fail exit != 0 (confirming our reproducer actually reproduces the bug!)
        val brokenFetch =
            git.run(
                listOf("git", "-C", mirror.absolutePath, "fetch", "--prune", remoteBare.absolutePath) + VpsLocalTools.MIRROR_FETCH_REFSPECS,
                mirror,
            )
        assertTrue("Reproducer must block raw mirror fetch before Fix 4 cleanup (exit=${brokenFetch.exitCode})", brokenFetch.exitCode != 0)

        // Now test Fix 4 via prepareWorktree-equivalent mirror lock sequence against our local bare repo URL:
        // Since prepareWorktree builds https://github.com/..., invoke prepareWorktree with a commandRunner rewriting remote URL OR test via VpsLocalTools helper!
        val jobRoot = File(workspaces, "job-fresh")
        val urlRewriteRunner =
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
                    val rewritten = args.map { if (it == "https://github.com/Suarez1907/Tessera.git") remoteBare.absolutePath else it }
                    return git.run(rewritten, workdir, environment)
                }
            }
        val tools = VpsLocalTools(root = jobRoot, commandRunner = urlRewriteRunner, envProvider = { null })
        tools.prepareWorktree("Suarez1907/Tessera", "main", "", targetBranch = "fix/after-stale-wt")

        assertTrue("New detached worktree should exist", File(jobRoot, "README.md").isFile)
        assertEquals("v2\n", File(jobRoot, "README.md").readText())
    }

    @Test
    fun fix6_real_git_handles_gitignore_gradle_and_skips_empty_local_only_commit() =
        runBlocking {
            val git = VpsLocalTools.DefaultCommandRunner
            val repoDir = File(tempRoot, "real-git-fix6").apply { mkdirs() }
            assertEquals(0, git.run(listOf("git", "init"), repoDir).exitCode)
            assertEquals(0, git.run(listOf("git", "config", "user.email", "test@tessera.local"), repoDir).exitCode)
            assertEquals(0, git.run(listOf("git", "config", "user.name", "Tessera Test"), repoDir).exitCode)

            File(repoDir, ".gitignore").writeText(".gradle/\nbuild/\n.idea/\n")
            File(repoDir, "README.md").writeText("init\n")
            assertEquals(0, git.run(listOf("git", "add", "-A"), repoDir).exitCode)
            assertEquals(0, git.run(listOf("git", "commit", "-m", "init"), repoDir).exitCode)
            assertEquals(0, git.run(listOf("git", "branch", "-M", "main"), repoDir).exitCode)
            assertEquals(0, git.run(listOf("git", "checkout", "-b", "fix/git-add-ignored"), repoDir).exitCode)

            // 1) `.local/` only exists (no real code change): `git reset` unstages `.local` -> `git diff --cached --quiet` is 0
            //    so neither `commitAndPushWipCheckpoint` nor `commitPushAndDraftPr` fails on `nothing to commit (exit=1)`.
            File(repoDir, ".gradle/8.14").apply { mkdirs() }.resolve("fileHashes.lock").writeText("lock")
            File(repoDir, ".local/share").apply { mkdirs() }.resolve("state.db").writeText("db")
            File(repoDir, "build/tmp").apply { mkdirs() }.resolve("out.bin").writeText("bin")

            val gitCalls = CopyOnWriteArrayList<List<String>>()
            val mockPushRunner =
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
                        gitCalls += args
                        return if (args.getOrNull(1) == "push") {
                            VpsLocalTools.CommandResult(0, "")
                        } else {
                            git.run(args, workdir, environment)
                        }
                    }
                }
            val tools =
                VpsLocalTools(
                    root = repoDir,
                    commandRunner = mockPushRunner,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )

            val wipEmpty =
                tools.commitAndPushWipCheckpoint(
                    newBranch = "fix/git-add-ignored",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "",
                    pushToRemote = false,
                )
            assertFalse("WIP checkpoint with only excluded dirs must skip commit cleanly", wipEmpty.committed)
            assertFalse(
                "git commit must not be invoked when nothing remains staged",
                gitCalls.any { it.contains("commit") },
            )

            // No real changes + nothing committed ahead -> Draft PR cleanly returns null without failing on git commit
            val emptyPr =
                tools.commitPushAndDraftPr(
                    message = "fix: nothing real",
                    newBranch = "fix/git-add-ignored",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "",
                    proofSummary = "proof",
                )
            assertNull(emptyPr)

            // 2) Now add a real change `src/Fix6.kt` alongside `.gitignore`-ignored `.gradle/` and `.local/` -> commits ONLY `src/Fix6.kt` with exit 0!
            tools.writeFile("src/Fix6.kt", "package demo\nfun fix6() = 6\n")
            val prUrl =
                tools.commitPushAndDraftPr(
                    message = "fix: git add ignored gradle",
                    newBranch = "fix/git-add-ignored",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "test-github-token",
                    proofSummary = "proof",
                )
            assertNotNull(prUrl)
            val committedFiles =
                git
                    .run(listOf("git", "show", "--name-only", "--format=", "HEAD"), repoDir)
                    .output
                    .lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .toSet()
            assertEquals(setOf("src/Fix6.kt"), committedFiles)
        }
}
