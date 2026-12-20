package com.suarez.coder.vps

import com.suarez.coder.prompt.InMemorySecretMasker
import com.suarez.coder.prompt.StickyCacheAffinityTracker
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class VpsTask2ReliabilityAndOptimizationTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = java.util.concurrent.CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-task2-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = rawQueue.poll() ?: textResponse("done", 1_000L, 40L, 0L)
                    writtenPaths += FakeWorkerChanges.toolCallWritePaths(body)
                    return MockResponse().setResponseCode(200).setBody(body)
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    MockResponse()
                        .setResponseCode(201)
                        .setBody("""{"number":88,"html_url":"https://github.com/Suarez1907/Tessera/pull/88","draft":true}""")
            }
        github.start()
    }

    @After
    fun tearDown() {
        llm.shutdown()
        github.shutdown()
        tempRoot.deleteRecursively()
    }

    @Test
    fun changedPathsAndAdversarialReviewerFilterOutDirectoriesSuchAsDotLocal() {
        val root = File(tempRoot, "dir-filter-wt").apply { mkdirs() }
        File(root, ".local/share").apply { mkdirs() }
        File(root, ".local/share/state.db").writeText("binary-state")
        File(root, "src").mkdirs()
        File(root, "src/App.kt").writeText("package demo\nfun appEntry() = 1\n")

        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    when {
                        args.getOrNull(1) == "status" && args.contains("-z") -> {
                            VpsLocalTools.CommandResult(0, "?? .local/\u0000 M src/App.kt\u0000")
                        }

                        args.getOrNull(1) == "status" -> {
                            VpsLocalTools.CommandResult(0, "?? .local/\n M src/App.kt\n")
                        }

                        args.getOrNull(1) == "diff" && args.contains("--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/App.kt\u0000")
                        }

                        args.getOrNull(1) == "diff" -> {
                            VpsLocalTools.CommandResult(0, "diff --git a/src/App.kt b/src/App.kt\n+fun appEntry() = 1\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                toolLookup = { false },
            )

        val changed = tools.changedPaths()
        assertFalse(".local/ directory must be excluded from changedPaths(): $changed", changed.any { it.contains(".local") })
        assertTrue(changed.contains("src/App.kt"))

        val advPaths = tools.adversarialChangedPaths("main")
        assertFalse(".local/ directory must be excluded from adversarialChangedPaths(): $advPaths", advPaths.any { it.contains(".local") })
        assertTrue(advPaths.contains("src/App.kt"))

        val criticContext = VpsAdversarialReviewer().assembleContext(tools, "main")
        assertTrue(criticContext.contains("## Full touched file: src/App.kt"))
        assertFalse(criticContext.contains(".local/"))
    }

    @Test
    fun runShellBlocksDirectPushPrCreateAndCheckedOutBranchFetchRefspec() {
        val root = File(tempRoot, "shell-guards-wt").apply { mkdirs() }
        val executedCommands = CopyOnWriteArrayList<String>()
        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    when {
                        args.getOrNull(1) == "symbolic-ref" -> VpsLocalTools.CommandResult(0, "feat/current-work\n")
                        args.getOrNull(1) == "worktree" -> VpsLocalTools.CommandResult(0, "branch refs/heads/feat/current-work\n")
                        else -> VpsLocalTools.CommandResult(0, "")
                    }
                },
                shellRunner = { cmd, _, _ ->
                    executedCommands += cmd
                    VpsLocalTools.CommandResult(0, "ok")
                },
                toolLookup = { false },
            )

        val blockedPushOrPr =
            listOf(
                "git push origin feat/x",
                "git -C . push origin feat/x",
                "GIT_TRACE=1 git push",
                "gh pr create --draft --title x --body y",
                "gh -R Suarez1907/Tessera pr merge 12",
                "git fetch origin feat/current-work:feat/current-work",
                "git fetch origin feat/current-work:refs/heads/feat/current-work",
                "bash -lc \"git push origin feat/x\"",
            )
        for (cmd in blockedPushOrPr) {
            val res = tools.runShell(cmd)
            assertEquals("Expected command to be blocked (exit=126): $cmd -> ${res.output}", 126, res.exitCode)
            assertTrue(res.output.contains("ENGELLENDİ"))
        }
        assertTrue("No blocked shell command should execute", executedCommands.isEmpty())

        val allowedCommands =
            listOf(
                "git fetch origin feat/current-work",
                "git fetch origin feat/current-work:refs/remotes/origin/feat/current-work",
                "gh pr view 12",
                "rg \"git push\" src/",
            )
        for (cmd in allowedCommands) {
            val res = tools.runShell(cmd)
            assertEquals("Expected safe command to succeed: $cmd -> ${res.output}", 0, res.exitCode)
        }
        assertEquals(allowedCommands.size, executedCommands.size)
    }

    @Test
    fun endToEndRunnerWiresRtkCompressionReadDedupeSecretMaskerStickyCacheAndKnowledgeGraph() =
        runBlocking {
            val workdir = File(tempRoot, "job-part-a-e2e").apply { mkdirs() }
            // Create >256 byte source files with import/call relationship for KnowledgeGraph + SessionReadDeduplicator
            val paddingLines = (1..20).joinToString("\n") { "// padding comment line number $it for realistic token size" }
            File(workdir, "src").mkdirs()
            File(workdir, "src/AuthCore.kt").writeText(
                """
                package auth
                class AuthCore {
                    fun verifySessionToken(raw: String): Boolean = raw.isNotBlank()
                }
                $paddingLines
                """.trimIndent(),
            )
            File(workdir, "src/LoginHandler.kt").writeText(
                """
                package api
                import auth.AuthCore
                class LoginHandler {
                    private val core = AuthCore()
                    fun handle(): Boolean = core.verifySessionToken("ok")
                }
                """.trimIndent(),
            )
            val leakedToolSecret = "sk-ant-" + "api03-LeakedRuntimeSecretToken999999"
            File(workdir, "src/RuntimeLeak.txt").writeText("leaked_token=$leakedToolSecret\n")

            val noisyGradleOut =
                buildString {
                    repeat(30) { appendLine("> Task :m$it:compileKotlin UP-TO-DATE") }
                    appendLine("> Task :app:compileDebugKotlin")
                    appendLine("BUILD SUCCESSFUL in 2s")
                }

            val clockMs = 1_000_000L
            val stickyTracker = StickyCacheAffinityTracker(clock = { clockMs })

            // Planner
            rawQueue += textResponse("Plan: inspect AuthCore.kt, inspect shell, patch AuthCore.kt", 1_500L, 80L, 0L)
            // Worker turn 1: read_file(src/AuthCore.kt) first time
            rawQueue += toolCallResponse("c1", "read_file", """{"path":"src/AuthCore.kt"}""", 2_200L, 50L, 1_500L)
            // Worker turn 2: read_file(src/AuthCore.kt) unchanged re-read -> SessionReadDeduplicator stub!
            rawQueue += toolCallResponse("c2", "read_file", """{"path":"src/AuthCore.kt"}""", 2_400L, 50L, 1_800L)
            // Worker turn 3: run_shell with noisy progress bars + read_file hitting leaked secret -> RTK + InMemorySecretMasker
            rawQueue += toolCallResponse("c3", "run_shell", """{"command":"echo progress"}""", 2_500L, 50L, 2_000L)
            rawQueue += toolCallResponse("c3b", "read_file", """{"path":"src/RuntimeLeak.txt"}""", 2_600L, 50L, 2_100L)
            // Worker turn 4: patch_file(src/AuthCore.kt) -> invalidates SessionReadDeduplicator
            rawQueue +=
                toolCallResponse(
                    "c4",
                    "patch_file",
                    JSONObject()
                        .put("path", "src/AuthCore.kt")
                        .put("old_block", "fun verifySessionToken(raw: String): Boolean = raw.isNotBlank()")
                        .put("new_block", "fun verifySessionToken(raw: String): Boolean = raw.trim().isNotEmpty()")
                        .toString(),
                    2_700L,
                    60L,
                    2_200L,
                )
            // Worker turn 5: read_file(src/AuthCore.kt) after patch -> full fresh content returned!
            rawQueue += toolCallResponse("c5", "read_file", """{"path":"src/AuthCore.kt"}""", 2_900L, 50L, 2_400L)
            // Worker turn 6: done
            rawQueue += textResponse("AuthCore verified.", 3_100L, 40L, 2_600L)

            val noisyShellOut = "\u001B[32mDownloading https://example/x.jar\u001B[0m\n[=====> ] 50%\rbuild ok\n"

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 10,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    watchdogClock = { clockMs },
                    stickyCacheTracker = stickyTracker,
                    toolsFactory = { _, dir ->
                        VpsLocalTools(
                            root = dir,
                            commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                            gradleRunner = { VpsLocalTools.GradleResult(0, noisyGradleOut) },
                            shellRunner = { _, _, _ -> VpsLocalTools.CommandResult(0, noisyShellOut) },
                            githubApiBase = github.url("/").toString().trimEnd('/'),
                            envProvider = { null },
                            toolLookup = { false },
                        )
                    },
                )

            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "feat/part-a-e2e",
                    prompt = "Fix AuthCore verifySessionToken handling",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            VpsModelBinding(
                                "planner",
                                "openai",
                                "gpt-5.4",
                                llm.url("/v1").toString().trimEnd('/'),
                                "test-api-key",
                                locked = true,
                            ),
                            VpsModelBinding(
                                "implementer",
                                "openai",
                                "gpt-5.4",
                                llm.url("/v1").toString().trimEnd('/'),
                                "test-api-key",
                            ),
                        ),
                    githubToken = "ghp_" + "PartATest" + "Token1234",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-part-a-e2e")
            runner.run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)

            val completion = JSONObject(job.events.last { it.terminal }.data)
            assertTrue("RTK bytes saved expected > 0", completion.getLong("rtkBytesSaved") > 0L)
            assertEquals(1, completion.getInt("readDedupeHits"))
            assertTrue(completion.getLong("readDedupeTokensSaved") > 0L)
            assertTrue("Sticky warm hits expected >= 4", completion.getInt("stickyWarmHits") >= 4)
            assertTrue("Graph indexed >= 2 files", completion.getInt("graphIndexedFiles") >= 2)
            assertTrue("Graph neighborhood hits >= 1", completion.getInt("graphNeighborhoodHits") >= 1)

            val reqs = mutableListOf<RecordedRequest>()
            while (true) reqs += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            assertEquals(8, reqs.size)

            // Turn 1 initial user message includes KnowledgeGraph neighborhood
            val workerTurn1 = JSONObject(reqs[1].body.readUtf8())
            val workerTurn1Msgs = workerTurn1.getJSONArray("messages")
            val initialUserMsg = workerTurn1Msgs.getJSONObject(1).getString("content")
            assertTrue("Initial worker context must include RepoKnowledgeGraph", initialUserMsg.contains("[REPO CODE GRAPH"))
            assertTrue(initialUserMsg.contains("src/AuthCore.kt"))

            // Prefix invariance across all worker turns & no raw secret leakage in outgoing LLM payloads
            val finalTurn = JSONObject(reqs.last().body.readUtf8())
            val finalMsgs = finalTurn.getJSONArray("messages")
            assertEquals(workerTurn1Msgs.getJSONObject(0).getString("content"), finalMsgs.getJSONObject(0).getString("content"))
            assertEquals(workerTurn1Msgs.getJSONObject(1).getString("content"), finalMsgs.getJSONObject(1).getString("content"))

            val allFinalBodiesText = finalMsgs.toString()
            assertFalse("Leaked secret must NEVER reach LLM payloads", allFinalBodiesText.contains(leakedToolSecret))
            assertTrue(allFinalBodiesText.contains(InMemorySecretMasker.PLACEHOLDER_PREFIX))

            // Verify SessionReadDeduplicator stub on c2 and full updated read on c5
            val toolContentsById = LinkedHashMap<String, String>()
            for (i in 0 until finalMsgs.length()) {
                val m = finalMsgs.getJSONObject(i)
                if (m.optString("role") == "tool") {
                    toolContentsById[m.getString("tool_call_id")] = m.getString("content")
                }
            }
            assertTrue(
                "c2 must return unchanged stub: ${toolContentsById["c2"]}",
                toolContentsById["c2"]!!.startsWith("[UNCHANGED since step 1; sha256="),
            )
            assertTrue(
                "c5 must re-read updated line: ${toolContentsById["c5"]}",
                toolContentsById["c5"]!!.contains("raw.trim().isNotEmpty()"),
            )
        }

    private fun textResponse(
        content: String,
        prompt: Long,
        completion: Long,
        cached: Long,
    ): String {
        val msgObj = JSONObject().put("role", "assistant").put("content", content)
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msgObj)))
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", prompt)
                    .put("completion_tokens", completion)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", cached)),
            ).toString()
    }

    private fun toolCallResponse(
        callId: String,
        toolName: String,
        argumentsJson: String,
        prompt: Long,
        completion: Long,
        cached: Long,
    ): String {
        val tc =
            JSONObject()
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
            ).put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", prompt)
                    .put("completion_tokens", completion)
                    .put("prompt_tokens_details", JSONObject().put("cached_tokens", cached)),
            ).toString()
    }
}
