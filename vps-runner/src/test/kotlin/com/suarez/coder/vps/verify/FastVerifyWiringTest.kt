package com.suarez.coder.vps.verify

import com.suarez.coder.vps.FakeWorkerChanges
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobRegistry
import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.VpsWheelJobRunner
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class FastVerifyWiringTest {
    private val writtenPaths = CopyOnWriteArrayList<String>()
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `intermediate gradle narrows isolated source changes to valid gradle command`() {
        val changed =
            listOf(
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Alpha.kt",
                "vps-runner/src/test/kotlin/com/suarez/coder/vps/verify/BetaTest.kt",
            )
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = changed,
                isFinalGate = false,
            )

        assertTrue(res.narrowed)
        assertEquals(":vps-runner:test", res.task)
        assertEquals("AlphaTest --tests BetaTest", res.testsFilter)
        val cmd = VpsLocalTools.buildGradleCommand(res.task, tests = res.testsFilter)
        assertTrue(cmd.contains(":vps-runner:test"))
        assertEquals(2, cmd.count { it == "--tests" })
        assertTrue(cmd.contains("AlphaTest"))
        assertTrue(cmd.contains("BetaTest"))

        val sse = res.toSsePayload()
        assertTrue(sse.getString("message").isNotBlank())
        assertEquals("isolated source/test changes", sse.getString("reason"))
        assertEquals(50, sse.getInt("estimatedSavingsPct"))
    }

    @Test
    fun `final gate always keeps full module suite without tests filter`() {
        val changed = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Alpha.kt")
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = changed,
                isFinalGate = true,
            )

        assertFalse(res.narrowed)
        assertEquals(":vps-runner:test", res.task)
        assertNull(res.testsFilter)
        assertNull(res.plan.skippedFullSuiteReason)
    }

    @Test
    fun `build config change disables fast verify narrowing`() {
        val changed =
            listOf(
                "vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Alpha.kt",
                "vps-runner/build.gradle.kts",
            )
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = changed,
                isFinalGate = false,
            )

        assertFalse(res.narrowed)
        assertNull(res.testsFilter)
        assertNull(res.plan.skippedFullSuiteReason)
    }

    @Test
    fun `explicit worker test filter is preserved without fast verify override`() {
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = ":vps-runner:test",
                explicitTests = "com.suarez.coder.vps.CustomTest",
                changedPaths = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Alpha.kt"),
                isFinalGate = false,
            )

        assertFalse(res.narrowed)
        assertEquals(":vps-runner:test", res.task)
        assertEquals("com.suarez.coder.vps.CustomTest", res.testsFilter)
    }

    @Test
    fun `core only change targets core test in inner loop and full modules on final gate`() {
        val changed = listOf("core/src/main/kotlin/com/suarez/coder/core/Alpha.kt")
        val inner =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = changed,
                isFinalGate = false,
            )
        val finalGate =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = changed,
                isFinalGate = true,
            )

        assertTrue(inner.narrowed)
        assertEquals(":core:test", inner.task)
        assertEquals("AlphaTest", inner.testsFilter)

        assertFalse(finalGate.narrowed)
        assertEquals(":core:test :vps-runner:test", finalGate.task)
        assertNull(finalGate.testsFilter)
    }

    @Test
    fun `auto swarm enables on multi package non readOnly job with capacity`() {
        val spec = testSpec(parallelSwarmEnabled = false, readOnly = false)
        val plan =
            """
            1. Update core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt:12-40
            2. Update core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt
            3. Add vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Gamma.kt
            4. Update vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Delta.kt
            See https://example.com/docs/ref.kt for context.
            """.trimIndent()

        val activation =
            FastVerifyWiring.resolveSwarmActivation(
                spec = spec,
                plan = plan,
                activeJobs = 1,
                maxConcurrentJobs = 3,
            )

        assertTrue(activation.enabled)
        assertTrue(activation.autoEnabled)
        assertEquals(2, activation.decision.recommendedBranches)
        assertEquals(4, activation.plannedFiles.size)
        val sse = activation.toSsePayload(spec.parallelSwarmEnabled)
        assertTrue(sse.getBoolean("enabled"))
        assertTrue(sse.getBoolean("autoEnabled"))
        assertTrue(sse.getString("message").isNotBlank())
    }

    @Test
    fun `auto swarm blocks at capacity limit and in readOnly mode`() {
        val plan =
            """
            core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt
            core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt
            vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Gamma.kt
            """.trimIndent()

        val atCapacity =
            FastVerifyWiring.resolveSwarmActivation(
                spec = testSpec(parallelSwarmEnabled = false, readOnly = false),
                plan = plan,
                activeJobs = 3,
                maxConcurrentJobs = 3,
            )
        assertFalse(atCapacity.enabled)
        assertFalse(atCapacity.autoEnabled)
        assertEquals("capacity limit", atCapacity.decision.reason)
        assertTrue(atCapacity.message.isNotBlank())

        val readOnly =
            FastVerifyWiring.resolveSwarmActivation(
                spec = testSpec(parallelSwarmEnabled = true, readOnly = true),
                plan = plan,
                activeJobs = 0,
                maxConcurrentJobs = 3,
            )
        assertFalse(readOnly.enabled)
        assertFalse(readOnly.autoEnabled)
        assertEquals("readOnly mode", readOnly.decision.reason)
        assertTrue(readOnly.message.isNotBlank())
    }

    @Test
    fun `explicit opt in keeps swarm enabled even without multi package file list`() {
        val spec = testSpec(parallelSwarmEnabled = true, readOnly = false)
        val activation =
            FastVerifyWiring.resolveSwarmActivation(
                spec = spec,
                plan = "Plan: refactor internal module",
                activeJobs = 1,
                maxConcurrentJobs = 3,
            )

        assertTrue(activation.enabled)
        assertFalse(activation.autoEnabled)
        assertTrue(activation.message.isNotBlank())
    }

    @Test
    fun `planner fast path applies only to prompts with one to three named targets`() {
        assertTrue(FastVerifyWiring.shouldSkipPlanner("Update Alpha.kt, Beta.kt, and Gamma.kt"))
        assertTrue(FastVerifyWiring.shouldSkipPlanner("Fix com.example.AlphaTest, BetaSpec, and GammaTests"))
        assertTrue(FastVerifyWiring.shouldSkipPlanner("Edit ./src/Foo.kt and testFastPath"))
        assertFalse(FastVerifyWiring.shouldSkipPlanner("Update Alpha.kt, Beta.kt, Gamma.kt, and Delta.kt"))
        assertFalse(FastVerifyWiring.shouldSkipPlanner("Fix a failing test without naming its target"))
    }

    @Test
    fun `prompt-named test paths do not count toward automatic swarm targets`() {
        val promptTestPath = "vps-runner/src/test/kotlin/com/suarez/coder/vps/verify/PromptTest.kt"
        val plan =
            """
            core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt
            core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt
            vps-runner/src/main/kotlin/com/suarez/coder/vps/swarm/Gamma.kt
            $promptTestPath
            """.trimIndent()

        val activation =
            FastVerifyWiring.resolveSwarmActivation(
                spec = testSpec(parallelSwarmEnabled = false, readOnly = false).copy(prompt = "Fix $promptTestPath"),
                plan = plan,
                activeJobs = 1,
                maxConcurrentJobs = 3,
            )

        assertFalse(activation.enabled)
        assertEquals(3, activation.plannedFiles.size)
        assertFalse(promptTestPath in activation.plannedFiles)
    }

    @Test
    fun `runner emits fast_verify on inner run_gradle and full suite on finalVerify plus swarm_decision`() =
        runBlocking {
            val llm = MockWebServer()
            val github = MockWebServer()
            val responses =
                ArrayDeque(
                    listOf(
                        // 0) Planner: multi-package plan triggers AutoSwarm decision
                        textResponse(
                            "Plan:\n- core/src/main/kotlin/com/suarez/coder/core/alpha/Alpha.kt\n" +
                                "- core/src/main/kotlin/com/suarez/coder/core/alpha/Beta.kt\n" +
                                "- vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Sample.kt\n" +
                                "- core/src/main/kotlin/com/suarez/coder/core/gamma/Gamma.kt",
                        ),
                        // 1) Architect DAG call (auto-triggered by AutoSwarmHeuristic): return empty to cleanly fall back
                        textResponse("{}"),
                        // 2) Worker turn 1: write isolated Kotlin file
                        toolCallResponse(
                            "c1",
                            "write_file",
                            JSONObject()
                                .put("path", "vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Sample.kt")
                                .put("content", "package demo\nfun sample() = 1\n")
                                .toString(),
                        ),
                        // 3) Worker turn 2: inner-loop run_gradle (isFinalGate == false -> FastVerify narrows)
                        toolCallResponse("c2", "run_gradle", JSONObject().put("task", "testDebugUnitTest").toString()),
                        // 4) Worker turn 3: done -> finalVerify (isFinalGate == true -> full module suite)
                        textResponse("Done."),
                    ),
                )
            llm.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val body = responses.removeFirstOrNull() ?: textResponse("Done.")
                        writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Type", "application/json")
                            .setBody(body)
                    }
                }
            github.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse =
                        MockResponse()
                            .setResponseCode(201)
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"html_url":"https://github.com/Suarez1907/coder/pull/99","number":99,"draft":true}""")
                }
            llm.start()
            github.start()
            try {
                val root = tempFolder.newFolder("worktrees")
                val recordedGradleTasks = CopyOnWriteArrayList<String>()
                val runner =
                    VpsWheelJobRunner(
                        workspacesRoot = root,
                        gradleTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                        maxWorkerTurns = 6,
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        toolsFactory = { _, dir -> fakeTools(dir, github.url("/").toString().trimEnd('/'), recordedGradleTasks) },
                    )
                val baseUrl = llm.url("/v1").toString().trimEnd('/')
                val spec =
                    VpsJobSpec(
                        repo = "Suarez1907/coder",
                        baseBranch = "main",
                        newBranch = "feat/fast-verify-wiring-test",
                        prompt = "Implement Alpha.kt, Beta.kt, Sample.kt, and Gamma.kt",
                        enableCriticReview = false,
                        parallelSwarmEnabled = false,
                        bindings =
                            listOf(
                                VpsModelBinding("planner", "google", "gemini-4-carbon", baseUrl, "sk-test", locked = true),
                                VpsModelBinding("implementer", "openrouter", "qwen/qwen4-max", baseUrl, "sk-test"),
                                VpsModelBinding("architect", "google", "gemini-4-carbon", baseUrl, "sk-test"),
                            ),
                        githubToken = "ghp_testtoken123456",
                    )
                val registry = VpsJobRegistry()
                val job = registry.create(spec, "job-fast-verify")
                runner.run(VpsJobContext(job, registry))

                assertTrue("Expected completed status, got ${job.status}", job.status == "completed")

                val swarmEvent = job.events.firstOrNull { it.type == "swarm_decision" }
                assertTrue("Expected swarm_decision SSE event", swarmEvent != null)
                val swarmJson = JSONObject(swarmEvent!!.data)
                assertTrue(swarmJson.getBoolean("enabled"))
                assertTrue(swarmJson.getBoolean("autoEnabled"))
                assertTrue(swarmJson.getString("message").isNotBlank())

                val fastEvent = job.events.firstOrNull { it.type == "fast_verify" }
                assertTrue("Expected fast_verify SSE event", fastEvent != null)
                val fastJson = JSONObject(fastEvent!!.data)
                assertEquals(":vps-runner:test", fastJson.getString("task"))
                assertEquals("SampleTest", fastJson.getString("tests"))
                assertTrue(fastJson.getString("message").isNotBlank())

                assertEquals(2, recordedGradleTasks.size)
                assertEquals(":vps-runner:test --tests SampleTest", recordedGradleTasks[0])
                assertEquals(":vps-runner:test", recordedGradleTasks[1])
            } finally {
                llm.shutdown()
                github.shutdown()
            }
        }

    @Test
    fun `explicit worker filter on a compile task moves to the module test task`() {
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = ":core:compileKotlin",
                explicitTests = "FooTest",
                changedPaths = listOf("core/src/main/kotlin/com/suarez/coder/core/Alpha.kt"),
                isFinalGate = false,
            )

        assertEquals(":core:test", res.task)
        assertEquals("FooTest", res.testsFilter)
        val cmd = VpsLocalTools.buildGradleCommand(res.task, tests = res.testsFilter)
        assertEquals(1, cmd.count { it == "--tests" })
        assertFalse(cmd.contains(":core:compileKotlin"))
    }

    @Test
    fun `derived fast verify filter on a compile task never reaches the compile task`() {
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = ":core:compileKotlin",
                changedPaths = listOf("core/src/main/kotlin/com/suarez/coder/core/Alpha.kt"),
                isFinalGate = false,
            )

        assertTrue(res.narrowed)
        assertEquals(":core:test", res.task)
        assertEquals("AlphaTest", res.testsFilter)
        val cmd = VpsLocalTools.buildGradleCommand(res.task, tests = res.testsFilter)
        assertTrue(cmd.contains(":core:test"))
        assertFalse(cmd.contains(":core:compileKotlin"))
    }

    @Test
    fun `explicit filter on a bare compile task is dropped so the compile runs unfiltered`() {
        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = "compileKotlin",
                explicitTests = "FooTest",
                changedPaths = listOf("core/src/main/kotlin/com/suarez/coder/core/Alpha.kt"),
                isFinalGate = false,
            )

        assertEquals("compileKotlin", res.task)
        assertNull(res.testsFilter)
        assertFalse(res.narrowed)
        val cmd = VpsLocalTools.buildGradleCommand(res.task, tests = res.testsFilter)
        assertFalse(cmd.contains("--tests"))
    }

    private fun testSpec(
        parallelSwarmEnabled: Boolean,
        readOnly: Boolean,
    ): VpsJobSpec =
        VpsJobSpec(
            repo = "Suarez1907/coder",
            baseBranch = "main",
            newBranch = "feat/test-branch",
            prompt = "Implement task",
            parallelSwarmEnabled = parallelSwarmEnabled,
            readOnly = readOnly,
        )

    private fun fakeTools(
        dir: File,
        githubApiBase: String,
        recordedGradleTasks: MutableList<String>,
    ): VpsLocalTools {
        val cmdRunner =
            VpsLocalTools.CommandRunner { cmd, cwd ->
                when {
                    cmd.take(3) == listOf("git", "status", "--porcelain") -> {
                        val rel = "vps-runner/src/main/kotlin/com/suarez/coder/vps/verify/Sample.kt"
                        val out = if (File(cwd, rel).isFile) "?? $rel\n" else ""
                        VpsLocalTools.CommandResult(0, out)
                    }

                    cmd.take(2) == listOf("git", "rev-parse") -> VpsLocalTools.CommandResult(0, "abc1234\n")
                    else -> FakeWorkerChanges.commandResult(cmd, writtenPaths)
                }
            }
        return VpsLocalTools(
            root = dir,
            githubApiBase = githubApiBase,
            commandRunner = cmdRunner,
            gradleRunner = { effectiveTask ->
                recordedGradleTasks += effectiveTask
                VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 1s")
            },
        )
    }

    private fun textResponse(text: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject().put("role", "assistant").put("content", text),
                    ),
                ),
            ).put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20))
            .toString()

    private fun toolCallResponse(
        id: String,
        name: String,
        argsJson: String,
    ): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject().put(
                        "message",
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", JSONObject.NULL)
                            .put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", id)
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject().put("name", name).put("arguments", argsJson),
                                        ),
                                ),
                            ),
                    ),
                ),
            ).put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20))
            .toString()
}
