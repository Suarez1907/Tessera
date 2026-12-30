package com.suarez.coder.vps

import com.suarez.coder.agent.StopException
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
import java.util.concurrent.atomic.AtomicInteger

class VpsAdversarialReviewerTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val llmResponses = ConcurrentLinkedQueue<String>()
    private val gitCommands = CopyOnWriteArrayList<List<String>>()
    private val gradleCalls = AtomicInteger(0)
    private val shellCalls = AtomicInteger(0)
    private var lastWorktreeDir: File? = null

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("critic-review-test").toFile()
        llm = MockWebServer()
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.clone().readUtf8()
                val content = llmResponses.poll() ?: """{"summary":"unexpected call","done":true,"actions":[]}"""
                val response = MockResponse().setResponseCode(200).setBody(chatCompletion(content))
                if (body.contains("critic-model")) response.setBodyDelay(500, TimeUnit.MILLISECONDS)
                return response
            }
        }
        llm.start()
        github = MockWebServer()
        github.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.method == "GET") {
                    MockResponse().setResponseCode(200).setBody("[]")
                } else {
                    MockResponse().setResponseCode(201)
                        .setBody("""{"number":17,"html_url":"https://github.com/Suarez1907/Tessera/pull/17","draft":true}""")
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

    @Test
    fun review_context_contains_diff_touched_files_callers_and_redacts_secrets_within_cap() {
        val root = File(tempRoot, "context").apply { mkdirs() }
        val caller = File(root, "src/Caller.kt")
        caller.parentFile?.mkdirs()
        caller.writeText("fun caller() { changedEntry() }\n")
        val tools = VpsLocalTools(
            root = root,
            commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                val output = when {
                    args.getOrNull(1) == "diff" && args.contains("--name-only") ->
                        "src/A.kt\u0000src/B.kt\u0000src/Committed.kt\u0000"
                    args.getOrNull(1) == "diff" ->
                        "diff --git a/src/A.kt b/src/A.kt\n+fun changedEntry() = callHelper()\n" + "+diff-padding\n".repeat(500)
                    else -> ""
                }
                VpsLocalTools.CommandResult(0, output)
            },
            toolLookup = { false },
        )
        val secret = "sk-live-" + "1234567890abcdef"
        val nvidiaSecret = "nvapi-" + "1234567890abcdef"
        val criticBindingSecret = "critic-configured-" + "secret-9876543210"
        tools.writeFile(
            "src/A.kt",
            "fun changedEntry() = callHelper()\nval key = \"$secret $nvidiaSecret $criticBindingSecret\"\n" + "a".repeat(6_000),
        )
        tools.writeFile("src/B.kt", "fun callHelper() = Unit\n" + "b".repeat(6_000))
        File(root, "src/Committed.kt").writeText("fun committedChange() = Unit\n")

        val context = VpsAdversarialReviewer().assembleContext(tools, "main", listOf(criticBindingSecret))

        assertTrue(context.contains("## Full git diff (base...HEAD plus index and worktree)"))
        assertTrue("full diff should fit before file context under the 48K cap", context.contains("+diff-padding\n".repeat(500)))
        assertTrue(context.contains("## Full touched file: src/A.kt"))
        assertTrue(context.contains("## Full touched file: src/B.kt"))
        assertTrue(context.contains("## Full touched file: src/Committed.kt"))
        assertTrue(context.contains("## Direct call-chain file (rg_search): src/Caller.kt"))
        assertTrue(context.contains("***REDACTED***"))
        assertFalse(context.contains(secret))
        assertFalse(context.contains(nvidiaSecret))
        assertFalse(context.contains(criticBindingSecret))
        assertTrue("review package exceeded cap: ${context.length}", context.length <= VpsAdversarialReviewer.MAX_CONTEXT_CHARS)
    }

    private fun largeContextTools(root: File, diff: String) =
        VpsLocalTools(
            root = root,
            commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                val output = when {
                    args.getOrNull(1) == "diff" && args.contains("--name-only") -> "src/Large.kt\u0000"
                    args.getOrNull(1) == "diff" -> diff
                    else -> ""
                }
                VpsLocalTools.CommandResult(0, output)
            },
            toolLookup = { false },
        )

    @Test
    fun large_touched_file_is_shortened_but_the_complete_diff_is_still_reviewed() {
        val root = File(tempRoot, "oversized-context").apply { mkdirs() }
        val tools = largeContextTools(root, "diff --git a/src/Large.kt b/src/Large.kt\n+fun large() = Unit\n")
        tools.writeFile("src/Large.kt", "fun large() = Unit\n" + "x".repeat(5_000))

        val context = VpsAdversarialReviewer(maxContextChars = 1_024).assembleContext(tools, "main")

        assertTrue(context, context.contains("+fun large() = Unit"))
        assertTrue(context, context.startsWith("NOTE: the diff above is complete"))
    }

    @Test
    fun diff_over_cap_is_rejected_instead_of_sent_as_partial_review() {
        val root = File(tempRoot, "oversized-diff").apply { mkdirs() }
        val bigDiff = "diff --git a/src/Large.kt b/src/Large.kt\n" + (1..200).joinToString("\n") { "+val v$it = \"${"y".repeat(20)}\"" } + "\n"
        val tools = largeContextTools(root, bigDiff)
        tools.writeFile("src/Large.kt", "fun large() = Unit\n")

        val failure = runCatching {
            VpsAdversarialReviewer(maxContextChars = 1_024).assembleContext(tools, "main")
        }.exceptionOrNull()

        assertTrue("a cut diff must never be reviewed", failure is VpsLocalTools.AdversarialDiffUnavailableException)
        assertTrue(failure?.message.orEmpty().contains("incomplete review blocked"))
    }

    @Test
    fun file_created_and_removed_during_the_job_does_not_block_the_review() {
        val root = File(tempRoot, "created-removed").apply { mkdirs() }
        val tools = VpsLocalTools(
            root = root,
            commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                when {
                    args.getOrNull(1) == "diff" && args.contains("--name-only") -> VpsLocalTools.CommandResult(0, "tests/Gone.gd\u0000")
                    args.getOrNull(1) == "diff" -> VpsLocalTools.CommandResult(0, "diff --git a/ci.yml b/ci.yml\n+  - run: x\n")
                    args.getOrNull(1) == "show" || args.getOrNull(1) == "cat-file" -> VpsLocalTools.CommandResult(128, "fatal: path not in base")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
            toolLookup = { false },
        )

        val context = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertTrue(context, context.contains("tests/Gone.gd"))
    }

    @Test
    fun redaction_expansion_beyond_context_cap_is_rejected() {
        val root = File(tempRoot, "redacted-overflow").apply { mkdirs() }
        val content = "fun large() = Unit\nval keys = \"${"ABCD ".repeat(120)}\"\n" + "x".repeat(300)
        val tools = contextTools(
            root,
            changedPaths = "src/Large.kt\u0000",
            diff = "diff --git a/src/Large.kt b/src/Large.kt\n+fun large() = Unit\n",
        )
        tools.writeFile("src/Large.kt", content)

        val failure = runCatching {
            VpsAdversarialReviewer(maxContextChars = 2_048)
                .assembleContext(tools, "main", sensitiveValues = listOf("ABCD"))
        }.exceptionOrNull()

        assertTrue("redaction must not silently cut a context that no longer fits", failure is VpsLocalTools.AdversarialDiffUnavailableException)
        assertTrue(failure?.message.orEmpty().contains("redacted context exceeds"))
    }

    @Test
    fun too_many_call_chain_symbols_deterministically_take_top_36_without_blocking() {
        val root = File(tempRoot, "too-many-symbols").apply { mkdirs() }
        val totalSymbols = VpsAdversarialReviewer.MAX_SEARCH_TERMS + 10
        val source = (0 until totalSymbols)
            .joinToString("\n") { index -> "fun symbol$index() = $index" } + "\n"
        val diffLines = source.lineSequence().filter { it.isNotBlank() }.joinToString("\n") { "+$it" }
        val tools = contextTools(
            root,
            changedPaths = "src/Many.kt\u0000",
            diff = "diff --git a/src/Many.kt b/src/Many.kt\n$diffLines\n",
        )
        tools.writeFile("src/Many.kt", source)
        File(root, "src/CallerFirst.kt").apply { parentFile?.mkdirs(); writeText("fun c0() = symbol0()\n") }
        File(root, "src/Caller35.kt").apply { parentFile?.mkdirs(); writeText("fun c35() = symbol35()\n") }
        File(root, "src/CallerOverflow.kt").apply { parentFile?.mkdirs(); writeText("fun c36() = symbol36()\n") }

        val ctx1 = VpsAdversarialReviewer().assembleContext(tools, "main")
        val ctx2 = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertEquals(ctx1, ctx2)
        assertTrue(ctx1.contains("## Direct call-chain file (rg_search): src/CallerFirst.kt"))
        assertTrue(ctx1.contains("## Direct call-chain file (rg_search): src/Caller35.kt"))
        assertFalse(ctx1.contains("## Direct call-chain file (rg_search): src/CallerOverflow.kt"))
        assertTrue(ctx1.contains("Call-chain symbols searched: 36/$totalSymbols"))
        assertTrue(ctx1.length <= VpsAdversarialReviewer.MAX_CONTEXT_CHARS)
    }

    @Test
    fun too_many_direct_caller_files_deterministically_select_top_12_without_blocking() {
        val root = File(tempRoot, "too-many-callers").apply { mkdirs() }
        val tools = contextTools(
            root,
            changedPaths = "src/Root.kt\u0000",
            diff = "diff --git a/src/Root.kt b/src/Root.kt\n+fun root() = target()\n",
        )
        tools.writeFile("src/Root.kt", "fun root() = target()\n")
        val totalCallers = VpsAdversarialReviewer.MAX_DIRECT_FILES + 4
        repeat(totalCallers) { index ->
            File(root, "src/Caller${index.toString().padStart(2, '0')}.kt").apply {
                parentFile?.mkdirs()
                // Give Caller05..07 extra hits so top-hit ranking is deterministically verified.
                val repeats = if (index in 5..7) 3 else 1
                writeText((1..repeats).joinToString("\n") { "fun caller_${index}_$it() = target()" } + "\n")
            }
        }
        val secret = "sk-live-" + "1234567890abcdef"
        File(root, "src/Caller05.kt").appendText("val s = \"$secret\"\n")

        val ctx = VpsAdversarialReviewer().assembleContext(tools, "main")

        val includedHeaders = Regex("## Direct call-chain file \\(rg_search\\): ([^\\n]+)")
            .findAll(ctx).map { it.groupValues[1] }.toList()
        assertEquals(VpsAdversarialReviewer.MAX_DIRECT_FILES, includedHeaders.size)
        assertTrue(includedHeaders.contains("src/Caller05.kt"))
        assertTrue(includedHeaders.contains("src/Caller06.kt"))
        assertTrue(includedHeaders.contains("src/Caller07.kt"))
        assertTrue(ctx.contains("Direct caller files included: 12/$totalCallers"))
        assertFalse(ctx.contains(secret))
        assertTrue(ctx.contains("***REDACTED***"))
        assertTrue(ctx.length <= VpsAdversarialReviewer.MAX_CONTEXT_CHARS)
    }

    @Test
    fun more_than_36_symbols_reviews_cleanly_and_opens_draft_pr_without_blocking() = runBlocking {
        val totalSymbols = VpsAdversarialReviewer.MAX_SEARCH_TERMS + 6
        val source = (0 until totalSymbols).joinToString("\n") { "fun sym$it() = $it" } + "\n"
        val diffLines = source.lineSequence().filter { it.isNotBlank() }.joinToString("\n") { "+$it" }
        llmResponses += "Plan: create ManySymbols.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "ManySymbols.kt").put("content", source),
        )
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob(
            changedPath = "ManySymbols.kt",
            diffText = "diff --git a/ManySymbols.kt b/ManySymbols.kt\n$diffLines\n",
        )

        assertEquals("completed", result.status)
        assertTrue(gitCommands.any { it.contains("push") })
        val completion = JSONObject(result.events.last { it.terminal }.data)
        assertTrue(completion.getString("adversarialCriticReview").contains("PASS"))
        assertFalse(completion.getBoolean("allowAutoMerge"))
        assertEquals(1, github.requestCount)
    }

    @Test
    fun rg_search_hit_limit_keeps_the_review_and_says_the_search_was_capped() {
        val root = File(tempRoot, "truncated-rg").apply { mkdirs() }
        val tools = contextTools(
            root,
            changedPaths = "src/Root.kt\u0000",
            diff = "diff --git a/src/Root.kt b/src/Root.kt\n+fun root() = target()\n",
        )
        tools.writeFile("src/Root.kt", "fun root() = target()\n")
        File(root, "src/ManyCallSites.kt").apply {
            parentFile?.mkdirs()
            writeText((1..VpsLocalTools.MAX_RG_SEARCH_HITS + 1).joinToString("\n") { line -> "fun call$line() = target()" })
        }
        assertTrue(tools.rgSearch("target").contains(VpsLocalTools.RG_SEARCH_TRUNCATED_MARKER))

        val context = VpsAdversarialReviewer().assembleContext(tools, "main").toString()

        assertTrue(context, context.contains("Caller search capped for: target"))
        assertTrue(context, context.contains("src/ManyCallSites.kt"))
    }

    @Test
    fun pass_verdict_allows_push_and_includes_critic_summary_in_draft_pr() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob()

        assertEquals("completed", result.status)
        assertEquals(1, gradleCalls.get())
        assertTrue(gitCommands.any { it.contains("push") })
        val capturedRequests = requests()
        assertEquals(3, capturedRequests.size)
        val criticRequest = capturedRequests[2]
        val criticBody = JSONObject(criticRequest.body.readUtf8())
        assertEquals("critic-model", criticBody.getString("model"))
        assertFalse("Critic is read-only and must not receive tools", criticBody.has("tools"))
        val prBody = JSONObject(github.takeRequest().body.readUtf8()).getString("body")
        assertTrue(prBody.contains("Adversarial Critic Review"))
        assertTrue(prBody.contains("PASS"))
    }

    @Test
    fun speculative_critic_review_of_an_unchanged_diff_is_reused_without_a_second_call() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob(speculativeCritic = true)

        assertEquals("completed", result.status)
        assertTrue(gitCommands.any { it.contains("push") })
        assertEquals("one Critic call: the speculative one is reused", 3, requests().size)
        val statuses = result.events.filter { it.type == "critic_review" }.map { JSONObject(it.data).optString("status") }
        assertTrue(statuses.toString(), statuses.contains("SPECULATIVE") && statuses.contains("REUSED"))
    }

    @Test
    fun speculative_critic_is_not_told_that_the_running_verifier_is_missing() = runBlocking {
        // The speculative Critic starts before the final Gradle run. It used to get the NO_VERIFIER_RUN_RECORDED
        // block, which orders it to raise a HIGH finding, so every such job spent a repair cycle for nothing.
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob(speculativeCritic = true)

        assertEquals("completed", result.status)
        val criticPrompt = requests().map { it.body.readUtf8() }.last { it.contains("critic-model") }
        assertFalse(criticPrompt, criticPrompt.contains("NO_VERIFIER_RUN_RECORDED"))
        assertFalse(criticPrompt, criticPrompt.contains("exitCode=NONE"))
        assertTrue(criticPrompt, criticPrompt.contains("RUNNING_IN_PARALLEL"))
    }

    @Test
    fun high_critic_finding_is_repaired_retested_and_reaudited_before_push() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = false\n"),
        )
        llmResponses += criticJson(
            "FIX_REQUIRED",
            listOf(finding("HIGH", "Sample.kt", "Unsafe default result", "Return true for the safe path")),
        )
        llmResponses += workerJson(
            JSONObject().put("tool", "patch_file").put("path", "Sample.kt")
                .put("old_block", "fun sample() = false")
                .put("new_block", "fun sample() = true"),
        )
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob()

        assertEquals("completed", result.status)
        assertEquals(2, gradleCalls.get())
        val capturedRequests = requests()
        assertEquals(5, capturedRequests.size)
        val repairRequest = JSONObject(capturedRequests[3].body.readUtf8())
        val repairMessages = repairRequest.getJSONArray("messages").toString()
        assertTrue(repairMessages.contains("Unsafe default result"))
        assertTrue(repairMessages.contains("Return true for the safe path"))
        val completion = JSONObject(result.events.last { it.terminal }.data)
        assertEquals(1, completion.getInt("criticRepairCycles"))
        assertTrue(completion.getString("adversarialCriticReview").contains("Düzeltilen HIGH/CRITICAL bulgular"))
        assertTrue(gitCommands.any { it.contains("push") })
        val prBody = JSONObject(github.takeRequest().body.readUtf8()).getString("body")
        assertTrue(prBody.contains("Unsafe default result"))
    }

    @Test
    fun medium_and_low_findings_are_nonblocking() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += criticJson(
            "FIX_REQUIRED",
            listOf(
                finding("MEDIUM", "Sample.kt", "Consider a clearer name", "Rename sample to isSampleEnabled"),
                finding("LOW", "Sample.kt", "Add a comment", "Document the simple predicate"),
            ),
        )

        val result = runJob()

        assertEquals("completed", result.status)
        assertEquals(1, gradleCalls.get())
        assertTrue(gitCommands.any { it.contains("push") })
        val completion = JSONObject(result.events.last { it.terminal }.data)
        val summary = completion.getString("adversarialCriticReview")
        assertTrue(summary.contains("Non-blocking MEDIUM/LOW findings"))
        assertTrue(summary.contains("Consider a clearer name"))
    }

    @Test
    fun read_only_job_blocks_mutation_shell_gradle_and_pr_delivery() = runBlocking {
        llmResponses += "Plan: inspect the requested behavior without changing files"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "should not be written"),
            JSONObject().put("tool", "run_shell").put("command", "echo should-not-run"),
            JSONObject().put("tool", "run_gradle").put("task", "test"),
        )

        val result = runJob(readOnly = true)

        assertEquals("completed", result.status)
        assertFalse(lastWorktreeDir?.resolve("Sample.kt")?.exists() ?: true)
        assertEquals(0, shellCalls.get())
        assertEquals(0, gradleCalls.get())
        assertFalse("readOnly job must never push", gitCommands.any { it.contains("push") })
        assertEquals("readOnly job must never call GitHub", 0, github.requestCount)
        val delivery = JSONObject(result.events.last { it.terminal }.data)
        assertFalse(delivery.getBoolean("draft"))
        assertFalse(delivery.getBoolean("allowAutoMerge"))
        assertTrue(delivery.getString("summary").contains("readOnly=true"))
        val workerRequest = JSONObject(requests()[1].body.readUtf8())
        val tools = workerRequest.getJSONArray("tools")
        val names = (0 until tools.length()).map { index ->
            tools.getJSONObject(index).getJSONObject("function").getString("name")
        }.toSet()
        assertTrue(names.containsAll(setOf("read_file", "rg_search", "list_files", "git_inspect", "verify_web_ui")))
        assertTrue(names.intersect(setOf("write_file", "patch_file", "delete_file", "apply_patch", "run_shell", "run_gradle")).isEmpty())
    }

    @Test
    fun enabled_review_without_independent_critic_binding_degrades_to_draft_pr_with_warning() = runBlocking {
        llmResponses += "Plan: inspect the requested behavior"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )

        val job = runJob(criticModel = "worker-model", criticProvider = "claimed-independent-provider")

        assertEquals("completed", job.status)
        assertEquals("Critic must not be called with the Worker model", 2, requests().size)
        assertTrue("Branch push must still proceed cleanly on single-model degradation", gitCommands.any { it.contains("push") })
        assertEquals("Draft PR should still be opened with warning", 1, github.requestCount)
        val prReq = JSONObject(github.takeRequest().body.readUtf8())
        assertTrue(prReq.getBoolean("draft"))
        assertTrue(prReq.getString("body").contains("UNAVAILABLE_DEGRADED"))
        val criticEvents = job.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
        assertTrue(criticEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" && !it.optBoolean("allowAutoMerge", true) })
        val terminal = JSONObject(job.events.last { it.terminal }.data)
        assertFalse(terminal.getBoolean("allowAutoMerge"))
        assertTrue(terminal.getBoolean("draft"))
    }

    @Test
    fun explicitly_disabled_critic_review_allows_delivery_without_reviewer_call() = runBlocking {
        llmResponses += "Plan: inspect the requested behavior"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )

        val result = runJob(enableCriticReview = false)

        assertEquals("completed", result.status)
        assertEquals("disabled Critic review must not make an LLM call", 2, requests().size)
        assertTrue(gitCommands.any { it.contains("push") })
        assertEquals(1, github.requestCount)
    }

    @Test
    fun architect_is_used_as_independent_fallback_when_critic_binding_is_absent() = runBlocking {
        llmResponses += "Plan: inspect the requested behavior"
        llmResponses += workerJson()
        llmResponses += criticJson("PASS", emptyList())

        val result = runJob(includeCritic = false, includeArchitect = true)

        assertEquals("completed", result.status)
        val capturedRequests = requests()
        assertEquals(3, capturedRequests.size)
        assertEquals("architect-model", JSONObject(capturedRequests[2].body.readUtf8()).getString("model"))
    }

    @Test
    fun failed_diff_collection_degrades_to_draft_pr_with_warning_after_green_gates() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )

        val job = runJob(diffCommandFailure = true)

        assertEquals("completed", job.status)
        assertEquals("Critic must not see a partial package", 2, requests().size)
        assertTrue("Branch push must proceed when Gradle + Security Gate already passed", gitCommands.any { it.contains("push") })
        assertEquals("Draft PR should open with UNAVAILABLE_DEGRADED warning", 1, github.requestCount)
        val prReq = JSONObject(github.takeRequest().body.readUtf8())
        assertTrue(prReq.getBoolean("draft"))
        assertTrue(prReq.getString("body").contains("UNAVAILABLE_DEGRADED"))
        val criticEvents = job.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
        assertTrue(criticEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" && !it.optBoolean("allowAutoMerge", true) })
        val terminal = JSONObject(job.events.last { it.terminal }.data)
        assertFalse(terminal.getBoolean("allowAutoMerge"))
        assertTrue(terminal.getBoolean("draft"))
    }

    @Test
    fun unreadable_touched_file_blocks_context_assembly() {
        val root = File(tempRoot, "missing-touched-file").apply { mkdirs() }
        val tools = VpsLocalTools(
            root = root,
            commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                when {
                    args.getOrNull(1) == "diff" && args.contains("--name-only") ->
                        VpsLocalTools.CommandResult(0, "src/Missing.kt\u0000")
                    args.getOrNull(1) == "diff" ->
                        VpsLocalTools.CommandResult(0, "diff --git a/src/Missing.kt b/src/Missing.kt\n+fun missing() = Unit\n")
                    args.getOrNull(1) == "status" -> VpsLocalTools.CommandResult(0, "")
                    args.getOrNull(1) == "show" -> VpsLocalTools.CommandResult(1, "not available")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
        )

        val failure = runCatching { VpsAdversarialReviewer().assembleContext(tools, "main") }.exceptionOrNull()

        assertTrue("an unreadable changed file must invalidate review context", failure is VpsLocalTools.AdversarialDiffUnavailableException)
    }

    @Test
    fun two_cycle_cap_blocks_push_when_high_findings_persist() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        repeat(3) {
            llmResponses += workerJson()
            llmResponses += criticJson(
                "FIX_REQUIRED",
                listOf(finding("CRITICAL", "Sample.kt", "Persistent unsafe behavior", "Replace the unsafe behavior")),
            )
        }

        val failure = runCatching { runJob(maxCriticCycles = 2) }.exceptionOrNull()

        assertTrue("expected a bounded critical finding stop, got $failure", failure is StopException)
        assertTrue(failure!!.message.orEmpty().contains("push engellendi"))
        assertEquals(3, gradleCalls.get())
        assertEquals(7, requests().size)
        assertFalse("no push is allowed while HIGH/CRITICAL findings remain", gitCommands.any { it.contains("push") })
        assertEquals(0, github.requestCount)
    }

    @Test
    fun malformed_json_and_timeout_retry_once_then_degrade_to_draft_pr_with_warning() = runBlocking {
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += "not-json"
        llmResponses += "still-not-json"

        val malformed = runJob()

        assertEquals("completed", malformed.status)
        assertTrue(gitCommands.any { it.contains("push") })
        assertEquals(1, github.requestCount)
        assertEquals(4, requests().size)
        val malformedPrBody = JSONObject(github.takeRequest().body.readUtf8()).getString("body")
        assertTrue(malformedPrBody.contains("UNAVAILABLE_DEGRADED"))
        assertTrue(malformedPrBody.contains("geçerli JSON"))
        val malformedEvents = malformed.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
        assertTrue(malformedEvents.any { it.optString("status") == "RETRYING" })
        assertTrue(malformedEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })
        val malformedTerminal = JSONObject(malformed.events.last { it.terminal }.data)
        assertFalse(malformedTerminal.getBoolean("allowAutoMerge"))
        assertTrue(malformedTerminal.getBoolean("draft"))

        gitCommands.clear()
        gradleCalls.set(0)
        while (llmResponses.poll() != null) Unit
        llmResponses += "Plan: implement Sample.kt"
        llmResponses += workerJson(
            JSONObject().put("tool", "write_file").put("path", "Sample.kt").put("content", "fun sample() = true\n"),
        )
        llmResponses += criticJson("PASS", emptyList())
        llmResponses += criticJson("PASS", emptyList())

        val timedOut = runJob(criticTimeoutMs = 60L)

        assertEquals("completed", timedOut.status)
        assertTrue(gitCommands.any { it.contains("push") })
        assertEquals(2, github.requestCount)
        assertEquals(1, gradleCalls.get())
        val timeoutPrBody = JSONObject(github.takeRequest().body.readUtf8()).getString("body")
        assertTrue(timeoutPrBody.contains("UNAVAILABLE_DEGRADED"))
        assertTrue(timeoutPrBody.contains("zaman aşımına uğradı"))
        val timeoutEvents = timedOut.events.filter { it.type == "critic_review" }.map { JSONObject(it.data) }
        assertTrue(timeoutEvents.any { it.optString("status") == "RETRYING" })
        assertTrue(timeoutEvents.any { it.optString("status") == "UNAVAILABLE_DEGRADED" })
    }

    @Test
    fun invalid_critic_json_is_unavailable_not_pass() {
        val parsed = VpsAdversarialReviewer().parseResponse("{broken")

        assertEquals(VpsAdversarialReviewer.Verdict.UNAVAILABLE, parsed.verdict)
        assertTrue(parsed.warning.isNotBlank())
    }

    private suspend fun runJob(
        maxCriticCycles: Int = 2,
        criticTimeoutMs: Long = 5_000L,
        readOnly: Boolean = false,
        criticModel: String = "critic-model",
        criticProvider: String = "test",
        enableCriticReview: Boolean = true,
        includeCritic: Boolean = true,
        includeArchitect: Boolean = false,
        diffCommandFailure: Boolean = false,
        changedPath: String = "Sample.kt",
        diffText: String = "diff --git a/Sample.kt b/Sample.kt\n+fun sample() = true\n",
        speculativeCritic: Boolean = false,
    ): VpsJobRegistry.Job {
        val registry = VpsJobRegistry()
        val spec = VpsJobSpec(
            repo = "Suarez1907/Tessera",
            baseBranch = "main",
            newBranch = "feat/critic-review-test",
            prompt = "Add the requested sample behavior and verify it",
            bindings = buildList {
                add(binding("planner", "planner-model"))
                add(binding("implementer", "worker-model"))
                if (includeCritic) add(binding("critic", criticModel).copy(provider = criticProvider))
                if (includeArchitect) add(binding("architect", "architect-model"))
            },
            githubToken = "ghp-test-" + "token-1234567890",
            apiKey = "fallback-test-key",
            baseUrl = llm.url("/v1").toString().trimEnd('/'),
            model = "fallback-model",
            maxWorkerTurns = 6,
            waitForCi = false,
            enableCriticReview = enableCriticReview,
            maxCriticReviewCycles = maxCriticCycles,
            readOnly = readOnly,
        )
        val runner = VpsWheelJobRunner(
            workspacesRoot = tempRoot,
            maxWorkerTurns = 6,
            githubApiBase = github.url("/").toString().trimEnd('/'),
            toolsFactory = { _, workdir ->
                workdir.mkdirs()
                lastWorktreeDir = workdir
                VpsLocalTools(
                    root = workdir,
                    commandRunner = VpsLocalTools.CommandRunner { args, _ ->
                        gitCommands += args
                        val output = when {
                            args.contains("--porcelain") -> ""
                            args.getOrNull(1) == "diff" && args.contains("--name-only") -> "$changedPath\u0000"
                            args.contains("--count") -> "0\n"
                            args.contains("rev-parse") -> "0123456789abcdef\n"
                            args.any { it.startsWith("main...HEAD") } || args.contains("diff") -> diffText
                            else -> ""
                        }
                        // Only the full-diff collection fails here; the changed-file listing still reports the write.
                        val exitCode = if (diffCommandFailure && args.getOrNull(1) == "diff" && !args.contains("--name-only")) 1 else 0
                        VpsLocalTools.CommandResult(exitCode, output)
                    },
                    gradleRunner = { _ ->
                        gradleCalls.incrementAndGet()
                        VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                    },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    shellRunner = VpsLocalTools.ShellRunner { _, _, _ ->
                        shellCalls.incrementAndGet()
                        VpsLocalTools.CommandResult(0, "shell ran")
                    },
                    toolLookup = { false },
                )
            },
            criticReviewTimeoutMs = criticTimeoutMs,
            speculativeCriticEnabled = speculativeCritic,
        )
        val job = registry.create(spec, "critic-review-${System.nanoTime()}")
        runner.run(VpsJobContext(job, registry))
        return job
    }

    private fun requests(): List<RecordedRequest> {
        val result = ArrayList<RecordedRequest>()
        while (true) result += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
        return result
    }

    private fun binding(role: String, model: String) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-" + "api-key-1234567890",
    )

    private fun contextTools(root: File, changedPaths: String, diff: String): VpsLocalTools = VpsLocalTools(
        root = root,
        commandRunner = VpsLocalTools.CommandRunner { args, _ ->
            val output = when {
                args.getOrNull(1) == "diff" && args.contains("--name-only") -> changedPaths
                args.getOrNull(1) == "diff" -> diff
                else -> ""
            }
            VpsLocalTools.CommandResult(0, output)
        },
        toolLookup = { false },
    )

    private fun workerJson(vararg actions: JSONObject): String = JSONObject()
        .put("summary", "worker done")
        .put("done", true)
        .put("actions", JSONArray().apply { actions.forEach { put(it) } })
        .toString()

    private fun finding(severity: String, file: String, issue: String, fix: String): JSONObject = JSONObject()
        .put("severity", severity)
        .put("file", file)
        .put("issue", issue)
        .put("fix", fix)

    private fun criticJson(verdict: String, findings: List<JSONObject>): String = JSONObject()
        .put("verdict", verdict)
        .put("findings", JSONArray().apply { findings.forEach { put(it) } })
        .toString()

    private fun chatCompletion(content: String): String = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
        .toString()

    @Test
    fun aBlockedReviewIsNotCalledAPass() {
        val open = VpsAdversarialReviewer.Finding("HIGH", "a.py", "Division by zero.", "check first")
        val fixed = VpsAdversarialReviewer.Finding("HIGH", "b.py", "Wrong name.", "rename")
        val words = VpsAdversarialReviewer().summarize(VpsAdversarialReviewer.Result(VpsAdversarialReviewer.Verdict.FIX_REQUIRED, listOf(open)), 2, listOf(open, fixed))
        assertFalse(words, "PASS" in words)
        assertTrue(words, "Division by zero." in words.substringAfter("Çözülmemiş").substringBefore("Düzeltilen"))
        assertTrue(words, "Wrong name." in words.substringAfter("Düzeltilen") && "Division" !in words.substringAfter("Düzeltilen"))
    }
}
