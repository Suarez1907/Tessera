package com.suarez.coder.vps.verify

import com.suarez.coder.vps.FakeWorkerChanges
import com.suarez.coder.vps.VpsJobContext
import com.suarez.coder.vps.VpsJobRegistry
import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.VpsWheelJobRunner
import com.suarez.coder.vps.test.SmartAffectedTestPlanner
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class SpeculativeGuardAndPlannerWiringTest {
    private val writtenPaths = CopyOnWriteArrayList<String>()
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `guard warns on blind edit of unread existing file and stays quiet after read or for new files`() {
        val worktree = tempFolder.newFolder("guard-warn")
        val existing =
            File(worktree, "vps-runner/src/main/kotlin/demo/Existing.kt").apply {
                parentFile.mkdirs()
                writeText("package demo\nfun value() = 1\n")
            }
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-warn", BlindEditPolicy.WARN)

        // New file creation is never flagged as a blind edit.
        val newFileOutcome =
            session.evaluateEdit(
                worktree.toPath(),
                "job-warn",
                "vps-runner/src/main/kotlin/demo/NewFile.kt",
                fileExists = false,
            )
        assertTrue(newFileOutcome.allowed)
        assertFalse(newFileOutcome.blindEdit)
        assertNull(newFileOutcome.warning)

        // Blind edit on unread existing file warns cleanly without blocking.
        val blindOutcome =
            session.evaluateEdit(
                worktree.toPath(),
                "job-warn",
                "vps-runner/src/main/kotlin/demo/Existing.kt",
                fileExists = existing.isFile,
            )
        assertTrue(blindOutcome.allowed)
        assertTrue(blindOutcome.blindEdit)
        assertNotNull(blindOutcome.warning)
        val sse = blindOutcome.toSsePayload("patch_file")
        assertEquals("warned", sse.getString("action"))
        assertTrue(sse.getString("message").isNotBlank())

        // After reading the file, subsequent edits produce no blind-edit warning.
        session.recordRead("./vps-runner/src/main/kotlin/demo/Existing.kt")
        assertTrue(session.isFileKnown("vps-runner/src/main/kotlin/demo/Existing.kt"))
        val readOutcome =
            session.evaluateEdit(
                worktree.toPath(),
                "job-warn",
                "vps-runner/src/main/kotlin/demo/Existing.kt",
                fileExists = true,
            )
        assertTrue(readOutcome.allowed)
        assertFalse(readOutcome.blindEdit)
        assertNull(readOutcome.warning)
    }

    @Test
    fun `write_file over an unread existing file is blocked under default WARN policy until read`() {
        val worktree = tempFolder.newFolder("guard-write-block")
        val rel = "app/src/main/java/demo/Big.kt"
        File(worktree, rel).apply {
            parentFile.mkdirs()
            writeText((1..124).joinToString("\n") { "val line$it = $it" })
        }
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-write", BlindEditPolicy.WARN)

        val blocked = session.evaluateEdit(worktree.toPath(), "job-write", rel, fileExists = true, tool = "write_file")
        assertFalse(blocked.allowed)
        assertTrue(blocked.blindEdit)
        val warning = blocked.warning.orEmpty()
        assertTrue("warning must tell the worker to read first: $warning", warning.contains("read_file"))
        assertTrue("warning must point to patch_file: $warning", warning.contains("patch_file"))
        assertEquals("blocked", blocked.toSsePayload("write_file").getString("action"))

        session.recordRead(rel)
        val afterRead = session.evaluateEdit(worktree.toPath(), "job-write", rel, fileExists = true, tool = "write_file")
        assertTrue(afterRead.allowed)
        assertFalse(afterRead.blindEdit)
    }

    @Test
    fun `write_file for a brand-new file and patch_file on an unread file keep their behavior`() {
        val worktree = tempFolder.newFolder("guard-write-allow")
        val rel = "src/Existing.kt"
        File(worktree, rel).apply {
            parentFile.mkdirs()
            writeText("package demo\nfun v() = 1\n")
        }
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-allow", BlindEditPolicy.WARN)

        val newFile =
            session.evaluateEdit(worktree.toPath(), "job-allow", "src/Brand/New.kt", fileExists = false, tool = "write_file")
        assertTrue(newFile.allowed)
        assertFalse(newFile.blindEdit)
        assertNull(newFile.warning)

        val patchUnread = session.evaluateEdit(worktree.toPath(), "job-allow", rel, fileExists = true, tool = "patch_file")
        assertTrue("patch_file keeps the WARN behavior and stays allowed", patchUnread.allowed)
        assertTrue(patchUnread.blindEdit)
        assertNotNull(patchUnread.warning)
    }

    @Test
    fun `write_file is allowed on a file the job already wrote even without a read`() {
        val worktree = tempFolder.newFolder("guard-write-written")
        val rel = "src/Written.kt"
        File(worktree, rel).apply {
            parentFile.mkdirs()
            writeText("package demo\n")
        }
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-written", BlindEditPolicy.WARN)
        session.recordWritten(rel)

        val outcome = session.evaluateEdit(worktree.toPath(), "job-written", rel, fileExists = true, tool = "write_file")
        assertTrue(outcome.allowed)
        assertFalse(outcome.blindEdit)
    }

    @Test
    fun `blocked edit marks exact path as awaiting read until it is read`() {
        val worktree = tempFolder.newFolder("guard-await")
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-await", BlindEditPolicy.BLOCK)
        assertFalse(session.hasBlockedEditAwaitingRead("src/Unread.kt"))
        assertFalse(session.evaluateEdit(worktree.toPath(), "job-await", "src/Unread.kt", fileExists = true).allowed)
        assertTrue(session.hasBlockedEditAwaitingRead("./src/Unread.kt"))
        assertFalse(session.hasBlockedEditAwaitingRead("src/Other.kt"))
        session.recordRead("src/Unread.kt")
        assertFalse(session.hasBlockedEditAwaitingRead("src/Unread.kt"))
    }

    @Test
    fun `guard blocks blind edit in BLOCK mode until file is read or created`() {
        val worktree = tempFolder.newFolder("guard-block")
        val session = SpeculativeEditGuardSession.forWorktree(worktree, "job-block", BlindEditPolicy.BLOCK)

        // New file creation is still allowed in BLOCK mode.
        val newOutcome = session.evaluateEdit(worktree.toPath(), "job-block", "src/NewOne.kt", fileExists = false)
        assertTrue(newOutcome.allowed)
        assertFalse(newOutcome.blindEdit)

        // Unread existing file is blocked.
        val blocked = session.evaluateEdit(worktree.toPath(), "job-block", "src/Unread.kt", fileExists = true)
        assertFalse(blocked.allowed)
        assertTrue(blocked.blindEdit)
        assertNotNull(blocked.warning)
        val sse = blocked.toSsePayload("write_file")
        assertEquals("blocked", sse.getString("action"))
        assertTrue(sse.getString("message").isNotBlank())

        // Once read, editing is allowed.
        session.recordRead("src/Unread.kt")
        val allowed = session.evaluateEdit(worktree.toPath(), "job-block", "src/Unread.kt", fileExists = true)
        assertTrue(allowed.allowed)
        assertFalse(allowed.blindEdit)
    }

    @Test
    fun `guard captures speculative git checkpoint on high-risk edit and rolls back on failure regression`() {
        val worktree = tempFolder.newFolder("guard-git")
        initGitRepo(worktree)
        val target =
            File(worktree, "vps-runner/src/main/kotlin/demo/CoreApi.kt").apply {
                parentFile.mkdirs()
                writeText("package demo\nclass CoreApi { fun ping() = 1 }\n")
            }
        repeat(4) { i ->
            File(worktree, "vps-runner/src/main/kotlin/demo/Caller$i.kt").writeText(
                "package demo\nclass Caller$i { fun run() = CoreApi().ping() }\n",
            )
        }
        git(worktree, "add", "-A")
        git(worktree, "commit", "-m", "baseline")

        val session =
            SpeculativeEditGuardSession.forWorktree(
                worktreeDir = worktree,
                jobId = "job-git",
                policy = BlindEditPolicy.WARN,
                riskThresholdScore = 0.1,
                riskAffectedFileCount = 1,
            )
        session.recordRead("vps-runner/src/main/kotlin/demo/CoreApi.kt")
        val outcome = session.evaluateEdit(worktree.toPath(), "job-git", "vps-runner/src/main/kotlin/demo/CoreApi.kt", fileExists = true)
        assertTrue(outcome.allowed)
        assertFalse(outcome.blindEdit)
        assertTrue("Expected speculative checkpoint capture for high-risk edit", outcome.snapshotCaptured)
        assertTrue(outcome.toSsePayload("patch_file").getString("message").isNotBlank())

        // Mutate file and simulate failure regression -> rollback restores baseline.
        target.writeText("package demo\nclass CoreApi { fun ping() = BROKEN }\n")
        val rollback = session.rollbackIfWorse(previousFailureCount = 1, currentFailureCount = 4)
        assertTrue(rollback.rolledBack)
        assertTrue(target.readText().contains("fun ping() = 1"))
        val rollbackSse = session.rollbackSsePayload(rollback, 1, 4)
        assertTrue(rollbackSse.getString("message").isNotBlank())

        session.pruneAll()
    }

    @Test
    fun `smart planner narrows jvm-only fast-verify to call-graph affected tests`() {
        val repo = tempFolder.newFolder("smart-repo")
        createGradleRepoSkeleton(repo)
        File(repo, "vps-runner/src/main/kotlin/demo/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass Calc { fun add(a: Int, b: Int) = a + b }\n")
        }
        File(repo, "vps-runner/src/test/kotlin/demo/CalcTest.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass CalcTest { fun checks() = Calc().add(1, 2) }\n")
        }
        File(repo, "vps-runner/src/test/kotlin/demo/CalcCallerTest.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass CalcCallerTest { fun caller() = Calc().add(3, 4) }\n")
        }

        val res =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = listOf("vps-runner/src/main/kotlin/demo/Calc.kt"),
                isFinalGate = false,
                repoRoot = repo,
            )

        assertTrue(res.narrowed)
        assertEquals(":vps-runner:test", res.task)
        assertNotNull(res.testsFilter)
        val filterTokens = res.testsFilter!!.split(" --tests ").toSet()
        assertEquals(setOf("CalcTest", "CalcCallerTest"), filterTokens)
        assertNotNull(res.smartPlan)
        assertFalse(res.smartPlan!!.fallbackToFull)

        val gradleCmd = VpsLocalTools.buildGradleCommand(res.task, tests = res.testsFilter)
        assertTrue(gradleCmd.contains(":vps-runner:test"))
        assertTrue(gradleCmd.contains("CalcTest"))
        assertTrue(gradleCmd.contains("CalcCallerTest"))

        val sse = res.toSsePayload()
        assertEquals("smart_affected_test_planner", sse.getString("planner"))
        assertTrue(sse.getString("message").isNotBlank())
    }

    @Test
    fun `smart planner falls back safely to full module tests when no affected test classes exist or full verify is required`() {
        val repo = tempFolder.newFolder("smart-fallback-repo")
        createGradleRepoSkeleton(repo)
        File(repo, "vps-runner/src/main/kotlin/demo/Orphan.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass Orphan { fun noop() = Unit }\n")
        }

        // Empty targeted test list -> safe fallback to full module task.
        val emptyTarget =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = listOf("vps-runner/src/main/kotlin/demo/Orphan.kt"),
                isFinalGate = false,
                repoRoot = repo,
            )
        assertFalse(emptyTarget.narrowed)
        assertEquals(":vps-runner:test", emptyTarget.task)
        assertNull(emptyTarget.testsFilter)

        // Blast radius > maxTargetedTests -> planner requests full fallback.
        val fanOut =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = listOf("vps-runner/src/main/kotlin/demo/Orphan.kt"),
                isFinalGate = false,
                repoRoot = repo,
                smartTestPlanner = SmartAffectedTestPlanner(maxTargetedTests = 0),
            )
        assertFalse(fanOut.narrowed)
        assertEquals(":vps-runner:test", fanOut.task)
        assertNull(fanOut.testsFilter)
        assertTrue(fanOut.smartPlan!!.fallbackToFull)

        // Final gate never narrows even when test files exist.
        File(repo, "vps-runner/src/test/kotlin/demo/OrphanTest.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass OrphanTest { fun t() = Orphan().noop() }\n")
        }
        val finalGate =
            FastVerifyWiring.resolveFastVerifyGradle(
                configuredTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                changedPaths = listOf("vps-runner/src/main/kotlin/demo/Orphan.kt"),
                isFinalGate = true,
                repoRoot = repo,
            )
        assertFalse(finalGate.narrowed)
        assertEquals(":vps-runner:test", finalGate.task)
        assertNull(finalGate.testsFilter)
    }

    @Test
    fun `runner warns on blind edit, skips warning after read, and runs SmartAffectedTestPlanner targeted tests`() =
        runBlocking {
            val llm = MockWebServer()
            val github = MockWebServer()
            val calcPath = "vps-runner/src/main/kotlin/demo/Calc.kt"
            val newPath = "vps-runner/src/main/kotlin/demo/BrandNew.kt"
            val responses =
                ArrayDeque(
                    listOf(
                        textResponse("Plan: update $calcPath and add $newPath"),
                        // Turn 1: blind patch on unread existing Calc.kt -> WARN mode allows + emits warning SSE
                        toolCallResponse(
                            "c1",
                            "patch_file",
                            JSONObject()
                                .put("path", calcPath)
                                .put("old_block", "fun add(a: Int, b: Int) = a + b")
                                .put("new_block", "fun add(a: Int, b: Int) = a + b + 0")
                                .toString(),
                        ),
                        // Turn 2: read Calc.kt, then create BrandNew.kt (no warning on read or new file)
                        toolCallResponse("c2", "read_file", JSONObject().put("path", calcPath).toString()),
                        // Turn 3: patch Calc.kt again after read_file -> no second blind warning
                        toolCallResponse(
                            "c3",
                            "patch_file",
                            JSONObject()
                                .put("path", calcPath)
                                .put("old_block", "fun add(a: Int, b: Int) = a + b + 0")
                                .put("new_block", "fun add(a: Int, b: Int) = (a + b)")
                                .toString(),
                        ),
                        // Turn 4: create brand-new file -> never triggers blind warning
                        toolCallResponse(
                            "c4",
                            "write_file",
                            JSONObject()
                                .put("path", newPath)
                                .put("content", "package demo\nfun brandNew() = 7\n")
                                .toString(),
                        ),
                        // Turn 5: inner-loop run_gradle -> SmartAffectedTestPlanner targets CalcTest + CalcCallerTest
                        toolCallResponse("c5", "run_gradle", JSONObject().put("task", "testDebugUnitTest").toString()),
                        // Turn 6: finish -> finalVerify runs full :vps-runner:test
                        textResponse("Done."),
                    ),
                )
            llm.dispatcher = queueDispatcher(responses)
            github.dispatcher = draftPrDispatcher()
            llm.start()
            github.start()
            try {
                val root = tempFolder.newFolder("e2e-warn-worktrees")
                val recordedGradleTasks = CopyOnWriteArrayList<String>()
                val runner =
                    VpsWheelJobRunner(
                        workspacesRoot = root,
                        gradleTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                        maxWorkerTurns = 8,
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        toolsFactory = { _, dir ->
                            seedCalcGradleRepo(dir)
                            fakeTools(
                                dir = dir,
                                githubApiBase = github.url("/").toString().trimEnd('/'),
                                recordedGradleTasks = recordedGradleTasks,
                                changedFilesProvider = { listOf(calcPath) },
                            )
                        },
                    )
                val job = runJob(runner, llm, "job-e2e-warn")
                assertEquals("Expected completed status, got ${job.status}", "completed", job.status)

                // Every SSE event carries a non-blank "message".
                assertEverySseEventHasNonBlankMessage(job.events)

                // Exactly one blind-edit warning for the initial unread patch on Calc.kt.
                val guardEvents = job.events.filter { it.type == "speculative_edit_guard" }.map { JSONObject(it.data) }
                val blindWarnings = guardEvents.filter { it.optBoolean("blindEdit", false) }
                assertEquals(1, blindWarnings.size)
                assertEquals("warned", blindWarnings.first().getString("action"))
                assertEquals(calcPath, blindWarnings.first().getString("path"))
                assertTrue(blindWarnings.first().getString("message").isNotBlank())

                // Inner run_gradle used SmartAffectedTestPlanner with both CalcTest and CalcCallerTest.
                val fastEvent = job.events.firstOrNull { it.type == "fast_verify" }
                assertNotNull("Expected fast_verify SSE event", fastEvent)
                val fastJson = JSONObject(fastEvent!!.data)
                assertEquals("smart_affected_test_planner", fastJson.getString("planner"))
                assertEquals(":vps-runner:test", fastJson.getString("task"))
                assertEquals(setOf("CalcTest", "CalcCallerTest"), fastJson.getString("tests").split(" --tests ").toSet())
                assertTrue(fastJson.getString("message").isNotBlank())

                assertEquals(2, recordedGradleTasks.size)
                assertTrue(recordedGradleTasks[0].startsWith(":vps-runner:test --tests "))
                assertTrue(recordedGradleTasks[0].contains("CalcTest"))
                assertTrue(recordedGradleTasks[0].contains("CalcCallerTest"))
                assertEquals(":vps-runner:test", recordedGradleTasks[1])
            } finally {
                llm.shutdown()
                github.shutdown()
            }
        }

    @Test
    fun `runner in BLOCK mode blocks unread edit until read_file and falls back to full suite when planner finds no tests`() =
        runBlocking {
            val llm = MockWebServer()
            val github = MockWebServer()
            val soloPath = "vps-runner/src/main/kotlin/demo/Solo.kt"
            val responses =
                ArrayDeque(
                    listOf(
                        textResponse("Plan: update $soloPath"),
                        // Turn 1: blind patch on unread Solo.kt -> BLOCKED by SpeculativeEditGuard
                        toolCallResponse(
                            "b1",
                            "patch_file",
                            JSONObject()
                                .put("path", soloPath)
                                .put("old_block", "fun solo() = 1")
                                .put("new_block", "fun solo() = 2")
                                .toString(),
                        ),
                        // Turn 2: read Solo.kt first
                        toolCallResponse("b2", "read_file", JSONObject().put("path", soloPath).toString()),
                        // Turn 3: retry patch on Solo.kt -> now allowed!
                        toolCallResponse(
                            "b3",
                            "patch_file",
                            JSONObject()
                                .put("path", soloPath)
                                .put("old_block", "fun solo() = 1")
                                .put("new_block", "fun solo() = 2")
                                .toString(),
                        ),
                        // Turn 4: inner run_gradle -> no matching test files in call graph -> full :vps-runner:test fallback
                        toolCallResponse("b4", "run_gradle", JSONObject().put("task", "testDebugUnitTest").toString()),
                        // Turn 5: finish -> finalVerify runs full :vps-runner:test
                        textResponse("Done."),
                    ),
                )
            llm.dispatcher = queueDispatcher(responses)
            github.dispatcher = draftPrDispatcher()
            llm.start()
            github.start()
            try {
                val root = tempFolder.newFolder("e2e-block-worktrees")
                val recordedGradleTasks = CopyOnWriteArrayList<String>()
                var soloFileRef: File? = null
                val runner =
                    VpsWheelJobRunner(
                        workspacesRoot = root,
                        gradleTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                        maxWorkerTurns = 8,
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        blindEditPolicy = BlindEditPolicy.BLOCK,
                        toolsFactory = { _, dir ->
                            createGradleRepoSkeleton(dir)
                            soloFileRef =
                                File(dir, soloPath).apply {
                                    parentFile.mkdirs()
                                    writeText("package demo\nfun solo() = 1\n")
                                }
                            fakeTools(
                                dir = dir,
                                githubApiBase = github.url("/").toString().trimEnd('/'),
                                recordedGradleTasks = recordedGradleTasks,
                                changedFilesProvider = { listOf(soloPath) },
                            )
                        },
                    )
                val job = runJob(runner, llm, "job-e2e-block")
                assertEquals("Expected completed status, got ${job.status}", "completed", job.status)
                assertEverySseEventHasNonBlankMessage(job.events)

                val guardEvents = job.events.filter { it.type == "speculative_edit_guard" }.map { JSONObject(it.data) }
                assertEquals(1, guardEvents.size)
                assertEquals("blocked", guardEvents.first().getString("action"))
                assertFalse(guardEvents.first().getBoolean("allowed"))
                assertTrue(guardEvents.first().getString("message").isNotBlank())

                // After read_file, the retry succeeded and updated Solo.kt.
                assertNotNull(soloFileRef)
                assertTrue(soloFileRef!!.readText().contains("fun solo() = 2"))

                // SmartAffectedTestPlanner found no test files -> safely fell back to full module suite (no narrowed fast_verify).
                assertNull(job.events.firstOrNull { it.type == "fast_verify" })
                assertEquals(listOf(":vps-runner:test", ":vps-runner:test"), recordedGradleTasks)
            } finally {
                llm.shutdown()
                github.shutdown()
            }
        }

    private suspend fun runJob(
        runner: VpsWheelJobRunner,
        llm: MockWebServer,
        jobId: String,
    ): VpsJobRegistry.Job {
        val baseUrl = llm.url("/v1").toString().trimEnd('/')
        val spec =
            VpsJobSpec(
                repo = "Suarez1907/coder",
                baseBranch = "main",
                newBranch = "feat/p12a-$jobId",
                prompt = "Update Kotlin source and verify",
                enableCriticReview = false,
                parallelSwarmEnabled = false,
                bindings =
                    listOf(
                        VpsModelBinding("planner", "google", "gemini-4-carbon", baseUrl, "sk-test", locked = true),
                        VpsModelBinding("implementer", "openrouter", "qwen/qwen4-max", baseUrl, "sk-test"),
                    ),
                githubToken = "ghp_testtoken123456",
            )
        val registry = VpsJobRegistry()
        val job = registry.create(spec, jobId)
        runner.run(VpsJobContext(job, registry))
        return job
    }

    private fun assertEverySseEventHasNonBlankMessage(events: List<VpsJobRegistry.StoredEvent>) {
        assertTrue("Expected at least one SSE event", events.isNotEmpty())
        for (event in events) {
            val json = JSONObject(event.data)
            assertTrue(
                "SSE event '${event.type}' must carry a non-blank 'message': ${event.data}",
                json.optString("message").isNotBlank(),
            )
        }
    }

    private fun createGradleRepoSkeleton(dir: File) {
        dir.mkdirs()
        File(dir, "gradlew").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        File(dir, "build.gradle.kts").writeText("plugins {}\n")
        File(dir, "vps-runner/build.gradle.kts").apply {
            parentFile.mkdirs()
            writeText("plugins {}\n")
        }
    }

    private fun seedCalcGradleRepo(dir: File) {
        createGradleRepoSkeleton(dir)
        File(dir, "vps-runner/src/main/kotlin/demo/Calc.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass Calc {\n    fun add(a: Int, b: Int) = a + b\n}\n")
        }
        File(dir, "vps-runner/src/test/kotlin/demo/CalcTest.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass CalcTest { fun checks() = Calc().add(1, 2) }\n")
        }
        File(dir, "vps-runner/src/test/kotlin/demo/CalcCallerTest.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nclass CalcCallerTest { fun caller() = Calc().add(3, 4) }\n")
        }
    }

    private fun fakeTools(
        dir: File,
        githubApiBase: String,
        recordedGradleTasks: MutableList<String>,
        changedFilesProvider: () -> List<String>,
    ): VpsLocalTools {
        val cmdRunner =
            VpsLocalTools.CommandRunner { cmd, _ ->
                when {
                    cmd.take(3) == listOf("git", "status", "--porcelain") -> {
                        val out = changedFilesProvider().joinToString("\n") { " M $it" } + "\n"
                        VpsLocalTools.CommandResult(0, out)
                    }

                    cmd.take(2) == listOf("git", "rev-parse") -> {
                        VpsLocalTools.CommandResult(0, "abc1234\n")
                    }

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

    private fun queueDispatcher(responses: ArrayDeque<String>): Dispatcher =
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

    private fun draftPrDispatcher(): Dispatcher =
        object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse()
                    .setResponseCode(201)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"html_url":"https://github.com/Suarez1907/coder/pull/101","number":101,"draft":true}""")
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

    private fun initGitRepo(dir: File) {
        git(dir, "init")
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
        git(dir, "commit", "--allow-empty", "-m", "initial")
    }

    private fun git(
        dir: File,
        vararg args: String,
    ) {
        val pb = ProcessBuilder("git", *args).directory(dir)
        val p = pb.start()
        val code = p.waitFor()
        if (code != 0) {
            throw RuntimeException("git ${args.joinToString()} failed: ${p.errorStream.bufferedReader().readText()}")
        }
    }
}
