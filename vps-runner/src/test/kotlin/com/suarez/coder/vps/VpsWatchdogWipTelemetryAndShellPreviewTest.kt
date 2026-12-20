package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.WatchdogStagnationException
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class VpsWatchdogWipTelemetryAndShellPreviewTest {

    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawLlmQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-reliability-test").toFile()
        llm = MockWebServer()
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = rawLlmQueue.poll() ?: textResponse("done", 1_000L, 100L, 0L)
                writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        llm.start()
        github = MockWebServer()
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    private fun binding(role: String, model: String = "gpt-5.4", locked: Boolean = false) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "test-api-" + "key-123456",
        locked = locked,
    )

    private fun textResponse(
        content: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
    ): String = JSONObject()
        .put(
            "choices",
            JSONArray().put(
                JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)),
            ),
        )
        .put(
            "usage",
            JSONObject()
                .put("prompt_tokens", promptTokens)
                .put("completion_tokens", completionTokens)
                .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens)),
        )
        .toString()

    private fun toolCallResponse(
        callId: String,
        toolName: String,
        argumentsJson: String,
        promptTokens: Long,
        completionTokens: Long,
        cachedTokens: Long,
    ): String {
        val tc = JSONObject()
            .put("id", callId)
            .put("type", "function")
            .put("function", JSONObject().put("name", toolName).put("arguments", argumentsJson))
        return JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put("tool_calls", JSONArray().put(tc)),
                    ),
                ),
            )
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", promptTokens)
                    .put("completion_tokens", completionTokens)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", cachedTokens)),
            )
            .toString()
    }

    @Test
    fun vpsWatchdogUses15MinHardStopThresholdInsteadOf6MinFalseCutOff() {
        assertEquals(15 * 60_000L, ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS)
        assertEquals(6 * 60_000L, ExecutionWatchdog.STAGNATION_HARD_STOP_MS)

        var clockMs = 1_000_000L
        val watchdog = ExecutionWatchdog(
            hardStopStagnationMs = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
            clock = { clockMs },
        )
        clockMs += 3 * 60_000L
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.HandoffToLockedArchitect)

        // At 10 minutes idle (past the old 6m+3m limit), VPS watchdog must still stay healthy.
        clockMs += 7 * 60_000L
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.Healthy)

        // Architect handoff grace (+3m on top of 15m) triggers hard stop at 18m total idle.
        clockMs += 8 * 60_000L
        assertTrue(watchdog.evaluate() is ExecutionWatchdog.Verdict.HardStopStagnation)
    }

    @Test
    fun runShellLoopGuardDoesNotCountVerificationAndTreatsCommitAsProgress() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        repeat(10) { guard.onToolCall("run_shell", didEditFile = false, command = "rg -n foo src", exitCode = 0) }
        assertEquals(10, guard.consecutiveShellCalls)
        // Field case (job-153ad8ba4180): a full test run and a commit were counted as exploration.
        guard.onToolCall("run_shell", didEditFile = false, command = "cargo test --all", exitCode = 0)
        guard.onToolCall("run_shell", didEditFile = false, command = "cd core && ./gradlew :core:test", exitCode = 0)
        assertEquals(10, guard.consecutiveShellCalls)
        val commit = guard.onToolCall("run_shell", didEditFile = false, command = "git add -A && git commit -m wip", exitCode = 0)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, commit.action)
        assertEquals(0, guard.consecutiveShellCalls)
        // "nothing to commit" (exit 1) is not progress.
        guard.onToolCall("run_shell", didEditFile = false, command = "ls", exitCode = 0)
        guard.onToolCall("run_shell", didEditFile = false, command = "git commit -m again", exitCode = 1)
        assertEquals(2, guard.consecutiveShellCalls)
    }

    @Test
    fun runShellLoopGuardNeverCountsBuildRunsAndIgnoresLogRedirects() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard(threshold = 12, hardStopThreshold = 24)
        repeat(30) { guard.onToolCall("run_shell", didEditFile = false, command = "cargo build", exitCode = 101) }
        assertEquals(0, guard.consecutiveShellCalls)
        guard.onToolCall("run_shell", didEditFile = false, command = "rg foo > /tmp/hits.txt 2>&1", exitCode = 0)
        guard.onToolCall("run_shell", didEditFile = false, command = "cat a.txt > /dev/null", exitCode = 0)
        assertEquals(2, guard.consecutiveShellCalls)
        guard.onToolCall("run_shell", didEditFile = false, command = "printf 'x' > src/new.rs", exitCode = 0)
        assertEquals(0, guard.consecutiveShellCalls)
    }

    @Test
    fun runShellLoopGuardNeverCountsGradleOrTestRunsTowardSteerOrHardStop() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        val verifyCommands =
            listOf(
                "./gradlew :vps-runner:test",
                "cd vps-runner && gradle test --tests Foo",
                "cargo test -q",
                "npm test",
                "pytest -x",
                "./gradlew test && echo ok",
            )
        repeat(40) { i ->
            val decision = guard.onToolCall("run_shell", didEditFile = false, command = verifyCommands[i % verifyCommands.size], exitCode = 0)
            assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, decision.action)
        }
        assertEquals(0, guard.consecutiveShellCalls)

        // Exploration still counts, and the steer comes at 12 exploration calls, not 12 calls in total.
        repeat(11) { guard.onToolCall("run_shell", didEditFile = false, command = "rg -n foo src", exitCode = 0) }
        assertEquals(11, guard.consecutiveShellCalls)
        val twelfth = guard.onToolCall("run_shell", didEditFile = false, command = "rg -n foo src", exitCode = 0)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.STEER, twelfth.action)
        assertEquals(12, twelfth.count)
    }


    @Test
    fun runShellLoopGuardResetsWhenSameCommandChangesExitCode() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        repeat(4) { guard.onToolCall("run_shell", didEditFile = false, command = "grep -c TODO a.rs", exitCode = 0) }
        assertEquals(4, guard.consecutiveShellCalls)
        guard.onToolCall("run_shell", didEditFile = false, command = "grep -c TODO a.rs", exitCode = 1)
        assertEquals(0, guard.consecutiveShellCalls)
    }

    @Test
    fun runShellLoopGuardSteersAt12CallsResetsOnEditAndIgnoresReadOnlyCalls() {
        val guard = VpsWheelJobRunner.RunShellLoopGuard()
        repeat(11) { idx ->
            val d = guard.onToolCall("run_shell", didEditFile = false)
            assertEquals("Step ${idx + 1} should not trigger yet", VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, d.action)
        }
        // read_file does not reset consecutive run_shell count
        assertEquals(
            VpsWheelJobRunner.RunShellLoopGuard.Action.NONE,
            guard.onToolCall("read_file", didEditFile = false).action,
        )
        assertEquals(11, guard.consecutiveShellCalls)

        val d12 = guard.onToolCall("run_shell", didEditFile = false)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.STEER, d12.action)
        assertEquals(12, d12.count)
        assertTrue(d12.message.contains("12"))
        assertTrue(d12.message.contains("run_shell"))

        // patch_file resets counter cleanly
        val reset = guard.onToolCall("patch_file", didEditFile = true)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.NONE, reset.action)
        assertEquals(0, guard.consecutiveShellCalls)

        // Re-running up to 24 triggers HARD_STOP
        repeat(23) { guard.onToolCall("run_shell", didEditFile = false) }
        val hard = guard.onToolCall("run_shell", didEditFile = false)
        assertEquals(VpsWheelJobRunner.RunShellLoopGuard.Action.HARD_STOP, hard.action)
        assertEquals(24, hard.count)
    }

    @Test
    fun twelveConsecutiveRunShellCallsInjectSystemSteeringAndShowShellPreviews() = runBlocking {
        val workdir = File(tempRoot, "job-shell-breaker").apply { mkdirs() }
        File(workdir, "Demo.kt").writeText("fun demo() = 1\n")

        rawLlmQueue += textResponse("Plan: inspect then patch Demo.kt.", 1_000L, 100L, 0L)
        // Turns 1..12: 12 consecutive run_shell calls (each advancing without editing files)
        for (i in 1..12) {
            rawLlmQueue += toolCallResponse(
                callId = "call_sh_$i",
                toolName = "run_shell",
                argumentsJson = JSONObject().put("command", "git status --short && echo step=$i").toString(),
                promptTokens = 2_000L,
                completionTokens = 40L,
                cachedTokens = 1_600L,
            )
        }
        // Turn 13: model sees steering message and patches Demo.kt
        rawLlmQueue += toolCallResponse(
            callId = "call_patch_final",
            toolName = "patch_file",
            argumentsJson = JSONObject()
                .put("path", "Demo.kt")
                .put("old_block", "fun demo() = 1")
                .put("new_block", "fun demo() = 2")
                .toString(),
            promptTokens = 2_400L,
            completionTokens = 60L,
            cachedTokens = 1_800L,
        )
        // Turn 14: finish
        rawLlmQueue += textResponse("Demo.kt patched cleanly.", 2_500L, 40L, 2_000L)

        github.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"number":9,"html_url":"https://github.com/Suarez1907/Tessera/pull/9","draft":true}"""),
        )

        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 20,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, dir ->
                VpsLocalTools(
                    root = dir,
                    commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    shellRunner = { _, _, _ -> VpsLocalTools.CommandResult(0, "clean") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                )
            },
        )
        val spec = VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "fix/shell-loop-test",
            prompt = "Fix Demo.kt",
            enableCriticReview = false,
            bindings = listOf(binding("planner", "gpt-5.4", locked = true), binding("implementer", "gpt-5.4")),
            githubToken = "ghp_" + "ShellBreaker" + "Token1234",
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-shell-breaker")
        runner.run(VpsJobContext(job, registry))

        assertEquals("completed", job.status)
        val loopBreakerEvents = job.events.filter { it.type == "loop_breaker" }
        assertEquals(1, loopBreakerEvents.size)
        assertEquals(12, JSONObject(loopBreakerEvents.single().data).getInt("count"))

        val firstShellToolMsg = JSONObject(job.events.first { it.type == "tool" }.data).getString("message")
        assertTrue("Expected command preview in tool message: $firstShellToolMsg", firstShellToolMsg.startsWith("Adım 1 · run_shell(git status --short"))

        // Verify Turn 13 LLM request contains the injected loop-breaker steering message
        val reqs = mutableListOf<RecordedRequest>()
        while (true) reqs += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        // Planner (1) + 12 shell turns + Turn 13 (patch) + Turn 14 (done) = 15
        assertEquals(15, reqs.size)
        val turn13Body = JSONObject(reqs[13].body.readUtf8())
        val msgs = turn13Body.getJSONArray("messages")
        val steeringFound = (0 until msgs.length()).any { i ->
            val m = msgs.getJSONObject(i)
            m.optString("role") == "user" && m.optString("content").contains(VpsWheelJobRunner.RUN_SHELL_LOOP_BREAKER_PREFIX)
        }
        assertTrue("Expected loop-breaker steering message injected before turn 13", steeringFound)
    }

    @Test
    fun formatToolMessageShowsRedactedShellPreviewAndExtractsRealGradleRootCause() {
        val secretFixture = "tok_" + "InlineSecret999"
        val redacted = VpsWheelJobRunner.formatToolMessage(
            12,
            "run_shell",
            "GITHUB_TOKEN=$secretFixture git status --short --branch && ./gradlew :vps-runner:test",
        )
        assertTrue(redacted.startsWith("Adım 12 · run_shell("))
        assertTrue(redacted.endsWith(")"))
        assertFalse("Must redact inline env secret: $redacted", redacted.contains(secretFixture))
        val previewInside = redacted.substringAfter("run_shell(").substringBeforeLast(")")
        assertTrue("Shell preview must stay <= 42 chars, was ${previewInside.length}: $previewInside", previewInside.length <= 42)
        assertTrue(previewInside.contains("GITHUB_TOKEN=***REDACTED***"))

        assertEquals(
            "Adım 12 · run_shell(git status --short)",
            VpsWheelJobRunner.formatToolMessage(12, "run_shell", "git status --short"),
        )

        val noisyGradle = """
            To honour the JVM settings for this build a single-use Daemon process will be forked.
            > Task :core:compileKotlin UP-TO-DATE
            > Task :core:processResources NO-SOURCE
            > Task :vps-runner:compileTestJava SKIPPED
            > Task :vps-runner:test UP-TO-DATE
            > Task :app:compileDebugKotlin
            e: file:///workspace/app/Main.kt:42:9 Unresolved reference: brokenSymbol
            java.lang.AssertionError: expected true but was false
            com.suarez.coder.SampleTest > myTest FAILED
            > Task :app:testDebugUnitTest FAILED
            FAILURE: Build failed with an exception.
        """.trimIndent()

        val rootCause = VpsWheelJobRunner.extractGradleRootCause(noisyGradle)
        assertFalse("UP-TO-DATE noise must be filtered out: $rootCause", rootCause.contains("UP-TO-DATE"))
        assertFalse("SKIPPED noise must be filtered out: $rootCause", rootCause.contains("SKIPPED"))
        assertFalse("NO-SOURCE noise must be filtered out: $rootCause", rootCause.contains("NO-SOURCE"))
        assertTrue("Compiler error expected: $rootCause", rootCause.contains("e: file:///workspace/app/Main.kt:42:9"))

        val w = ExecutionWatchdog()
        w.recordFailure(noisyGradle)
        assertTrue(w.lastObservedError.contains("Unresolved reference: brokenSymbol"))
        assertFalse(w.lastObservedError.contains("UP-TO-DATE"))

        val lineOnlyFailed = """
            > Task :core:compileKotlin UP-TO-DATE
            > Task :app:processDebugResources SKIPPED
            com.suarez.coder.DemoTest > shouldPass FAILED
        """.trimIndent()
        val onlyFailedCause = VpsWheelJobRunner.extractGradleRootCause(lineOnlyFailed)
        assertEquals("com.suarez.coder.DemoTest > shouldPass FAILED", onlyFailedCause)
    }

    @Test
    fun hardStopFlushesTelemetryAndPushesCleanWipCheckpointToFeatureBranch() = runBlocking {
        val workdir = File(tempRoot, "job-hard-stop-wip").apply { mkdirs() }
        val gitCommands = CopyOnWriteArrayList<List<String>>()
        val pushEnvs = CopyOnWriteArrayList<Map<String, String>>()
        val fakeClock = AtomicLong(1_000_000L)
        val ghToken = "ghp_" + "WipPushAuth" + "Token9876"

        // Planner advances clock 30s; turn 1 edits DraftFix.kt and reads; turn 2 triggers 15m Watchdog HARD_STOP
        rawLlmQueue += textResponse("Plan: edit DraftFix.kt", 10_000L, 400L, 5_000L)
        rawLlmQueue += toolCallResponse(
            callId = "call_write_1",
            toolName = "write_file",
            argumentsJson = JSONObject().put("path", "DraftFix.kt").put("content", "fun wip() = 42\n").toString(),
            promptTokens = 12_000L,
            completionTokens = 300L,
            cachedTokens = 8_000L,
        )
        rawLlmQueue += toolCallResponse(
            callId = "call_sh_stuck",
            toolName = "run_shell",
            argumentsJson = JSONObject().put("command", "git status --short").toString(),
            promptTokens = 14_000L,
            completionTokens = 200L,
            cachedTokens = 10_000L,
        )

        var plannerReturned = false
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 10,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
            watchdogClock = { fakeClock.get() },
            toolsFactory = { _, dir ->
                val cmdRunner = object : VpsLocalTools.CommandRunner {
                    override fun run(args: List<String>, workdir: File): VpsLocalTools.CommandResult =
                        run(args, workdir, emptyMap())

                    override fun run(
                        args: List<String>,
                        workdir: File,
                        environment: Map<String, String>,
                    ): VpsLocalTools.CommandResult {
                        gitCommands += args
                        if (args.contains("push")) pushEnvs += environment
                        return when {
                            args.firstOrNull() == "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                            args.getOrNull(1) == "rev-parse" -> VpsLocalTools.CommandResult(0, "deadbeef1234567890abcdef1234567890abcdef\n")
                            else -> VpsLocalTools.CommandResult(0, "")
                        }
                    }
                }
                VpsLocalTools(
                    root = dir,
                    commandRunner = cmdRunner,
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    shellRunner = { _, _, _ ->
                        // Advance clock 18 minutes right after worker runs a shell command -> next turn triggers HARD_STOP
                        if (plannerReturned) fakeClock.addAndGet(18 * 60_000L)
                        VpsLocalTools.CommandResult(0, "done")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { it == "gitleaks" },
                )
            },
        )
        // Advance 25s on planner completion cleanly via dispatcher hook isn't needed; turn 1 + shell advances clock 18m:
        plannerReturned = true

        val spec = VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "fix/wip-resume-branch",
            prompt = "Implement wip()",
            enableCriticReview = false,
            pushWipCheckpoint = true,
            bindings = listOf(binding("planner", "gpt-5.4", locked = true), binding("implementer", "gpt-5.4")),
            githubToken = ghToken,
        )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-hard-stop-wip")

        val thrown = runCatching { runner.run(VpsJobContext(job, registry)) }.exceptionOrNull()
        assertTrue("Expected WatchdogStagnationException, got $thrown", thrown is WatchdogStagnationException)

        // 1) WIP commit + push happened on fix/wip-resume-branch (NEVER main/master) using env-scoped auth
        val wipCommit = gitCommands.firstOrNull { it.contains("commit") }
        assertNotNull("Expected WIP commit", wipCommit)
        assertTrue(wipCommit!!.contains(VpsLocalTools.WIP_CHECKPOINT_COMMIT_MESSAGE))

        val wipPush = gitCommands.firstOrNull { it.contains("push") }
        assertNotNull("Expected WIP push", wipPush)
        assertTrue(wipPush!!.contains("HEAD:refs/heads/fix/wip-resume-branch"))
        assertFalse(gitCommands.any { args -> args.any { it.contains(":refs/heads/main") || it.contains(":refs/heads/master") } })
        assertTrue(wipPush.none { it.contains(ghToken) })
        val expectedAuth = "AUTHORIZATION: basic " + Base64.getEncoder().encodeToString("x-access-token:$ghToken".toByteArray())
        assertEquals(expectedAuth, pushEnvs.single()["GIT_CONFIG_VALUE_0"])

        // 2) Telemetry event was flushed BEFORE terminal event with non-zero duration, tokens, cost
        val telemetryEvent = job.events.firstOrNull { it.type == "telemetry" }
        assertNotNull("Expected telemetry SSE event on HARD_STOP", telemetryEvent)
        val telJson = JSONObject(telemetryEvent!!.data)
        assertTrue("Expected >= 18m durationMs, got ${telJson.getLong("durationMs")}", telJson.getLong("durationMs") >= 18 * 60_000L)
        assertEquals(36_000L, telJson.getLong("inputTokens"))
        assertEquals(900L, telJson.getLong("outputTokens"))
        assertEquals(23_000L, telJson.getLong("cachedTokens"))
        assertTrue("Expected positive estimatedUsd on paid model, got ${telJson.getDouble("estimatedUsd")}", telJson.getDouble("estimatedUsd") > 0.0)

        // 3) Terminal hard_stop event contains WIP branch, file list, duration/tokens/cost & concise footer
        val terminal = job.events.last()
        assertTrue(terminal.terminal)
        assertEquals("hard_stop", terminal.type)
        val errPayload = JSONObject(terminal.data)
        assertTrue(errPayload.getBoolean("wipCheckpointCommitted"))
        assertTrue(errPayload.getBoolean("wipCheckpointPushed"))
        assertEquals("fix/wip-resume-branch", errPayload.getString("wipBranch"))
        val msg = errPayload.getString("message")
        assertTrue("Expected pushed WIP branch in message: $msg", msg.contains("fix/wip-resume-branch"))
        assertTrue("Expected changed file DraftFix.kt in message: $msg", msg.contains("DraftFix.kt"))
        assertTrue("Expected telemetry footer in message: $msg", msg.contains("18dk") && msg.contains("$"))

        // 4) job_summary carries a Turkish failure summary that points at the pushed WIP branch
        val summaryEvent = job.events.firstOrNull { it.type == "job_summary" }
        assertNotNull("Expected job_summary event on HARD_STOP", summaryEvent)
        val failure = JSONObject(summaryEvent!!.data).optJSONObject("failureSummary")
        assertNotNull("Expected failureSummary in job_summary: ${summaryEvent.data}", failure)
        assertTrue(failure!!.getString("paragraph").startsWith("İş 'hard_stop' ile bitti"))
        assertTrue("Expected WIP resume hint: $failure", failure.getString("nextStep").contains("WIP dalından"))
        assertTrue("Expected WIP branch in paragraph: $failure", failure.getString("paragraph").contains("fix/wip-resume-branch"))
        assertTrue(failure.getBoolean("resumable"))
        assertFalse("Token must not leak into summary", summaryEvent.data.contains(ghToken))
    }

    @Test
    fun hardStopCommitsLocalWipCheckpointWithoutRemotePushByDefault() = runBlocking {
        File(tempRoot, "job-hard-stop-local-wip").apply { mkdirs() }
        val gitCommands = CopyOnWriteArrayList<List<String>>()
        val fakeClock = AtomicLong(2_000_000L)
        val ghToken = "ghp_" + "WipLocalOnly" + "Token4321"

        rawLlmQueue += textResponse("Plan: edit LocalWip.kt", 4_000L, 120L, 0L)
        rawLlmQueue += toolCallResponse(
            callId = "call_write_local",
            toolName = "write_file",
            argumentsJson = JSONObject().put("path", "LocalWip.kt").put("content", "fun localWip() = 7\n").toString(),
            promptTokens = 5_000L,
            completionTokens = 100L,
            cachedTokens = 2_000L,
        )
        rawLlmQueue += toolCallResponse(
            callId = "call_sh_local",
            toolName = "run_shell",
            argumentsJson = JSONObject().put("command", "git status --short").toString(),
            promptTokens = 6_000L,
            completionTokens = 80L,
            cachedTokens = 3_000L,
        )

        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            gradleTask = "testDebugUnitTest",
            maxWorkerTurns = 8,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            watchdogHardStopMs = ExecutionWatchdog.VPS_STAGNATION_HARD_STOP_MS,
            watchdogClock = { fakeClock.get() },
            toolsFactory = { _, dir ->
                VpsLocalTools(
                    root = dir,
                    commandRunner = { args, _ ->
                        gitCommands += args
                        when {
                            args.firstOrNull() == "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                            args.getOrNull(1) == "rev-parse" -> VpsLocalTools.CommandResult(0, "cafe1234567890abcdef1234567890abcdef1234\n")
                            else -> VpsLocalTools.CommandResult(0, "")
                        }
                    },
                    gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                    shellRunner = { _, _, _ ->
                        fakeClock.addAndGet(18 * 60_000L)
                        VpsLocalTools.CommandResult(0, "done")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { it == "gitleaks" },
                )
            },
        )

        val spec = VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "fix/local-wip-default",
            prompt = "Implement localWip()",
            enableCriticReview = false,
            bindings = listOf(binding("planner", "gpt-5.4", locked = true), binding("implementer", "gpt-5.4")),
            githubToken = ghToken,
        )
        assertFalse("Remote WIP push must default to false", spec.pushWipCheckpoint)
        val registry = VpsJobRegistry()
        val job = registry.create(spec, "job-hard-stop-local-wip")

        val thrown = runCatching { runner.run(VpsJobContext(job, registry)) }.exceptionOrNull()
        assertTrue("Expected WatchdogStagnationException, got $thrown", thrown is WatchdogStagnationException)

        assertTrue("Local WIP commit must happen by default", gitCommands.any { it.contains("commit") })
        assertFalse("Remote git push must NOT run by default", gitCommands.any { it.contains("push") })

        val terminal = JSONObject(job.events.last { it.terminal }.data)
        assertTrue(terminal.getBoolean("wipCheckpointCommitted"))
        assertFalse(terminal.getBoolean("wipCheckpointPushed"))
        assertEquals("fix/local-wip-default", terminal.getString("wipBranch"))
        assertTrue(terminal.getString("message").contains("Yerel WIP Checkpoint"))
    }

    @Test
    fun wipCheckpointStrictlyBlockedOnMainMasterReadOnlyAndGitleaksSecret() {
        val dir = File(tempRoot, "wip-guards").apply { mkdirs() }
        val calls = CopyOnWriteArrayList<List<String>>()
        val secret = "ghp_" + "LeakedWip" + "SecretValue123"

        val cleanTools = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                if (args.firstOrNull() == "gitleaks") VpsLocalTools.CommandResult(0, "[]")
                else VpsLocalTools.CommandResult(0, "")
            },
            toolLookup = { it == "gitleaks" },
        )
        cleanTools.writeFile("Safe.kt", "fun safe() = true\n")

        // 1) Blocked on main / master / readOnly
        assertFalse(VpsLocalTools.isWipCheckpointBranchAllowed("main", "main"))
        assertFalse(VpsLocalTools.isWipCheckpointBranchAllowed("master", "main"))
        assertFalse(VpsLocalTools.isWipCheckpointBranchAllowed("refs/heads/main", "main"))

        val mainRes = cleanTools.commitAndPushWipCheckpoint("main", "main", "Suarez1907/Tessera", "tok")
        assertFalse(mainRes.pushed)
        assertTrue(mainRes.skippedReason.contains("KIRMIZI ÇİZGİ"))

        val masterRes = cleanTools.commitAndPushWipCheckpoint("master", "main", "Suarez1907/Tessera", "tok")
        assertFalse(masterRes.pushed)
        assertTrue(masterRes.skippedReason.contains("KIRMIZI ÇİZGİ"))

        val roRes = cleanTools.commitAndPushWipCheckpoint("feat/ro", "main", "Suarez1907/Tessera", "tok", readOnly = true)
        assertFalse(roRes.pushed)
        assertEquals("readOnly=true", roRes.skippedReason)
        assertFalse(calls.any { it.contains("commit") || it.contains("push") })

        // 2) Blocked by SecretScanner / Gitleaks even if file wasn't caught earlier
        val gitleaksDir = File(tempRoot, "wip-gitleaks-block").apply { mkdirs() }
        val glCalls = CopyOnWriteArrayList<List<String>>()
        val gitleaksTools = VpsLocalTools(
            root = gitleaksDir,
            commandRunner = { args, _ ->
                glCalls += args
                if (args.firstOrNull() == "gitleaks") {
                    val findings = JSONArray().put(
                        JSONObject()
                            .put("Description", "Generic Secret")
                            .put("StartLine", 1)
                            .put("RuleID", "generic-api-key")
                            .put("File", "Unsafe.kt")
                            .put("Secret", "custom-hidden-token-value-999")
                            .put("Match", "custom-hidden-token-value-999"),
                    ).toString()
                    VpsLocalTools.CommandResult(1, findings)
                } else {
                    VpsLocalTools.CommandResult(0, "")
                }
            },
            toolLookup = { it == "gitleaks" },
        )
        gitleaksTools.writeFile("Unsafe.kt", "val x = \"custom-hidden-token-value-999\"\n")
        val glBlocked = gitleaksTools.commitAndPushWipCheckpoint("fix/wip-secret", "main", "Suarez1907/Tessera", "tok")
        assertFalse("Gitleaks finding must block WIP push", glBlocked.pushed)
        assertTrue(glBlocked.skippedReason.contains("Gitleaks"))
        assertFalse(glCalls.any { it.contains("commit") || it.contains("push") })

        // SecretScanner direct check also blocks raw ghp_/sk- without invoking git commit/push
        cleanTools.writeFile("Leak.kt", "val k = \"$secret\"\n")
        val scannerBlocked = cleanTools.commitAndPushWipCheckpoint("fix/wip-scanner", "main", "Suarez1907/Tessera", "tok")
        assertFalse(scannerBlocked.pushed)
        assertTrue(scannerBlocked.skippedReason.contains("SecretScanner"))
        assertFalse(calls.any { it.contains("commit") || it.contains("push") })
    }
}
