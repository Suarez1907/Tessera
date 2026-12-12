package com.suarez.coder.vps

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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deleted-protection regression tests for [VpsAdversarialReviewer]:
 * (a) a diff deleting `.ifBlank { title }` surfaces the line under
 *     "SİLİNEN KORUMA ADAYLARI" in the context sent to the model;
 * (b) re-adding an equivalent line (whitespace-insensitive) in the same file
 *     suppresses the candidate;
 * (c) when the task text explicitly asks to remove the fallback
 *     ("yedeği kaldır") the rule produces no finding for that deletion,
 *     while the same diff without the exception does produce a HIGH finding.
 */
class VpsAdversarialReviewerProtectionTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val capturedBodies = CopyOnWriteArrayList<String>()
    private val criticCalls = AtomicInteger(0)
    private val workerCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("critic-protection-test").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = request.body.clone().readUtf8()
                    capturedBodies += body
                    val content =
                        when {
                            body.contains("critic-model") -> criticResponse(body)
                            body.contains("planner-model") -> "Plan: remove the title fallback"
                            body.contains("worker-model") -> workerResponse()
                            else -> """{"summary":"unexpected call","done":true,"actions":[]}"""
                        }
                    return MockResponse().setResponseCode(200).setBody(chatCompletion(content))
                }
            }
        llm.start()
        github = MockWebServer()
        github.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.method == "GET") {
                        MockResponse().setResponseCode(200).setBody("[]")
                    } else {
                        MockResponse()
                            .setResponseCode(201)
                            .setBody("""{"number":23,"html_url":"https://github.com/Suarez1907/Tessera/pull/23","draft":true}""")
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

    // (a) Deleted fallback line enters the model context as a protection candidate.
    @Test
    fun deleted_ifBlank_line_appears_in_protection_candidates() {
        val root = File(tempRoot, "deleted").apply { mkdirs() }
        val tools = contextTools(root, "src/Title.kt\u0000", DELETING_DIFF)
        tools.writeFile("src/Title.kt", "fun cleanTitle(title: String) = title.trim()\n")

        val context = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertTrue(context, context.contains("SİLİNEN KORUMA ADAYLARI"))
        val candidates = protectionCandidatesSection(context)
        assertTrue(candidates, candidates.contains("src/Title.kt"))
        assertTrue(candidates, candidates.contains(".ifBlank { title }"))
    }

    // (b) Equivalent line re-added in the same file (different whitespace) -> no candidate.
    @Test
    fun readded_equivalent_line_suppresses_protection_candidate() {
        val root = File(tempRoot, "readded").apply { mkdirs() }
        val tools = contextTools(root, "src/Title.kt\u0000", READDING_DIFF)
        tools.writeFile("src/Title.kt", "fun cleanTitle(title: String) = title.trim().ifBlank { title }\n")

        val context = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertFalse(context, context.contains("SİLİNEN KORUMA ADAYLARI"))
    }

    // Diff headers (---/+++) are not content: a marker only in a header is not a candidate.
    @Test
    fun diff_headers_are_not_counted_as_deleted_protections() {
        val root = File(tempRoot, "headers").apply { mkdirs() }
        val diff =
            "diff --git a/src/ifBlank.kt b/src/ifBlank.kt\n" +
                "--- a/src/ifBlank.kt\n" +
                "+++ b/src/ifBlank.kt\n" +
                "+fun renamed() = Unit\n"
        val tools = contextTools(root, "src/ifBlank.kt\u0000", diff)
        tools.writeFile("src/ifBlank.kt", "fun renamed() = Unit\n")

        val context = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertFalse(context, context.contains("SİLİNEN KORUMA ADAYLARI"))
    }

    // An equivalent line added in a *different* file must not suppress this file's candidate.
    @Test
    fun equivalent_line_in_another_file_does_not_suppress_candidate() {
        val root = File(tempRoot, "cross-file").apply { mkdirs() }
        val diff =
            DELETING_DIFF +
                "diff --git a/src/Other.kt b/src/Other.kt\n" +
                "--- a/src/Other.kt\n" +
                "+++ b/src/Other.kt\n" +
                "+    .ifBlank { title }\n"
        val tools = contextTools(root, "src/Title.kt\u0000src/Other.kt\u0000", diff)
        tools.writeFile("src/Title.kt", "fun cleanTitle(title: String) = title.trim()\n")
        tools.writeFile("src/Other.kt", "fun other(title: String) = title.trim().ifBlank { title }\n")

        val context = VpsAdversarialReviewer().assembleContext(tools, "main")

        assertTrue(context, context.contains("SİLİNEN KORUMA ADAYLARI"))
        val candidates = protectionCandidatesSection(context)
        assertTrue(candidates, candidates.contains("src/Title.kt"))
        assertTrue(candidates, candidates.contains(".ifBlank { title }"))
        assertFalse(candidates, candidates.contains("src/Other.kt"))
    }

    // (c) Task explicitly asks to remove the fallback -> no finding for that deletion.
    @Test
    fun explicit_task_exception_suppresses_deleted_protection_finding() =
        runBlocking {
            val result =
                runJob(
                    prompt = "yedeği kaldır: temizlenmiş başlık boşsa orijinal başlığı döndürme, boş başlığı olduğu gibi bırak.",
                    diffText = DELETING_DIFF,
                )

            assertEquals("completed", result.status)
            // Exactly one critic call: PASS verdict, no repair cycle was triggered.
            assertEquals(1, criticCalls.get())
            val criticUser = criticUserContents().single()
            assertTrue(criticUser, criticUser.contains("yedeği kaldır"))
            assertTrue(criticUser, criticUser.contains("SİLİNEN KORUMA ADAYLARI"))
            assertTrue(criticUser, criticUser.contains(".ifBlank { title }"))
            val completion = JSONObject(result.events.last { it.terminal }.data)
            assertTrue(completion.getString("adversarialCriticReview").contains("PASS"))
            assertFalse(completion.getString("adversarialCriticReview").contains("Düzeltilen HIGH/CRITICAL"))
        }

    // Control for (c): same diff without the explicit exception -> HIGH finding quoting the deleted line.
    @Test
    fun deleted_protection_without_task_exception_is_reported_high() =
        runBlocking {
            val result =
                runJob(
                    prompt = "Başlık temizleyiciyi sadeleştir ve ilgili testleri çalıştır.",
                    diffText = DELETING_DIFF,
                )

            assertEquals("completed", result.status)
            // First critic call flags the deletion (HIGH), repair runs, second critic call passes.
            assertEquals(2, criticCalls.get())
            val criticUser = criticUserContents().first()
            assertFalse(criticUser, criticUser.contains("yedeği kaldır"))
            assertTrue(criticUser, criticUser.contains("SİLİNEN KORUMA ADAYLARI"))
            val completion = JSONObject(result.events.last { it.terminal }.data)
            val summary = completion.getString("adversarialCriticReview")
            assertTrue(summary, summary.contains("Düzeltilen HIGH/CRITICAL bulgular"))
            assertTrue(summary, summary.contains(".ifBlank { title }"))
        }

    // --- fake model -----------------------------------------------------------

    /**
     * Implements the SYSTEM_PROMPT deleted-protection rule against the *user* messages only
     * (the system prompt itself mentions "yedeği kaldır" as an example, so it must be excluded):
     * a candidate is a HIGH finding unless the task text explicitly asks to remove it.
     */
    private fun criticResponse(body: String): String {
        val call = criticCalls.incrementAndGet()
        val user = userContentsOf(body)
        val taskAsksRemoval = user.contains("yedeği kaldır")
        val hasCandidate = user.contains("SİLİNEN KORUMA ADAYLARI") && user.contains(".ifBlank { title }")
        return if (hasCandidate && !taskAsksRemoval && call == 1) {
            criticJson(
                "FIX_REQUIRED",
                listOf(
                    finding(
                        "HIGH",
                        "src/Title.kt",
                        "Silinen koruma: '.ifBlank { title }' kaldırıldı; temizlenmiş başlık boşsa " +
                            "artık orijinal başlık dönmüyor, boş başlık kullanıcıya gösterilebilir.",
                        "Yedeği geri ekle: temizlenmiş başlık boşsa orijinal başlığı döndür.",
                    ),
                ),
            )
        } else {
            criticJson("PASS", emptyList())
        }
    }

    private fun workerResponse(): String {
        // First worker turn writes the changed file; later (repair) turns are no-ops.
        val actions =
            if (workerCalls.incrementAndGet() == 1) {
                JSONArray().put(
                    JSONObject()
                        .put("tool", "write_file")
                        .put("path", "src/Title.kt")
                        .put("content", "fun cleanTitle(title: String) = title.trim()\n"),
                )
            } else {
                JSONArray()
            }
        return JSONObject()
            .put("summary", "worker done")
            .put("done", true)
            .put("actions", actions)
            .toString()
    }

    private fun userContentsOf(body: String): String {
        val messages = JSONObject(body).optJSONArray("messages") ?: return ""
        val out = StringBuilder()
        for (index in 0 until messages.length()) {
            val message = messages.optJSONObject(index) ?: continue
            if (message.optString("role") == "user") out.append(message.optString("content")).append('\n')
        }
        return out.toString()
    }

    private fun criticUserContents(): List<String> = capturedBodies.filter { it.contains("critic-model") }.map { userContentsOf(it) }

    // --- harness (mirrors VpsAdversarialReviewerTest) -------------------------

    private suspend fun runJob(
        prompt: String,
        diffText: String,
    ): VpsJobRegistry.Job {
        val registry = VpsJobRegistry()
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/critic-protection-test",
                prompt = prompt,
                bindings =
                    listOf(
                        binding("planner", "planner-model"),
                        binding("implementer", "worker-model"),
                        binding("critic", "critic-model"),
                    ),
                githubToken = "ghp-test-" + "token-1234567890",
                apiKey = "fallback-test-key",
                baseUrl = llm.url("/v1").toString().trimEnd('/'),
                model = "fallback-model",
                maxWorkerTurns = 6,
                waitForCi = false,
                enableCriticReview = true,
                maxCriticReviewCycles = 2,
                readOnly = false,
            )
        val runner =
            VpsWheelJobRunner(
                workspacesRoot = tempRoot,
                maxWorkerTurns = 6,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, workdir ->
                    workdir.mkdirs()
                    VpsLocalTools(
                        root = workdir,
                        commandRunner =
                            VpsLocalTools.CommandRunner { args, _ ->
                                val output =
                                    when {
                                        args.contains("--porcelain") -> ""
                                        args.getOrNull(1) == "diff" && args.contains("--name-only") -> "src/Title.kt\u0000"
                                        args.contains("--count") -> "0\n"
                                        args.contains("rev-parse") -> "0123456789abcdef\n"
                                        args.any { it.startsWith("main...HEAD") } || args.contains("diff") -> diffText
                                        else -> ""
                                    }
                                VpsLocalTools.CommandResult(0, output)
                            },
                        gradleRunner = { _ -> VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        envProvider = { null },
                        shellRunner =
                            VpsLocalTools.ShellRunner { _, _, _ ->
                                VpsLocalTools.CommandResult(0, "shell ran")
                            },
                        toolLookup = { false },
                    )
                },
                criticReviewTimeoutMs = 5_000L,
            )
        val job = registry.create(spec, "critic-protection-${System.nanoTime()}")
        runner.run(VpsJobContext(job, registry))
        return job
    }

    private fun binding(
        role: String,
        model: String,
    ) = VpsModelBinding(
        role = role,
        provider = "test",
        model = model,
        baseUrl = llm.url("/v1").toString().trimEnd('/'),
        apiKey = "sk-test-" + "api-key-1234567890",
    )

    /** Only the candidate list itself, up to the next section header. */
    private fun protectionCandidatesSection(context: String): String =
        context.substringAfter("SİLİNEN KORUMA ADAYLARI").substringBefore("\n## ")

    private fun contextTools(
        root: File,
        changedPaths: String,
        diff: String,
    ): VpsLocalTools =
        VpsLocalTools(
            root = root,
            commandRunner =
                VpsLocalTools.CommandRunner { args, _ ->
                    val output =
                        when {
                            args.getOrNull(1) == "diff" && args.contains("--name-only") -> changedPaths
                            args.getOrNull(1) == "diff" -> diff
                            else -> ""
                        }
                    VpsLocalTools.CommandResult(0, output)
                },
            toolLookup = { false },
        )

    private fun finding(
        severity: String,
        file: String,
        issue: String,
        fix: String,
    ): JSONObject =
        JSONObject()
            .put("severity", severity)
            .put("file", file)
            .put("issue", issue)
            .put("fix", fix)

    private fun criticJson(
        verdict: String,
        findings: List<JSONObject>,
    ): String =
        JSONObject()
            .put("verdict", verdict)
            .put("findings", JSONArray().apply { findings.forEach { put(it) } })
            .toString()

    private fun chatCompletion(content: String): String =
        JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
            .toString()

    private companion object {
        val DELETING_DIFF =
            "diff --git a/src/Title.kt b/src/Title.kt\n" +
                "--- a/src/Title.kt\n" +
                "+++ b/src/Title.kt\n" +
                " fun cleanTitle(title: String) = title.trim()\n" +
                "-    .ifBlank { title }\n"

        // Same protection re-added with different leading whitespace.
        val READDING_DIFF =
            "diff --git a/src/Title.kt b/src/Title.kt\n" +
                "--- a/src/Title.kt\n" +
                "+++ b/src/Title.kt\n" +
                "-    .ifBlank { title }\n" +
                "+.ifBlank { title }\n"
    }
}
