package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pre-PR Security & Lint Gate + verify_web_ui.
 * Sır değerleri kaynakta bitişik yazılmaz; geri bildirimde yalnızca ***REDACTED*** kalır.
 */
class VpsSecurityLintGateTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun fixtureSecret(): String = "ghp_" + "ZZ99aa" + "LeakGate" + "0123456789"

    private fun leakJson(secret: String, file: String = "src/Cfg.kt"): String =
        JSONArray()
            .put(
                JSONObject()
                    .put("Description", "GitHub PAT")
                    .put("StartLine", 1)
                    .put("RuleID", "github-pat")
                    .put("File", file)
                    .put("Secret", secret)
                    .put("Match", secret),
            )
            .toString()

    private fun tools(
        dir: File,
        lookup: (String) -> Boolean,
        runner: (List<String>) -> VpsLocalTools.CommandResult,
    ): Pair<VpsLocalTools, CopyOnWriteArrayList<List<String>>> {
        val calls = CopyOnWriteArrayList<List<String>>()
        val local = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                runner(args)
            },
            envProvider = { null },
            toolLookup = lookup,
        )
        return local to calls
    }

    @Test
    fun realSecretBlocksPushAndFeedbackIsRedacted() {
        val secret = fixtureSecret()
        val dir = tmp.newFolder("leak")
        val (gateTools, calls) = tools(dir, lookup = { it == "gitleaks" }) { args ->
            if (args.firstOrNull() == "gitleaks") {
                VpsLocalTools.CommandResult(1, leakJson(secret))
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile("src/Cfg.kt", "val token = \"$secret\"\n")
        val gate = gateTools.runSecurityLintGate(gradleSummary = "Gradle doğrulaması geçti · testDebugUnitTest · exit=0")

        assertTrue(gate.blocked)
        assertTrue("redacted marker missing", gate.feedback.contains("secret=***REDACTED***"))
        assertTrue("feedback leaked the fixture", !gate.feedback.contains(secret))
        assertTrue("checklist leaked the fixture", !gate.checklist.contains(secret))
        assertTrue(gate.feedback.contains("github-pat"))
        assertTrue(gate.feedback.contains("src/Cfg.kt:1"))
        assertTrue(gate.checklist.contains("## Security & Lint Gate"))
        assertTrue(gate.checklist.contains("- Gitleaks: fail"))
        assertTrue(gate.checklist.contains("- Actionlint:"))
        assertTrue(gate.checklist.contains("- Gradle:"))
        assertTrue(calls.any { it.firstOrNull() == "gitleaks" })

        val failure = runBlocking {
            runCatching {
                gateTools.commitPushAndDraftPr(
                    message = "feat: must not push",
                    newBranch = "feat/blocked-secret",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "",
                    proofSummary = "proof",
                    securityGate = gate,
                )
            }.exceptionOrNull()
        }
        assertNotNull(failure)
        assertTrue("push exception leaked the fixture", !failure!!.message.orEmpty().contains(secret))
        assertTrue(failure.message.orEmpty().contains("PRE-PR SECURITY GATE"))
        assertFalse(calls.any { it.size >= 2 && it[0] == "git" && it[1] == "push" })
    }

    @Test
    fun unparsedLeakSignalBlocksWithoutEchoingTheRawLine() {
        val secret = fixtureSecret()
        val dir = tmp.newFolder("raw-leak")
        val (gateTools, calls) = tools(dir, lookup = { it == "gitleaks" }) { args ->
            if (args.firstOrNull() == "gitleaks") {
                VpsLocalTools.CommandResult(1, "leaks found: 1\nSecret: $secret")
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile("Cfg.kt", "val token = \"$secret\"\n")
        val gate = gateTools.runSecurityLintGate()
        assertTrue(gate.blocked)
        assertTrue(gate.feedback.contains("***REDACTED***"))
        assertTrue("raw scanner line leaked", !gate.feedback.contains(secret))
        assertTrue("raw scanner line leaked", !gate.feedback.contains("leaks found"))
        assertFalse(calls.any { it.size >= 2 && it[0] == "git" && it[1] == "push" })
    }

    @Test
    fun inconclusiveGitleaksOutputFailsClosed() {
        val dir = tmp.newFolder("inconclusive-gitleaks")
        val (gateTools, _) = tools(dir, lookup = { it == "gitleaks" }) { args ->
            if (args.firstOrNull() == "gitleaks") {
                VpsLocalTools.CommandResult(2, "unexpected scanner output")
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile("src/A.kt", "class A\n")

        val gate = gateTools.runSecurityLintGate()

        assertTrue(gate.blocked)
        assertEquals("fail", gate.findings.first { it.tool == "gitleaks" }.status)
        assertTrue(gate.checklist.contains("Gitleaks: fail"))
        assertTrue(gate.feedback.contains("inconclusive"))
    }

    @Test
    fun placeholderFindingDoesNotBlock() {
        val placeholder = "ghp_" + "example_placeholder_token"
        val dir = tmp.newFolder("placeholder")
        val (gateTools, _) = tools(dir, lookup = { it == "gitleaks" }) { args ->
            if (args.firstOrNull() == "gitleaks") {
                VpsLocalTools.CommandResult(1, leakJson(placeholder))
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile("Cfg.kt", "val token = \"$placeholder\"\n")
        val gate = gateTools.runSecurityLintGate(gradleSummary = "exit=0")
        assertFalse(gate.blocked)
        assertTrue(gate.checklist.contains("- Gitleaks: pass"))
        assertTrue(!gate.feedback.contains(placeholder))
    }

    @Test
    fun actionlintFailureBlocksPushAndRedactsOutput() {
        val planted = "ghp_" + "WorkflowLeak" + "SecretValue123"
        val dir = tmp.newFolder("workflow")
        val (gateTools, calls) = tools(dir, lookup = { it == "actionlint" }) { args ->
            if (args.firstOrNull() == "actionlint") {
                VpsLocalTools.CommandResult(1, ".github/workflows/ci.yml:3:1: syntax error token=$planted")
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile(".github/workflows/ci.yml", "name: ci\non: [push]\n")
        val gate = gateTools.runSecurityLintGate(gradleSummary = "exit=0")
        assertTrue(gate.blocked)
        assertTrue(gate.feedback.contains("Actionlint BLOCKED"))
        assertTrue(gate.feedback.contains("syntax error"))
        assertTrue(gate.feedback.contains("***REDACTED***"))
        assertTrue("actionlint output leaked the fixture", !gate.feedback.contains(planted))
        assertTrue(gate.checklist.contains("- Actionlint: fail"))

        val failure = runBlocking {
            runCatching {
                gateTools.commitPushAndDraftPr(
                    message = "ci: must not push",
                    newBranch = "feat/blocked-workflow",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "",
                    proofSummary = "proof",
                    securityGate = gate,
                )
            }.exceptionOrNull()
        }
        assertNotNull(failure)
        assertTrue(!failure!!.message.orEmpty().contains(planted))
        assertFalse(calls.any { it.size >= 2 && it[0] == "git" && it[1] == "push" })
    }

    @Test
    fun missingGitleaksActionlintAndPlaywrightDoNotBlockOrLaunch() {
        val secret = fixtureSecret()
        val dir = tmp.newFolder("absent")
        val (gateTools, calls) = tools(dir, lookup = { false }) { VpsLocalTools.CommandResult(0, "") }
        gateTools.writeFile("A.kt", "val token = \"$secret\"\n")
        gateTools.writeFile(".github/workflows/ci.yml", "name: ci\n")
        File(dir, "index.html").writeText("<html><body>ok</body></html>")

        val gate = gateTools.runSecurityLintGate(gradleSummary = "exit=0")
        assertFalse(gate.blocked)
        assertTrue(gate.checklist.contains("- Gitleaks: skipped (not on PATH)"))
        assertTrue(gate.checklist.contains("- Actionlint: skipped (not on PATH)"))
        assertTrue(gate.checklist.contains("- KtLint: skipped (not on PATH)"))
        assertTrue(gate.checklist.contains("- Gradle: exit=0"))
        assertTrue(!gate.checklist.contains(secret))
        assertTrue(!gate.feedback.contains(secret))

        val ui = gateTools.verifyWebUi("index.html", captureOcr = true)
        assertEquals(VpsLocalTools.PLAYWRIGHT_ABSENT_MESSAGE, ui)
        val loopback = gateTools.verifyWebUi("http://127.0.0.1:9/health")
        assertEquals(VpsLocalTools.PLAYWRIGHT_ABSENT_MESSAGE, loopback)

        assertTrue(calls.none { it.firstOrNull() == "gitleaks" })
        assertTrue(calls.none { it.firstOrNull() == "actionlint" })
        assertTrue(calls.none { it.firstOrNull() == "python3" })
        assertTrue(calls.none { it.firstOrNull() == "tesseract" })

        runBlocking {
            val url = gateTools.commitPushAndDraftPr(
                message = "chore: tools absent",
                newBranch = "feat/tools-absent",
                baseBranch = "main",
                repo = "Suarez1907/Tessera",
                githubToken = "",
                proofSummary = "proof",
                gradleSummary = "exit=0",
                securityGate = gate,
                securityChecklist = gate.checklist,
            )
            assertEquals(null, url)
        }
        assertTrue(calls.any { it.size >= 2 && it[0] == "git" && it[1] == "push" })
    }

    @Test
    fun actionlintIsNotInvokedWhenWorkflowsAreUnchanged() {
        val dir = tmp.newFolder("no-workflow")
        val (gateTools, calls) = tools(dir, lookup = { it == "actionlint" || it == "gitleaks" }) { args ->
            if (args.firstOrNull() == "gitleaks") VpsLocalTools.CommandResult(0, "[]") else VpsLocalTools.CommandResult(0, "")
        }
        gateTools.writeFile("A.kt", "class A\n")
        val gate = gateTools.runSecurityLintGate(gradleSummary = "exit=0")
        assertFalse(gate.blocked)
        assertTrue(gate.checklist.contains("- Gitleaks: pass"))
        assertTrue(gate.checklist.contains("- Actionlint: skipped (no workflow changes)"))
        assertTrue(calls.none { it.firstOrNull() == "actionlint" })
    }

    @Test
    fun ktlintChecksChangedKotlinFilesAndReturnsStructuredFailure() {
        val dir = tmp.newFolder("ktlint")
        val (gateTools, calls) = tools(dir, lookup = { it == "ktlint" }) { args ->
            if (args.firstOrNull() == "ktlint") {
                VpsLocalTools.CommandResult(1, "src/A.kt:2:1: Unexpected indentation")
            } else {
                VpsLocalTools.CommandResult(0, "")
            }
        }
        gateTools.writeFile("src/A.kt", "class A\n")
        gateTools.writeFile("README.md", "text\n")

        val gate = gateTools.runSecurityLintGate()
        assertTrue(gate.blocked)
        assertTrue(calls.any { it.firstOrNull() == "ktlint" && it.contains("src/A.kt") })
        assertFalse(calls.any { it.firstOrNull() == "ktlint" && it.contains("README.md") })
        val ktlint = gate.findings.first { it.tool == "ktlint" }
        assertEquals("fail", ktlint.status)
        assertTrue(ktlint.detail.contains("Unexpected indentation"))
        assertTrue(gate.checklist.contains("- KtLint: fail"))
    }

    @Test
    fun gateIncludesCommittedFilesComparedToMain() {
        val dir = tmp.newFolder("branch-diff")
        val calls = CopyOnWriteArrayList<List<String>>()
        val tools = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                when {
                    args.take(4) == listOf("git", "diff", "--name-only", "main...HEAD") ->
                        VpsLocalTools.CommandResult(0, "src/Committed.kt\n.github/workflows/ci.yml\n")
                    args.take(3) == listOf("git", "diff", "main...HEAD") ->
                        VpsLocalTools.CommandResult(0, "committed diff")
                    args.firstOrNull() == "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
            envProvider = { null },
            toolLookup = { it in setOf("gitleaks", "actionlint", "ktlint") },
        )

        // Commit edilmiş dosyalar worktree'de fiziksel olarak da var olmalı (lint diskten okur).
        tools.writeFile("src/Committed.kt", "class Committed\n")
        tools.writeFile(".github/workflows/ci.yml", "name: ci\n")

        val gate = tools.runSecurityLintGate(baselineBranch = "main")
        assertFalse(gate.blocked)
        assertTrue(calls.any { it.firstOrNull() == "actionlint" && it.contains(".github/workflows/ci.yml") })
        assertTrue(calls.any { it.firstOrNull() == "ktlint" && it.contains("src/Committed.kt") })
        assertTrue(calls.any { it.firstOrNull() == "gitleaks" })
    }

    @Test
    fun deletedWorkflowAndKotlinFilesAreNotPassedToLinters() {
        val dir = tmp.newFolder("deleted-paths")
        val calls = CopyOnWriteArrayList<List<String>>()
        val tools = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                when {
                    args.take(4) == listOf("git", "diff", "--name-only", "main...HEAD") ->
                        VpsLocalTools.CommandResult(
                            0,
                            ".github/workflows/branch-merge.yml\n.github/workflows/build.yml\nsrc/Gone.kt\n",
                        )
                    args.take(3) == listOf("git", "diff", "main...HEAD") ->
                        VpsLocalTools.CommandResult(0, "committed diff")
                    args.firstOrNull() == "gitleaks" -> VpsLocalTools.CommandResult(0, "[]")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
            envProvider = { null },
            toolLookup = { it in setOf("gitleaks", "actionlint", "ktlint") },
        )
        // branch-merge.yml ve Gone.kt silindi (diskte yok); yalnızca build.yml mevcut.
        tools.writeFile(".github/workflows/build.yml", "name: Build\n")

        val gate = tools.runSecurityLintGate(baselineBranch = "main")
        assertFalse(gate.blocked)
        assertTrue(calls.any { it.firstOrNull() == "actionlint" && it.contains(".github/workflows/build.yml") })
        assertTrue(calls.none { it.firstOrNull() == "actionlint" && it.contains(".github/workflows/branch-merge.yml") })
        assertTrue(calls.none { it.firstOrNull() == "ktlint" && it.contains("src/Gone.kt") })
    }

    @Test
    fun verifyWebUiRejectsEscapeAndNonLoopbackAndAcceptsWorktreeOrLocalhost() {
        val dir = tmp.newFolder("ui-paths")
        val calls = CopyOnWriteArrayList<List<String>>()
        val ui = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                VpsLocalTools.CommandResult(0, "")
            },
            envProvider = { null },
            toolLookup = { false },
        )
        File(dir, "index.html").writeText("<html><body>ok</body></html>")
        File(dir, "note.txt").writeText("nope")

        assertEquals("http://127.0.0.1:8080/health", ui.normalizedVerifyTarget("http://127.0.0.1:8080/health"))
        assertEquals("http://localhost:3000/x", ui.normalizedVerifyTarget("HTTP://LOCALHOST:3000/x"))
        assertEquals("http://127.0.0.1", ui.normalizedVerifyTarget("http://127.0.0.1"))
        val fileUri = ui.normalizedVerifyTarget("index.html")
        assertTrue(fileUri.startsWith("file:"))
        assertTrue(fileUri.contains("index.html"))

        assertEquals(VpsLocalTools.PLAYWRIGHT_ABSENT_MESSAGE, ui.verifyWebUi("index.html"))
        assertEquals(VpsLocalTools.PLAYWRIGHT_ABSENT_MESSAGE, ui.verifyWebUi("http://localhost/app"))
        assertTrue(calls.isEmpty())

        val rejected = listOf(
            "../index.html",
            "/etc/passwd",
            "foo/../../etc/passwd",
            "http://evil.com",
            "http://127.0.0.1.evil.com",
            "http://localhost.evil.com",
            "https://127.0.0.1/",
            "http://user:pass@127.0.0.1/",
            "http://127.0.0.1:99999/",
            "http://2130706433/",
            "http://[::1]/",
            "file:///etc/passwd",
            "//127.0.0.1/secret",
            "note.txt",
            "missing.html",
            "",
            "http://127.0.0.1/has space",
        )
        for (target in rejected) {
            val error = runCatching { ui.verifyWebUi(target) }.exceptionOrNull()
            assertNotNull("expected rejection for [$target]", error)
        }
        assertNotNull(runCatching { ui.verifyWebUi("http://127.0.0.1/", waitMs = -1) }.exceptionOrNull())
        assertNotNull(runCatching { ui.verifyWebUi("http://127.0.0.1/", waitMs = 30_001) }.exceptionOrNull())
        assertTrue(calls.isEmpty())

        val outside = tmp.newFile("outside.html")
        outside.writeText("<html></html>")
        Files.createSymbolicLink(File(dir, "link.html").toPath(), outside.toPath())
        val symlinkError = runCatching { ui.verifyWebUi("link.html") }.exceptionOrNull()
        assertNotNull(symlinkError)
        assertTrue(symlinkError is SecurityException)
    }

    @Test
    fun playwrightAbsentAtRuntimeAndReportParsingRedactsOcr() {
        val planted = "ghp_" + "OcrLeak" + "Value123456"
        val dir = tmp.newFolder("ui-run")
        File(dir, "index.html").writeText("<html><body><div id=\"box\">wide</div></body></html>")
        val calls = CopyOnWriteArrayList<List<String>>()
        val ui = VpsLocalTools(
            root = dir,
            commandRunner = { args, _ ->
                calls += args
                when (args.firstOrNull()) {
                    "python3" -> {
                        val shot = args.getOrNull(4).orEmpty()
                        if (shot.isNotBlank()) File(shot).writeBytes(byteArrayOf(1, 2, 3))
                        if (args.getOrNull(2)?.contains("absent") == true) {
                            VpsLocalTools.CommandResult(2, "PLAYWRIGHT_ABSENT: Executable doesn't exist")
                        } else {
                            VpsLocalTools.CommandResult(
                                0,
                                """{"ok":true,"consoleErrors":["boom"],"pageErrors":["TypeError"],"httpFailures":[{"url":"http://127.0.0.1/missing","status":500}],"overflowX":true,"overflowY":true,"offenders":["#box"]}""",
                            )
                        }
                    }
                    "tesseract" -> VpsLocalTools.CommandResult(0, "screen text $planted")
                    else -> VpsLocalTools.CommandResult(0, "")
                }
            },
            envProvider = { null },
            toolLookup = { it == "playwright" || it == "tesseract" },
        )

        val absent = ui.verifyWebUi("http://127.0.0.1/absent")
        assertEquals(VpsLocalTools.PLAYWRIGHT_ABSENT_MESSAGE, absent)

        calls.clear()
        val report = ui.verifyWebUi("index.html", waitMs = 1500, captureOcr = true)
        assertTrue(report.startsWith("verify_web_ui FAIL"))
        assertTrue(report.contains("console_errors=1"))
        assertTrue(report.contains("boom"))
        assertTrue(report.contains("page_errors=1"))
        assertTrue(report.contains("http_ge_400=1"))
        assertTrue(report.contains("500"))
        assertTrue(report.contains("overflow_x=true"))
        assertTrue(report.contains("#box"))
        assertTrue(report.contains("***REDACTED***"))
        assertTrue("ocr leaked the fixture", !report.contains(planted))
        assertTrue(calls.any { it.firstOrNull() == "tesseract" })

        calls.clear()
        val noOcr = ui.verifyWebUi("http://127.0.0.1:8080/", captureOcr = false)
        assertTrue(noOcr.startsWith("verify_web_ui FAIL"))
        assertTrue(calls.none { it.firstOrNull() == "tesseract" })
    }

    @Test
    fun embeddedPlaywrightSnippetParsesAndProtocolStaysDeterministic() {
        val script = tmp.newFile("verify_web_ui.py")
        script.writeText(VpsLocalTools.PLAYWRIGHT_SNIPPET)
        val proc = ProcessBuilder("python3", "-m", "py_compile", script.absolutePath)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        assertEquals(output, 0, proc.waitFor())

        val checklist = VpsLocalTools.renderSecurityChecklist(
            "pass",
            "skipped (no workflow changes)",
            "Gradle doğrulaması geçti · testDebugUnitTest · exit=0",
        )
        assertTrue(checklist.startsWith("## Security & Lint Gate"))
        assertTrue(checklist.contains("- Gitleaks: pass"))
        assertTrue(checklist.contains("- Actionlint: skipped (no workflow changes)"))
        assertTrue(checklist.contains("- Gradle: Gradle doğrulaması geçti"))

        val once = VpsWheelJobRunner.composeWorkerSystemContent("PREFIX", "")
        val twice = VpsWheelJobRunner.composeWorkerSystemContent("PREFIX", "")
        assertEquals(once, twice)
        assertTrue(once.contains("verify_web_ui"))
        assertTrue(VpsWheelJobRunner.STATIC_PREFIX.contains("allowAutoMerge=false"))
        val protoAt = once.indexOf("[PROTOKOL]")
        val toolAt = once.indexOf("verify_web_ui")
        assertTrue("verify_web_ui must stay inside the stable protocol", protoAt in 0 until toolAt)

        val secret = fixtureSecret()
        val feedback = VpsWheelJobRunner.securityGateFeedback("rule=github-pat value=$secret")
        assertTrue(feedback.contains("PRE-PR SECURITY & LINT GATE"))
        assertTrue(feedback.contains("allowAutoMerge=false"))
        assertTrue(feedback.contains("***REDACTED***"))
        assertTrue("worker feedback leaked the fixture", !feedback.contains(secret))
    }

    @Test
    fun runnerFeedsRedactedFindingBackThenOpensDraftPrWithChecklist() = runBlocking {
        val secret = fixtureSecret()
        val llm = MockWebServer()
        val queue = java.util.concurrent.ConcurrentLinkedQueue<String>()
        queue += chatCompletion("Plan: Cfg.kt içindeki sırı kaldır.")
        queue += chatCompletion(
            workerJson(
                JSONObject().put("tool", "write_file").put("path", "Cfg.kt").put("content", "val token = \"$secret\"\n"),
                done = true,
            ),
        )
        queue += chatCompletion(
            workerJson(
                JSONObject()
                    .put("tool", "patch_file")
                    .put("path", "Cfg.kt")
                    .put("old_block", "val token = \"$secret\"")
                    .put("new_block", "val token = \"cleared\""),
                done = true,
            ),
        )
        llm.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = queue.poll() ?: chatCompletion("""{"summary":"empty","done":true,"actions":[]}""")
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        llm.start()
        val github = MockWebServer()
        github.enqueue(
            MockResponse().setResponseCode(201)
                .setBody("""{"number":7,"html_url":"https://github.com/Suarez1907/Tessera/pull/7","draft":true}"""),
        )
        github.start()
        val gitleaksCalls = AtomicInteger(0)
        val commands = CopyOnWriteArrayList<List<String>>()
        try {
            val workdir = tmp.newFolder("runner")
            val spec = VpsJobSpec(
                repo = "Suarez1907/Tessera",
                baseBranch = "main",
                newBranch = "feat/security-gate",
                prompt = "Cfg.kt icindeki sirri kaldir",
                enableCriticReview = false,
                bindings = listOf(
                    VpsModelBinding(
                        role = "planner",
                        provider = "test",
                        model = "planner-test",
                        baseUrl = llm.url("/v1").toString().trimEnd('/'),
                        apiKey = "planner-key",
                    ),
                    VpsModelBinding(
                        role = "implementer",
                        provider = "test",
                        model = "worker-test",
                        baseUrl = llm.url("/v1").toString().trimEnd('/'),
                        apiKey = "worker-key",
                    ),
                ),
                githubToken = "test-token-not-a-secret",
            )
            val runner = VpsWheelJobRunner(
                workspacesRoot = tmp.root,
                maxWorkerTurns = 6,
                githubApiBase = github.url("/").toString().trimEnd('/'),
                toolsFactory = { _, dir ->
                    VpsLocalTools(
                        root = dir,
                        commandRunner = { args, _ ->
                            commands += args
                            if (args.firstOrNull() == "gitleaks") {
                                val n = gitleaksCalls.incrementAndGet()
                                if (n == 1) {
                                    VpsLocalTools.CommandResult(1, leakJson(secret, "Cfg.kt"))
                                } else {
                                    VpsLocalTools.CommandResult(0, "[]")
                                }
                            } else {
                                VpsLocalTools.CommandResult(0, "")
                            }
                        },
                        gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        envProvider = { null },
                        toolLookup = { it == "gitleaks" },
                    )
                },
            )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, workdir.name)
            runner.run(VpsJobContext(job, registry))

            assertTrue(job.terminal)
            assertEquals("completed", job.status)
            assertEquals(1, job.events.count { it.type == "security_gate" })
            val eventBlob = job.events.joinToString("\n") { it.data }
            assertTrue("event stream leaked the fixture", !eventBlob.contains(secret))
            assertTrue(eventBlob.contains("Security & Lint Gate"))

            val requests = mutableListOf<RecordedRequest>()
            while (true) {
                requests += llm.takeRequest(1, java.util.concurrent.TimeUnit.MILLISECONDS) ?: break
            }
            assertTrue("worker retry missing: ${requests.size}", requests.size >= 3)
            val retry = JSONObject(requests[2].body.readUtf8())
            assertTrue(retry.toString().contains("verify_web_ui"))
            val messages = retry.getJSONArray("messages")
            var feedback = ""
            for (i in 0 until messages.length()) {
                val message = messages.getJSONObject(i)
                val content = message.optString("content")
                if (message.optString("role") == "user" && content.contains("PRE-PR SECURITY")) {
                    feedback = content
                }
            }
            assertTrue(feedback.contains("***REDACTED***"))
            assertTrue(feedback.contains("allowAutoMerge=false"))
            assertTrue("worker feedback leaked the fixture", !feedback.contains(secret))

            val pushes = commands.count { it.size >= 2 && it[0] == "git" && it[1] == "push" }
            assertEquals(1, pushes)
            assertFalse(commands.any { args -> args.any { it.endsWith(":refs/heads/main") || it.endsWith(":refs/heads/master") } })

            val pr = github.takeRequest(2, java.util.concurrent.TimeUnit.SECONDS)
            assertNotNull(pr)
            val prJson = JSONObject(pr!!.body.readUtf8())
            assertTrue(prJson.getBoolean("draft"))
            assertEquals("feat/security-gate", prJson.getString("head"))
            assertEquals("main", prJson.getString("base"))
            val body = prJson.getString("body")
            assertTrue(body.contains("## Security & Lint Gate"))
            assertTrue(body.contains("- Gitleaks: pass"))
            assertTrue(body.contains("- Actionlint:"))
            assertTrue(body.contains("- Gradle:"))
            assertTrue(body.contains("allowAutoMerge=false"))
            assertTrue("pull request body leaked the fixture", !body.contains(secret))
            assertFalse(File(workdir, "Cfg.kt").readText().contains(secret))
            assertTrue(gitleaksCalls.get() >= 2)
        } finally {
            llm.shutdown()
            github.shutdown()
        }
    }

    private fun chatCompletion(content: String): String = JSONObject()
        .put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("content", content))))
        .toString()

    private fun workerJson(action: JSONObject, done: Boolean): String = JSONObject()
        .put("summary", "tur")
        .put("done", done)
        .put("actions", JSONArray().put(action))
        .toString()
}
