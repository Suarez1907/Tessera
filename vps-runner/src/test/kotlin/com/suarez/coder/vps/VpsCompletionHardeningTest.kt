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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VpsCompletionHardeningTest {
    private lateinit var llm: MockWebServer
    private lateinit var github: MockWebServer
    private lateinit var tempRoot: File
    private val rawQueue = ConcurrentLinkedQueue<String>()
    private val writtenPaths = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("vps-completion-hardening").toFile()
        llm = MockWebServer()
        llm.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = rawQueue.poll() ?: textResponse("done")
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
                        .setBody("""{"number":99,"html_url":"https://github.com/Suarez1907/Tessera/pull/99","draft":true}""")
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
    fun item1ChangedPathsExcludesToolCachesAndUnreadableFilesWhileCriticSkipsUntrackedNonRegular() {
        val root = File(tempRoot, "item1-wt").apply { mkdirs() }
        File(root, ".local/share").apply { mkdirs() }
        File(root, ".local/share/state.db").writeText("sqlite")
        File(root, ".gradle/cache").apply { mkdirs() }
        File(root, ".gradle/cache/bin.lock").writeText("lock")
        File(root, "build/outputs").apply { mkdirs() }
        File(root, "build/outputs/app.apk").writeText("apk")
        File(root, "node_modules/pkg").apply { mkdirs() }
        File(root, "node_modules/pkg/index.js").writeText("js")
        File(root, ".idea").mkdirs()
        File(root, ".idea/workspace.xml").writeText("<xml/>")
        File(root, "src").mkdirs()
        val goodFile = File(root, "src/Good.kt").apply { writeText("package demo\nfun ok() = 1\n") }
        assertTrue(goodFile.exists())

        val brokenDir = File(root, "broken-untracked-dir").apply { mkdirs() }
        assertTrue(brokenDir.isDirectory)

        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    when {
                        args.getOrNull(1) == "status" && args.contains("-z") -> {
                            VpsLocalTools.CommandResult(
                                0,
                                listOf(
                                    "?? .local/",
                                    "?? .local/share/state.db",
                                    "?? .gradle/cache/bin.lock",
                                    "?? build/outputs/app.apk",
                                    "?? node_modules/pkg/index.js",
                                    "?? .idea/workspace.xml",
                                    " M broken-untracked-dir",
                                    " M src/Good.kt",
                                ).joinToString("\u0000") + "\u0000",
                            )
                        }

                        args.getOrNull(1) == "status" -> {
                            VpsLocalTools.CommandResult(
                                0,
                                """
                                ?? .local/
                                ?? .local/share/state.db
                                ?? .gradle/cache/bin.lock
                                ?? build/outputs/app.apk
                                ?? node_modules/pkg/index.js
                                ?? .idea/workspace.xml
                                 M broken-untracked-dir
                                 M src/Good.kt
                                """.trimIndent() + "\n",
                            )
                        }

                        args.getOrNull(1) == "diff" && args.contains("--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/Good.kt\u0000.local/\u0000")
                        }

                        args.getOrNull(1) == "diff" -> {
                            VpsLocalTools.CommandResult(0, "diff --git a/src/Good.kt b/src/Good.kt\n+fun ok() = 1\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                toolLookup = { false },
            )

        val changed = tools.changedPaths()
        assertEquals(listOf("src/Good.kt"), changed)

        val advPaths = tools.adversarialChangedPaths("main")
        assertEquals(listOf("src/Good.kt"), advPaths)

        // Simulate an untracked file that disappears/becomes unreadable between status discovery and Critic file read:
        // VpsAdversarialReviewer must skip it safely with a warning instead of triggering HARD_STOP.
        val ephemeral = File(root, "src/EphemeralUntracked.kt").apply { writeText("fun temp() = 0\n") }
        val toolsWithVanishedUntracked =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    when {
                        args.getOrNull(1) == "status" && args.contains("-z") -> {
                            VpsLocalTools.CommandResult(0, "?? .local/\u0000?? src/EphemeralUntracked.kt\u0000 M src/Good.kt\u0000")
                        }

                        args.getOrNull(1) == "diff" && args.contains("--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/Good.kt\u0000")
                        }

                        args.getOrNull(1) == "diff" -> {
                            ephemeral.delete()
                            VpsLocalTools.CommandResult(0, "diff --git a/src/Good.kt b/src/Good.kt\n+fun ok() = 1\n")
                        }

                        args.getOrNull(1) == "show" -> {
                            VpsLocalTools.CommandResult(1, "fatal: path 'src/EphemeralUntracked.kt' does not exist in 'main'")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                toolLookup = { false },
            )

        val context = VpsAdversarialReviewer().assembleContext(toolsWithVanishedUntracked, "main")
        assertTrue(context.contains("## Full touched file: src/Good.kt"))
        assertTrue(
            "Expected skipped untracked note in context:\n$context",
            context.contains("Skipped non-reviewable untracked/excluded paths: src/EphemeralUntracked.kt"),
        )
        assertFalse(context.contains(".local/share/state.db"))
    }

    @Test
    fun item2ShellBlocksPushPrWithExactMessageAndUpdatesExistingOpenPrCleanly() =
        runBlocking {
            val root = File(tempRoot, "item2-pr-wt").apply { mkdirs() }
            val requestsSeen = CopyOnWriteArrayList<RecordedRequest>()
            val pushed = CopyOnWriteArrayList<List<String>>()
            github.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requestsSeen += request
                        val path = request.path.orEmpty()
                        return when {
                            request.method == "POST" && path == "/repos/Suarez1907/Tessera/pulls" -> {
                                MockResponse()
                                    .setResponseCode(
                                        422,
                                    ).setBody("""{"message":"Validation Failed","errors":[{"message":"A pull request already exists"}]}""")
                            }

                            request.method == "GET" && path.contains("pulls?head=") -> {
                                MockResponse().setResponseCode(200).setBody("[]")
                            }

                            request.method == "GET" && path.contains("pulls?state=open") -> {
                                MockResponse()
                                    .setResponseCode(200)
                                    .setBody(
                                        """[{"number":77,"html_url":"https://github.com/Suarez1907/Tessera/pull/77","head":{"ref":"fix/already-committed"}}]""",
                                    )
                            }

                            request.method == "PATCH" && path == "/repos/Suarez1907/Tessera/pulls/77" -> {
                                MockResponse()
                                    .setResponseCode(
                                        200,
                                    ).setBody("""{"number":77,"html_url":"https://github.com/Suarez1907/Tessera/pull/77"}""")
                            }

                            else -> {
                                MockResponse().setResponseCode(404).setBody("unexpected: ${request.method} $path")
                            }
                        }
                    }
                }

            val tools =
                VpsLocalTools(
                    root = root,
                    commandRunner = { args, _ ->
                        when {
                            args.take(3) == listOf("git", "status", "--porcelain") -> {
                                VpsLocalTools.CommandResult(0, "")
                            }

                            args.take(3) == listOf("git", "rev-list", "--count") -> {
                                VpsLocalTools.CommandResult(0, "2\n")
                            }

                            args.take(2) == listOf("git", "diff") -> {
                                VpsLocalTools.CommandResult(0, " 1 file changed, 3 insertions(+)\n")
                            }

                            args.take(2) == listOf("git", "push") -> {
                                pushed += args
                                VpsLocalTools.CommandResult(0, "ok")
                            }

                            args.take(2) == listOf("git", "rev-parse") -> {
                                VpsLocalTools.CommandResult(0, "abcdef1234567\n")
                            }

                            else -> {
                                VpsLocalTools.CommandResult(0, "")
                            }
                        }
                    },
                    shellRunner = { _, _, _ -> throw AssertionError("Blocked push/pr commands must never execute shellRunner") },
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    envProvider = { null },
                    toolLookup = { false },
                )

            for (cmd in listOf(
                "git push origin fix/x",
                "gh pr create --draft --title t --body b",
                "gh pr merge 77 --merge",
            )) {
                val res = tools.runShell(cmd)
                assertEquals(126, res.exitCode)
                assertTrue(
                    "Expected exact corrective message in: ${res.output}",
                    res.output.contains(VpsLocalTools.BLOCKED_MANUAL_PUSH_OR_PR_MESSAGE),
                )
            }

            // Even with a clean worktree (commits already on branch), commitPushAndDraftPr pushes and updates existing open PR
            val prUrl =
                tools.commitPushAndDraftPr(
                    message = "fix(vps): hardening update",
                    newBranch = "fix/already-committed",
                    baseBranch = "main",
                    repo = "Suarez1907/Tessera",
                    githubToken = "ghp_TestToken1234567890",
                    proofSummary = "proof ok",
                    gradleSummary = "Gradle passed",
                )
            assertEquals("https://github.com/Suarez1907/Tessera/pull/77", prUrl)
            assertEquals(1, pushed.size)
            assertTrue(requestsSeen.any { it.method == "PATCH" && it.path == "/repos/Suarez1907/Tessera/pulls/77" })
        }

    @Test
    fun item3KtlintAutoFormatFixesChangedKotlinFilesWithoutBouncingToLlm() =
        runBlocking {
            val workdir = File(tempRoot, "item3-ktlint-e2e").apply { mkdirs() }
            markKtlintEnforced(workdir)
            val calls = CopyOnWriteArrayList<List<String>>()
            val formattedFlag = AtomicInteger(0)

            val directTools =
                VpsLocalTools(
                    root = workdir,
                    commandRunner = { args, _ ->
                        calls += args
                        when {
                            args.firstOrNull() == "ktlint" && args.contains("--format") -> {
                                formattedFlag.set(1)
                                File(workdir, "src/Clean.kt").writeText("package demo\n\nfun clean() = 1\n")
                                VpsLocalTools.CommandResult(0, "")
                            }

                            args.firstOrNull() == "ktlint" -> {
                                if (formattedFlag.get() == 0) {
                                    VpsLocalTools.CommandResult(1, "src/Clean.kt:1:1: NeedBlankLine")
                                } else {
                                    VpsLocalTools.CommandResult(0, "")
                                }
                            }

                            args.getOrNull(1) == "diff" && args.contains("--name-only") -> {
                                VpsLocalTools.CommandResult(0, "src/Clean.kt\n")
                            }

                            else -> {
                                VpsLocalTools.CommandResult(0, "")
                            }
                        }
                    },
                    envProvider = { null },
                    toolLookup = { it == "ktlint" },
                )
            directTools.writeFile("src/Clean.kt", "package demo\nfun clean() = 1\n")

            val gate = directTools.runSecurityLintGate(gradleSummary = "exit=0", baselineBranch = "main")
            assertFalse("Auto-formatted KtLint must NOT block", gate.blocked)
            assertTrue(gate.ktlintAutoFormatted)
            assertEquals("pass", gate.findings.first { it.tool == "ktlint" }.status)
            assertTrue(gate.checklist.contains("- KtLint: pass (auto-formatted)"))
            assertTrue(calls.any { it.firstOrNull() == "ktlint" && it.contains("--format") && it.contains("src/Clean.kt") })

            // Verify staged content was refreshed to formatted source
            assertEquals("package demo\n\nfun clean() = 1\n", directTools.staged.edit("src/Clean.kt")?.after)

            // Non-auto-fixable lint errors remaining after `ktlint --format` still block cleanly
            val unfixableTools =
                VpsLocalTools(
                    root = File(tempRoot, "item3-unfixable").apply { mkdirs() }.also(::markKtlintEnforced),
                    commandRunner = { args, _ ->
                        when {
                            args.firstOrNull() == "ktlint" && args.contains("--format") -> {
                                VpsLocalTools.CommandResult(1, "")
                            }

                            args.firstOrNull() == "ktlint" -> {
                                VpsLocalTools.CommandResult(1, "src/Bad.kt:1:1: Wildcard import (cannot be auto-corrected)")
                            }

                            else -> {
                                VpsLocalTools.CommandResult(0, "")
                            }
                        }
                    },
                    envProvider = { null },
                    toolLookup = { it == "ktlint" },
                )
            unfixableTools.writeFile("src/Bad.kt", "import java.util.*\nfun bad() = 1\n")
            val blockedGate = unfixableTools.runSecurityLintGate(gradleSummary = "exit=0")
            assertTrue("Non-auto-fixable KtLint violation must still block", blockedGate.blocked)
            assertFalse(blockedGate.ktlintAutoFormatted)
            assertEquals("fail", blockedGate.findings.first { it.tool == "ktlint" }.status)
            assertTrue(blockedGate.feedback.contains("Wildcard import"))

            // End-to-end runner test: planner + worker edits once -> ktlint auto-formats cleanly with zero bounce turns
            rawQueue.clear()
            writtenPaths += "src/Sample.kt"
            rawQueue += textResponse("Plan: write src/Sample.kt and finish")
            rawQueue +=
                toolCallResponse(
                    "w1",
                    "write_file",
                    """{"path":"src/Sample.kt","content":"package demo\nfun sample() = 42\n"}""",
                )
            rawQueue += textResponse("Done editing src/Sample.kt.")

            val runnerFormatted = AtomicInteger(0)
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 6,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir ->
                        VpsLocalTools(
                            root = dir,
                            commandRunner = { args, _ ->
                                when {
                                    args.firstOrNull() == "ktlint" && args.contains("--format") -> {
                                        runnerFormatted.set(1)
                                        File(dir, "src/Sample.kt").writeText("package demo\n\nfun sample() = 42\n")
                                        VpsLocalTools.CommandResult(0, "")
                                    }

                                    args.firstOrNull() == "ktlint" -> {
                                        if (runnerFormatted.get() == 0) {
                                            VpsLocalTools.CommandResult(1, "src/Sample.kt:1:1: NeedBlankLine")
                                        } else {
                                            VpsLocalTools.CommandResult(0, "")
                                        }
                                    }

                                    else -> FakeWorkerChanges.commandResult(args, writtenPaths)
                                }
                            },
                            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
                            githubApiBase = github.url("/").toString().trimEnd('/'),
                            envProvider = { null },
                            toolLookup = { it == "ktlint" },
                        )
                    },
                )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "fix/ktlint-auto",
                    prompt = "Add sample kt function",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            VpsModelBinding("planner", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k", locked = true),
                            VpsModelBinding("implementer", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k"),
                        ),
                    githubToken = "ghp_TestToken1234567890",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-ktlint-auto")
            runner.run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertEquals("Expected exact 3 LLM calls (no ktlint bounce loop)", 3, llm.requestCount)
            assertTrue(
                job.events.any { evt ->
                    evt.type == "security_gate" && JSONObject(evt.data).optBoolean("ktlintAutoFormatted", false)
                },
            )
        }

    @Test
    fun item4GitFetchRefspecBlockedWithHintAndRepeatedGitExit128InjectsLoopBreakerRecoveryHintInRunner() =
        runBlocking {
            val fetchGuardRoot = File(tempRoot, "item4-fetch-guard").apply { mkdirs() }
            val fetchGuardTools =
                VpsLocalTools(
                    root = fetchGuardRoot,
                    commandRunner = { args, _ ->
                        when {
                            args.getOrNull(1) == "symbolic-ref" -> VpsLocalTools.CommandResult(0, "fix/cur\n")
                            else -> VpsLocalTools.CommandResult(0, "")
                        }
                    },
                    shellRunner = { _, _, _ -> throw AssertionError("Refspec overwrite fetch must be blocked before shell") },
                    toolLookup = { false },
                )
            val blockedFetch = fetchGuardTools.runShell("git fetch origin refs/heads/fix/cur:fix/cur")
            assertEquals(126, blockedFetch.exitCode)
            assertTrue(
                "Expected clean 'git fetch origin fix/cur' hint: ${blockedFetch.output}",
                blockedFetch.output.contains("git fetch origin fix/cur"),
            )

            rawQueue.clear()
            rawQueue += textResponse("Plan: check git status then edit")
            // 3 consecutive failing git commands (exit=128) across turns
            rawQueue += toolCallResponse("g1", "run_shell", """{"command":"git checkout --track origin/feat/x"}""")
            rawQueue += toolCallResponse("g2", "run_shell", """{"command":"git checkout --track origin/feat/x"}""")
            rawQueue += toolCallResponse("g3", "run_shell", """{"command":"git checkout --track origin/feat/x"}""")
            writtenPaths += "src/Fixed.kt"
            rawQueue += toolCallResponse("w4", "write_file", """{"path":"src/Fixed.kt","content":"fun fixed() = 1\n"}""")
            rawQueue += textResponse("Done.")

            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    gradleTask = "testDebugUnitTest",
                    maxWorkerTurns = 8,
                    githubApiBase = github.url("/").toString().trimEnd('/'),
                    toolsFactory = { _, dir ->
                        VpsLocalTools(
                            root = dir,
                            commandRunner = { args, _ -> FakeWorkerChanges.commandResult(args, writtenPaths) },
                            shellRunner = { _, _, _ ->
                                VpsLocalTools.CommandResult(
                                    128,
                                    "fatal: refusing to fetch into branch 'refs/heads/fix/loop' checked out at '/opt/workspaces/worktrees/job-9'",
                                )
                            },
                            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL") },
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
                    newBranch = "fix/git-loop-hint",
                    prompt = "Fix git recovery",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            VpsModelBinding("planner", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k", locked = true),
                            VpsModelBinding("implementer", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k"),
                        ),
                    githubToken = "ghp_TestToken1234567890",
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-git-loop-hint")
            runner.run(VpsJobContext(job, registry))

            assertEquals("completed", job.status)
            assertTrue(
                "Expected SSE loop_breaker event on 3x git exit=128",
                job.events.any { evt ->
                    evt.type == "loop_breaker" && JSONObject(evt.data).optInt("gitExitCode", 0) == 128
                },
            )
            // Verify worker turn after the 3rd exit=128 received the RECOVERY HINT in user messages
            val reqs = mutableListOf<RecordedRequest>()
            while (true) reqs += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
            val turn4Body = reqs[4].body.readUtf8()
            assertTrue(
                "Worker must receive targeted git recovery hint immediately: $turn4Body",
                turn4Body.contains("RECOVERY HINT (3x repeated git exit=128)"),
            )
        }

    @Test
    fun item5LargeDiffOver36SymbolsPrioritizesModifiedSymbolsAndCallerWithoutHardStop() {
        val root = File(tempRoot, "item5-large-diff").apply { mkdirs() }
        File(root, "src").mkdirs()
        // 42 unchanged declarations above + 1 diff-modified declaration at bottom of file
        val topDecls = (1..42).joinToString("\n") { "fun unchangedHelper$it(): Int = $it" }
        File(root, "src/Big.kt").writeText(
            """
            package big
            $topDecls
            fun criticalModifiedBottom(): Int = 99
            """.trimIndent(),
        )
        // Caller outside Big.kt references ONLY criticalModifiedBottom -> proves Tier-1 prioritization works
        File(root, "src/BottomCaller.kt").writeText(
            """
            package big
            fun invokeBottom(): Int = criticalModifiedBottom()
            """.trimIndent(),
        )
        val reviewerTools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    when {
                        args.getOrNull(1) == "diff" && args.contains("--name-only") -> {
                            VpsLocalTools.CommandResult(0, "src/Big.kt\u0000")
                        }

                        args.getOrNull(1) == "diff" -> {
                            VpsLocalTools.CommandResult(
                                0,
                                "diff --git a/src/Big.kt b/src/Big.kt\n-fun criticalModifiedBottom(): Int = 1\n+fun criticalModifiedBottom(): Int = 99\n",
                            )
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                toolLookup = { false },
            )
        val context = VpsAdversarialReviewer().assembleContext(reviewerTools, "main")
        assertTrue(context.contains("Call-chain symbols searched: 36/43 (top 36)"))
        assertTrue(context.contains("## Full touched file: src/Big.kt"))
        assertTrue(
            "Diff-modified bottom symbol must beat top 42 unchanged declarations into top-36 blast-radius search",
            context.contains("## Direct call-chain file (rg_search): src/BottomCaller.kt"),
        )
    }

    @Test
    fun item6WipCheckpointDefaultsToLocalCommitWithoutRemotePush() {
        val root = File(tempRoot, "item6-wip-local").apply { mkdirs() }
        File(root, "src").mkdirs()
        File(root, "src/Wip.kt").writeText("fun wip() = 1\n")
        val gitCalls = CopyOnWriteArrayList<List<String>>()
        val tools =
            VpsLocalTools(
                root = root,
                commandRunner = { args, _ ->
                    gitCalls += args
                    when {
                        args.take(3) == listOf("git", "status", "--porcelain") -> {
                            VpsLocalTools.CommandResult(0, " M src/Wip.kt\n")
                        }

                        args.take(2) == listOf("git", "rev-parse") -> {
                            VpsLocalTools.CommandResult(0, "1234567890abcdef\n")
                        }

                        else -> {
                            VpsLocalTools.CommandResult(0, "")
                        }
                    }
                },
                toolLookup = { false },
            )
        val spec = VpsJobSpec(repo = "Suarez1907/Tessera", baseBranch = "main", newBranch = "fix/wip-opt-in", prompt = "wip")
        assertFalse(spec.pushWipCheckpoint)

        val wipRes =
            tools.commitAndPushWipCheckpoint(
                newBranch = spec.newBranch,
                baseBranch = spec.baseBranch,
                repo = spec.repo,
                githubToken = "ghp_TestToken1234567890",
                pushToRemote = spec.pushWipCheckpoint,
            )
        assertTrue(wipRes.committed)
        assertFalse(wipRes.pushed)
        assertTrue(gitCalls.none { it.contains("push") })
    }

    @Test
    fun narrationAndFinishWithoutChangesDoNotStartFinalVerification() =
        runBlocking {
            rawQueue += textResponse("Plan: inspect the repository")
            rawQueue += toolCallResponse("read", "list_files", """{"path":"."}""")
            rawQueue += textResponse("I will edit the file now.")
            rawQueue += toolCallResponse("finish", "finish", """{"summary":"Inspected the repository"}""")
            val gradleCalls = AtomicInteger()
            val runner =
                VpsWheelJobRunner(
                    workspacesRoot = tempRoot,
                    maxWorkerTurns = 3,
                    toolsFactory = { _, dir ->
                        VpsLocalTools(
                            root = dir,
                            commandRunner = { _, _ -> VpsLocalTools.CommandResult(0, "") },
                            gradleRunner = {
                                gradleCalls.incrementAndGet()
                                VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                            },
                            envProvider = { null },
                            toolLookup = { false },
                        )
                    },
                )
            val spec =
                VpsJobSpec(
                    repo = "Suarez1907/Tessera",
                    baseBranch = "main",
                    newBranch = "fix/empty-diff",
                    prompt = "Fix the problem",
                    enableCriticReview = false,
                    bindings =
                        listOf(
                            VpsModelBinding("planner", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k", locked = true),
                            VpsModelBinding("implementer", "openai", "gpt-5.4", llm.url("/v1").toString().trimEnd('/'), "k"),
                        ),
                )
            val registry = VpsJobRegistry()
            val job = registry.create(spec, "job-empty-diff")
            val error = runCatching { runner.run(VpsJobContext(job, registry)) }.exceptionOrNull()

            assertEquals(0, gradleCalls.get())
            assertEquals(4, llm.requestCount)
            assertTrue(job.events.any { it.type == "tool" && JSONObject(it.data).optString("tool") == "finish" })
            assertNotNull(error)
        }

    private fun textResponse(content: String): String {
        val msgObj = JSONObject().put("role", "assistant").put("content", content)
        return JSONObject()
            .put("choices", JSONArray().put(JSONObject().put("message", msgObj)))
            .put("usage", JSONObject().put("prompt_tokens", 100).put("completion_tokens", 20))
            .toString()
    }

    private fun toolCallResponse(
        callId: String,
        toolName: String,
        argumentsJson: String,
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
            ).put("usage", JSONObject().put("prompt_tokens", 150).put("completion_tokens", 25))
            .toString()
    }
}
