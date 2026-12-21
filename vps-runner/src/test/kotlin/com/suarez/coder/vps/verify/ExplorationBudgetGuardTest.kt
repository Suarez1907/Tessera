package com.suarez.coder.vps.verify

import com.suarez.coder.vps.ToolOutputBudget
import com.suarez.coder.vps.VpsAdversarialReviewer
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class ExplorationBudgetGuardTest {
    private val writtenPaths = CopyOnWriteArrayList<String>()
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `duplicate unchanged read_file short-circuits immediately and resets after file edit`() {
        val guard = ExplorationBudgetGuard()
        val readRange1 = JSONObject().put("path", "./src/Foo.kt").put("start_line", 1).put("end_line", 50)
        val readRange1Normalized = JSONObject().put("path", "src/Foo.kt").put("start_line", 1).put("end_line", 50)
        val readRange2 = JSONObject().put("path", "src/Foo.kt").put("start_line", 51).put("end_line", 100)

        // First read of range 1..50 succeeds.
        val first = guard.evaluate("read_file", readRange1)
        assertTrue(first.allowed)
        assertEquals(ExplorationBudgetGuard.Action.ALLOW, first.action)
        assertFalse(first.duplicateRead)
        assertEquals(1, guard.consecutiveCount())

        // Exact same unchanged (path, startLine, endLine) on 2nd attempt is short-circuited immediately.
        val dup = guard.evaluate("read_file", readRange1Normalized)
        assertFalse(dup.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, dup.action)
        assertTrue(dup.duplicateRead)
        assertTrue(dup.shouldEmitSse)
        assertNotNull(dup.directive)
        assertTrue(dup.directive!!.contains("src/Foo.kt:1-50"))
        val dupSse = dup.toSsePayload("read_file")
        assertEquals("blocked_duplicate_read", dupSse.getString("action"))
        assertTrue(dupSse.getString("message").isNotBlank())

        // Different line range on the same file is still allowed.
        val secondRange = guard.evaluate("read_file", readRange2)
        assertTrue(secondRange.allowed)
        assertFalse(secondRange.duplicateRead)

        // Editing a DIFFERENT file resets consecutive exploration counter, but keeps Foo.kt read signature.
        val editOther = guard.evaluate("patch_file", JSONObject().put("path", "src/Bar.kt"))
        assertTrue(editOther.allowed)
        assertEquals(ExplorationBudgetGuard.Action.EDIT_RESET, editOther.action)
        assertEquals(0, guard.consecutiveCount())
        val stillDupFoo = guard.evaluate("read_file", readRange1)
        assertFalse(stillDupFoo.allowed)
        assertTrue(stillDupFoo.duplicateRead)

        // Editing Foo.kt itself invalidates Foo.kt read signatures so re-reading range 1..50 is allowed again.
        val editFoo = guard.evaluate("write_file", JSONObject().put("path", "src/Foo.kt"))
        assertTrue(editFoo.allowed)
        assertEquals(0, guard.consecutiveCount())
        val freshReadAfterEdit = guard.evaluate("read_file", readRange1)
        assertTrue(freshReadAfterEdit.allowed)
        assertFalse(freshReadAfterEdit.duplicateRead)
        assertEquals(1, guard.consecutiveCount())
    }

    @Test
    fun `20-step warning threshold and 40-step read_file and list_files block keep rg_search and edits allowed`() {
        val guard = ExplorationBudgetGuard()

        // Steps 1..19: allowed with no warning.
        for (i in 1..19) {
            val tool =
                when (i % 5) {
                    0 -> "list_files"
                    1 -> "read_file"
                    2 -> "rg_search"
                    3 -> "find_files"
                    else -> "glob"
                }
            val args = JSONObject().put("path", "src/File$i.kt").put("query", "sym$i")
            val decision = guard.evaluate(tool, args)
            assertTrue("Step $i ($tool) should be allowed", decision.allowed)
            assertEquals(ExplorationBudgetGuard.Action.ALLOW, decision.action)
            assertNull(decision.warning)
            assertFalse(decision.shouldEmitSse)
        }
        assertEquals(19, guard.consecutiveCount())

        // Step 20: exact steering warning + SSE event with non-blank message.
        val warnDecision = guard.evaluate("read_file", JSONObject().put("path", "src/File20.kt"))
        assertTrue(warnDecision.allowed)
        assertEquals(ExplorationBudgetGuard.Action.WARN_THRESHOLD, warnDecision.action)
        assertEquals(20, warnDecision.consecutiveExplorationCalls)
        assertEquals(
            "Art arda 20 keşif adımı düzenleme yapmadan geçti; elindeki bilgilerle hemen planını netleştir ve düzenlemeye başla",
            warnDecision.warning,
        )
        assertTrue(warnDecision.shouldEmitSse)
        val warnSse = warnDecision.toSsePayload("read_file")
        assertEquals("warn", warnSse.getString("action"))
        assertTrue(warnSse.getString("message").isNotBlank())

        // Steps 21..39: allowed without spamming warning SSE.
        for (i in 21..39) {
            val d = guard.evaluate("read_file", JSONObject().put("path", "src/File$i.kt"))
            assertTrue("Step $i should still be allowed", d.allowed)
            assertEquals(ExplorationBudgetGuard.Action.ALLOW, d.action)
            assertFalse(d.shouldEmitSse)
        }
        assertEquals(39, guard.consecutiveCount())

        // Step 40: read_file is BLOCKED.
        val blockedRead = guard.evaluate("read_file", JSONObject().put("path", "src/File40.kt"))
        assertFalse(blockedRead.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_BUDGET_EXHAUSTED, blockedRead.action)
        assertEquals(39, blockedRead.consecutiveExplorationCalls)
        assertTrue(blockedRead.shouldEmitSse)
        assertNotNull(blockedRead.directive)
        assertTrue(blockedRead.directive!!.contains("rg_search"))
        val blockedSse = blockedRead.toSsePayload("read_file")
        assertEquals("blocked_budget_exhausted", blockedSse.getString("action"))
        assertTrue(blockedSse.getString("message").isNotBlank())

        // Step 41: list_files is also BLOCKED.
        val blockedList = guard.evaluate("list_files", JSONObject().put("path", "src"))
        assertFalse(blockedList.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_BUDGET_EXHAUSTED, blockedList.action)

        // Targeted rg_search remains ALLOWED even after hitting the 40-step cap!
        val allowedSearch = guard.evaluate("rg_search", JSONObject().put("query", "class Target").put("path", "src"))
        assertTrue("rg_search must remain allowed at >= 40 steps", allowedSearch.allowed)
        assertEquals(ExplorationBudgetGuard.Action.ALLOW, allowedSearch.action)

        // Mutating edit tool remains ALLOWED and resets the counter to 0.
        val editDecision = guard.evaluate("patch_file", JSONObject().put("path", "src/File1.kt"))
        assertTrue(editDecision.allowed)
        assertEquals(ExplorationBudgetGuard.Action.EDIT_RESET, editDecision.action)
        assertEquals(0, guard.consecutiveCount())

        // After edit reset, read_file and list_files are allowed again!
        assertTrue(guard.evaluate("read_file", JSONObject().put("path", "src/File40.kt")).allowed)
        assertTrue(guard.evaluate("list_files", JSONObject().put("path", "src")).allowed)
        assertEquals(2, guard.consecutiveCount())
    }

    @Test
    fun `all mutating edit tools reset counter and re-arm steering warning`() {
        val guard = ExplorationBudgetGuard(warnThreshold = 2, blockThreshold = 4)
        for (editTool in listOf("write_file", "edit_file", "patch_file", "replace_in_file", "apply_patch", "delete_file")) {
            assertTrue(guard.evaluate("list_files", JSONObject().put("path", "src/$editTool")).allowed)
            val warned = guard.evaluate("rg_search", JSONObject().put("query", editTool))
            assertEquals(ExplorationBudgetGuard.Action.WARN_THRESHOLD, warned.action)
            assertEquals(2, guard.consecutiveCount())

            val reset = guard.evaluate(editTool, JSONObject().put("path", "src/Edited.kt"))
            assertTrue(reset.allowed)
            assertEquals(ExplorationBudgetGuard.Action.EDIT_RESET, reset.action)
            assertEquals(0, guard.consecutiveCount())
        }
    }

    @Test
    fun `shifted or partly uncovered line range of the same file is allowed`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 50)).allowed)

        // Overlaps the earlier read but reaches line 51..100 that was never requested.
        val shifted = guard.evaluate("read_file", range("src/Foo.kt", 40, 100))
        assertTrue(shifted.allowed)
        assertFalse(shifted.duplicateRead)
        assertEquals(ExplorationBudgetGuard.Action.ALLOW, shifted.action)

        // A window that starts right after all earlier reads is also new.
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 101, 150)).allowed)
        assertEquals(3, guard.trackedReadCount())
    }

    @Test
    fun `exact repeat of a requested range is blocked until the file is edited`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 10, 20)).allowed)

        val repeat = guard.evaluate("read_file", range("src/Foo.kt", 10, 20))
        assertFalse(repeat.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, repeat.action)
        assertTrue(repeat.directive!!.contains("src/Foo.kt:10-20"))

        assertTrue(guard.evaluate("write_file", JSONObject().put("path", "src/Foo.kt")).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 10, 20)).allowed)
    }

    @Test
    fun `sub-range of a single earlier read is blocked`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 100)).allowed)

        val sub = guard.evaluate("read_file", range("src/Foo.kt", 10, 20))
        assertFalse(sub.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, sub.action)
        assertTrue(sub.directive!!.contains("src/Foo.kt:10-20"))
    }

    @Test
    fun `range covered jointly by two earlier reads is blocked`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 50)).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 51, 100)).allowed)

        val joint = guard.evaluate("read_file", range("src/Foo.kt", 40, 60))
        assertFalse(joint.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, joint.action)
    }

    @Test
    fun `gap between earlier reads keeps a spanning range allowed`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 50)).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 60, 100)).allowed)

        // Lines 51..59 were never read, so 40..70 is not fully covered.
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 40, 70)).allowed)
    }

    @Test
    fun `whole-file read covers later ranges but a range does not cover a whole-file read`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 5, 10)).allowed)
        assertTrue(guard.evaluate("read_file", JSONObject().put("path", "src/Foo.kt")).allowed)

        // The whole file was read, so any range inside it is a duplicate.
        val inside = guard.evaluate("read_file", range("src/Foo.kt", 200, 220))
        assertFalse(inside.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, inside.action)

        // A range read first does not cover the whole file, so it is allowed when requested later.
        val other = ExplorationBudgetGuard()
        assertTrue(other.evaluate("read_file", range("src/Bar.kt", 1, 10)).allowed)
        assertTrue(other.evaluate("read_file", JSONObject().put("path", "src/Bar.kt")).allowed)
    }

    @Test
    fun `open-ended start range covers later reads up to end of file`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", JSONObject().put("path", "src/Foo.kt").put("start_line", 30)).allowed)

        val later = guard.evaluate("read_file", range("src/Foo.kt", 50, 60))
        assertFalse(later.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, later.action)

        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 29)).allowed)
    }

    @Test
    fun `coverage is per file and an edit clears only the edited file`() {
        val guard = ExplorationBudgetGuard()
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 10)).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Bar.kt", 1, 10)).allowed)

        assertFalse(guard.evaluate("read_file", range("src/Bar.kt", 1, 10)).allowed)
        assertTrue(guard.evaluate("patch_file", JSONObject().put("path", "src/Foo.kt")).allowed)

        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 10)).allowed)
        assertFalse(guard.evaluate("read_file", range("src/Bar.kt", 1, 10)).allowed)
    }

    @Test
    fun `forgetRead after a failed read lets the same range be requested again`() {
        val guard = ExplorationBudgetGuard()
        val args = range("src/Foo.kt", 1, 10)
        assertTrue(guard.evaluate("read_file", args).allowed)

        guard.forgetRead(args)
        assertTrue(guard.evaluate("read_file", args).allowed)
    }

    @Test
    fun `truncated head read marks only the delivered lines so the tail range is allowed`() {
        val guard = ExplorationBudgetGuard()
        val headRead = JSONObject().put("path", "src/Pricing.kt")
        assertTrue(guard.evaluate("read_file", headRead).allowed)
        // tool_output_budget kept lines 1..250 of the 900-line file.
        guard.narrowRead(headRead, deliveredLastLine = 250)

        val tail = guard.evaluate("read_file", range("src/Pricing.kt", 250, 449))
        assertTrue(tail.allowed)
        assertFalse(tail.duplicateRead)

        // The delivered range is still covered, so re-reading it is a true duplicate.
        val dup = guard.evaluate("read_file", range("src/Pricing.kt", 1, 250))
        assertFalse(dup.allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, dup.action)
        assertTrue(dup.directive!!.contains("src/Pricing.kt:1-250"))
    }

    @Test
    fun `truncated range read marks only the delivered lines`() {
        val guard = ExplorationBudgetGuard()
        val wideRead = range("src/Pricing.kt", 1, 2_000)
        assertTrue(guard.evaluate("read_file", wideRead).allowed)
        guard.narrowRead(wideRead, deliveredLastLine = 600)

        assertTrue(guard.evaluate("read_file", range("src/Pricing.kt", 601, 1_000)).allowed)
        assertFalse(guard.evaluate("read_file", range("src/Pricing.kt", 100, 600)).allowed)
    }

    @Test
    fun `narrowing to an unknown delivered line forgets the read`() {
        val guard = ExplorationBudgetGuard()
        val headRead = JSONObject().put("path", "src/Pricing.kt")
        assertTrue(guard.evaluate("read_file", headRead).allowed)
        guard.narrowRead(headRead, deliveredLastLine = null)

        // Nothing is known to be delivered, so no range is blocked as a duplicate.
        assertTrue(guard.evaluate("read_file", range("src/Pricing.kt", 1, 250)).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Pricing.kt", 250, 449)).allowed)
    }

    @Test
    fun `narrowRead ignores reads the guard never recorded`() {
        val guard = ExplorationBudgetGuard()
        // A read that was never evaluated (for example in readOnly mode) must not gain coverage.
        guard.narrowRead(JSONObject().put("path", "src/Pricing.kt"), deliveredLastLine = 250)
        assertEquals(0, guard.trackedReadCount())
        assertTrue(guard.evaluate("read_file", range("src/Pricing.kt", 250, 449)).allowed)
    }

    @Test
    fun `full untruncated open-ended read still covers later ranges`() {
        val guard = ExplorationBudgetGuard()
        val fullRead = JSONObject().put("path", "src/Pricing.kt")
        assertTrue(guard.evaluate("read_file", fullRead).allowed)
        // No truncation, so narrowRead is not called and the whole file counts as delivered.
        assertFalse(guard.evaluate("read_file", range("src/Pricing.kt", 250, 449)).allowed)
    }

    @Test
    fun `tool_output_budget truncation of a headless read_file keeps the tail range readable`() {
        val guard = ExplorationBudgetGuard()
        val env = mapOf(ToolOutputBudget.ENV_FLAG to "on")
        val numbered = (1..900).joinToString("\n") { "$it: val line$it = 0" }

        val headArgs = JSONObject().put("path", "src/Pricing.kt")
        assertTrue(guard.evaluate("read_file", headArgs).allowed)
        val delivered =
            ToolOutputBudget.apply(
                "read_file",
                headArgs,
                numbered,
                env = env,
                onReadTruncated = { last -> guard.narrowRead(headArgs, last) },
            )
        assertTrue(delivered.contains("[TRUNCATED: showing lines 1-250 of 900."))

        assertTrue(guard.evaluate("read_file", range("src/Pricing.kt", 250, 449)).allowed)
        assertFalse(guard.evaluate("read_file", range("src/Pricing.kt", 1, 250)).allowed)
    }

    @Test
    fun `blockDuplicateReads disabled allows covered ranges`() {
        val guard = ExplorationBudgetGuard(blockDuplicateReads = false)
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 1, 100)).allowed)
        assertTrue(guard.evaluate("read_file", range("src/Foo.kt", 10, 20)).allowed)
    }

    @Test
    fun `evalOnly critic base-ref fallback eliminates exit 128 on isolated single-commit repo without main ref`() {
        val repo = tempFolder.newFolder("eval-isolated-single-commit")
        initGitRepoOnCustomBranch(repo, branch = "eval-work")
        val appFile = File(repo, "src/App.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nfun answer() = 41\n")
        }
        git(repo, "add", "-A")
        git(repo, "commit", "-m", "initial eval snapshot")
        val initialSha = gitOutput(repo, "rev-parse", "HEAD").trim()
        // Detach HEAD and delete custom branch so neither main, origin/main, nor HEAD~1 exist.
        git(repo, "checkout", "--detach", "HEAD")
        git(repo, "branch", "-D", "eval-work")

        // Verify neither main nor origin/main exists in this evalOnly worktree.
        assertFalse(gitSucceeds(repo, "rev-parse", "--verify", "main"))
        assertFalse(gitSucceeds(repo, "rev-parse", "--verify", "origin/main"))

        // Worker edits tracked file and adds a brand-new untracked file in the working tree.
        appFile.writeText("package demo\nfun answer() = 42\n")
        File(repo, "src/NewHelper.kt").writeText("package demo\nfun helper() = answer()\n")

        val tools = VpsLocalTools(root = repo)
        // Fallback resolves to the single initial root commit SHA.
        assertEquals(initialSha, tools.resolveDiffBaseRef("main"))

        // No exit=128; real working-tree modified + untracked paths are returned.
        val changedPaths = tools.adversarialChangedPaths("main")
        assertEquals(listOf("src/App.kt", "src/NewHelper.kt"), changedPaths)

        // Full adversarial diff succeeds and contains the worktree change.
        val diff = tools.adversarialDiff("main")
        assertTrue("Expected modified line in diff:\n$diff", diff.contains("+fun answer() = 42"))

        // VpsAdversarialReviewer assembles complete context without throwing AdversarialDiffUnavailableException.
        val context = VpsAdversarialReviewer().assembleContext(tools, "main")
        assertTrue(context.contains("src/App.kt"))
        assertTrue(context.contains("src/NewHelper.kt"))
        assertTrue(context.contains("+fun answer() = 42"))
    }

    @Test
    fun `evalOnly critic base-ref fallback uses HEAD~1 when parent exists and empty tree on unborn repo`() {
        // Case 1: 2-commit repo with no main or origin/main -> falls back to HEAD~1.
        val twoCommitRepo = tempFolder.newFolder("eval-two-commits")
        initGitRepoOnCustomBranch(twoCommitRepo, branch = "eval-branch")
        val tracked = File(twoCommitRepo, "src/Core.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nfun v() = 1\n")
        }
        val toDelete = File(twoCommitRepo, "src/Obsolete.kt").apply {
            writeText("package demo\nfun old() = 0\n")
        }
        git(twoCommitRepo, "add", "-A")
        git(twoCommitRepo, "commit", "-m", "base commit")

        tracked.writeText("package demo\nfun v() = 2\n")
        assertTrue(toDelete.delete())
        git(twoCommitRepo, "add", "-A")
        git(twoCommitRepo, "commit", "-m", "worker commit")

        // Also leave an uncommitted working-tree change on top of HEAD.
        File(twoCommitRepo, "src/WorkingTree.kt").writeText("package demo\nfun wip() = 3\n")

        val twoCommitTools = VpsLocalTools(root = twoCommitRepo)
        assertEquals("HEAD~1", twoCommitTools.resolveDiffBaseRef("main"))
        val paths = twoCommitTools.adversarialChangedPaths("main")
        assertEquals(listOf("src/Core.kt", "src/Obsolete.kt", "src/WorkingTree.kt"), paths)
        val deletedContent = twoCommitTools.adversarialFileContents("src/Obsolete.kt", "main")
        assertTrue("Deleted file base content must be recovered via HEAD~1", deletedContent.contains("fun old() = 0"))
        val context = VpsAdversarialReviewer().assembleContext(twoCommitTools, "main")
        assertTrue(context.contains("+fun v() = 2"))
        assertTrue(context.contains("src/WorkingTree.kt"))

        // Case 2: Unborn repo (0 commits, no main/origin/main/HEAD~1/root) -> falls back to EMPTY_TREE_HASH.
        val unbornRepo = tempFolder.newFolder("eval-unborn")
        initGitRepoOnCustomBranch(unbornRepo, branch = "eval-unborn")
        File(unbornRepo, "src/First.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nfun first() = 1\n")
        }
        git(unbornRepo, "add", "src/First.kt")

        val unbornTools = VpsLocalTools(root = unbornRepo)
        assertEquals(VpsLocalTools.EMPTY_TREE_HASH, unbornTools.resolveDiffBaseRef("main"))
        assertEquals(listOf("src/First.kt"), unbornTools.adversarialChangedPaths("main"))
        val unbornDiff = unbornTools.adversarialDiff("main")
        assertTrue(unbornDiff.contains("+fun first() = 1"))
    }

    @Test
    fun `runner wires ExplorationBudgetGuard end-to-end with duplicate block, steering warn, cap, and non-blank SSE messages`() =
        runBlocking {
            val llm = MockWebServer()
            val github = MockWebServer()
            val fileA = "src/A.kt"
            val fileB = "src/B.kt"
            val fileC = "src/C.kt"
            val fileD = "src/D.kt"
            val responses =
                ArrayDeque(
                    listOf(
                        textResponse("Plan: inspect files and update $fileA"),
                        // 1: read A.kt (allowed, count=1)
                        toolCallResponse("e1", "read_file", JSONObject().put("path", fileA).put("start_line", 1).put("end_line", 10).toString()),
                        // 2: duplicate read A.kt 1..10 (BLOCKED_DUPLICATE_READ, counter not advanced, stays 1)
                        toolCallResponse("e2", "read_file", JSONObject().put("path", fileA).put("start_line", 1).put("end_line", 10).toString()),
                        // 3: read B.kt (allowed, hits warnThreshold=2 -> steering warning injected + SSE emitted!)
                        toolCallResponse("e3", "read_file", JSONObject().put("path", fileB).toString()),
                        // 4: read C.kt (allowed, count=3)
                        toolCallResponse("e4", "read_file", JSONObject().put("path", fileC).toString()),
                        // 5: list_files (next call would hit blockThreshold=4 -> BLOCKED_BUDGET_EXHAUSTED!)
                        toolCallResponse("e5", "list_files", JSONObject().put("path", "src").toString()),
                        // 6: rg_search at cap -> STILL ALLOWED!
                        toolCallResponse("e6", "rg_search", JSONObject().put("query", "fun a").put("path", "src").toString()),
                        // 7: patch A.kt -> ALLOWED and resets counter + clears A.kt signature
                        toolCallResponse(
                            "e7",
                            "patch_file",
                            JSONObject()
                                .put("path", fileA)
                                .put("old_block", "fun a() = 1")
                                .put("new_block", "fun a() = 2")
                                .toString(),
                        ),
                        // 8: read A.kt 1..10 again after edit -> ALLOWED and returns updated content!
                        toolCallResponse("e8", "read_file", JSONObject().put("path", fileA).put("start_line", 1).put("end_line", 10).toString()),
                        // 9: read D.kt -> ALLOWED after reset
                        toolCallResponse("e9", "read_file", JSONObject().put("path", fileD).toString()),
                        // 10: done
                        textResponse("Done."),
                    ),
                )
            llm.dispatcher = queueDispatcher(responses)
            github.dispatcher = draftPrDispatcher()
            llm.start()
            github.start()
            try {
                val root = tempFolder.newFolder("e2e-exploration-worktrees")
                val runner =
                    VpsWheelJobRunner(
                        workspacesRoot = root,
                        gradleTask = VpsWheelJobRunner.DEFAULT_GRADLE_TASK,
                        maxWorkerTurns = 14,
                        githubApiBase = github.url("/").toString().trimEnd('/'),
                        explorationBudgetWarnThreshold = 2,
                        explorationBudgetBlockThreshold = 4,
                        explorationDuplicateReadBlock = true,
                        toolsFactory = { _, dir ->
                            seedMiniRepo(dir)
                            fakeTools(dir, github.url("/").toString().trimEnd('/'), listOf(fileA))
                        },
                    )
                val baseUrl = llm.url("/v1").toString().trimEnd('/')
                val spec =
                    VpsJobSpec(
                        repo = "Suarez1907/Tessera",
                        baseBranch = "main",
                        newBranch = "feat/p12d-e2e-guard",
                        prompt = "Update the A source file and verify",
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
                val job = registry.create(spec, "job-e2e-exploration")
                runner.run(VpsJobContext(job, registry))

                assertEquals("Expected completed status, got ${job.status}", "completed", job.status)

                // Every SSE event must carry a non-blank "message".
                for (event in job.events) {
                    val json = JSONObject(event.data)
                    assertTrue(
                        "SSE event '${event.type}' must have non-blank message: ${event.data}",
                        json.optString("message").isNotBlank(),
                    )
                }

                // Verify ExplorationBudgetGuard SSE events (duplicate block, warn, budget exhausted).
                val budgetEvents = job.events.filter { it.type == "exploration_budget_guard" }.map { JSONObject(it.data) }
                assertEquals(
                    listOf("blocked_duplicate_read", "warn", "blocked_budget_exhausted", "warn"),
                    budgetEvents.map { it.getString("action") },
                )

                // Inspect actual tool outputs delivered back to the LLM.
                val reqs = mutableListOf<RecordedRequest>()
                while (true) reqs += llm.takeRequest(1, TimeUnit.MILLISECONDS) ?: break
                val finalMsgs = JSONObject(reqs.last().body.readUtf8()).getJSONArray("messages")
                val toolOutputs = LinkedHashMap<String, String>()
                for (i in 0 until finalMsgs.length()) {
                    val m = finalMsgs.getJSONObject(i)
                    if (m.optString("role") == "tool") {
                        toolOutputs[m.getString("tool_call_id")] = m.getString("content")
                    }
                }
                assertTrue("e2 must be short-circuited: ${toolOutputs["e2"]}", toolOutputs["e2"]!!.startsWith("ENGELLENDİ:"))
                assertTrue("e3 must carry steering warning: ${toolOutputs["e3"]}", toolOutputs["e3"]!!.contains("[UYARI] Art arda 2 keşif adımı"))
                assertTrue("e5 list_files must be blocked at cap: ${toolOutputs["e5"]}", toolOutputs["e5"]!!.startsWith("ENGELLENDİ:"))
                assertFalse("e6 rg_search must NOT be blocked: ${toolOutputs["e6"]}", toolOutputs["e6"]!!.startsWith("ENGELLENDİ:"))
                assertTrue("e8 re-read after edit must see updated code: ${toolOutputs["e8"]}", toolOutputs["e8"]!!.contains("fun a() = 2"))
                assertTrue("e9 read after edit reset must succeed: ${toolOutputs["e9"]}", toolOutputs["e9"]!!.contains("fun d() = 4"))
            } finally {
                llm.shutdown()
                github.shutdown()
            }
        }

    private fun range(
        path: String,
        startLine: Int,
        endLine: Int,
    ): JSONObject =
        JSONObject()
            .put("path", path)
            .put("start_line", startLine)
            .put("end_line", endLine)

    private fun seedMiniRepo(dir: File) {
        dir.mkdirs()
        File(dir, "gradlew").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        File(dir, "src/A.kt").apply {
            parentFile.mkdirs()
            writeText("package demo\nfun a() = 1\n")
        }
        File(dir, "src/B.kt").writeText("package demo\nfun b() = 2\n")
        File(dir, "src/C.kt").writeText("package demo\nfun c() = 3\n")
        File(dir, "src/D.kt").writeText("package demo\nfun d() = 4\n")
    }

    private fun fakeTools(
        dir: File,
        githubApiBase: String,
        changedPaths: List<String>,
    ): VpsLocalTools =
        VpsLocalTools(
            root = dir,
            githubApiBase = githubApiBase,
            commandRunner =
                VpsLocalTools.CommandRunner { cmd, _ ->
                    when {
                        cmd.take(3) == listOf("git", "status", "--porcelain") -> {
                            VpsLocalTools.CommandResult(0, changedPaths.joinToString("\n") { " M $it" } + "\n")
                        }

                        cmd.take(2) == listOf("git", "rev-parse") -> {
                            VpsLocalTools.CommandResult(0, "abc1234\n")
                        }

                        else -> FakeWorkerChanges.commandResult(cmd, writtenPaths)
                    }
                },
            gradleRunner = { VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL in 1s") },
        )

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
                    .setBody("""{"html_url":"https://github.com/Suarez1907/Tessera/pull/252","number":252,"draft":true}""")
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

    private fun initGitRepoOnCustomBranch(
        dir: File,
        branch: String,
    ) {
        git(dir, "init", "-b", branch)
        git(dir, "config", "user.email", "test@example.com")
        git(dir, "config", "user.name", "Test")
        git(dir, "config", "commit.gpgsign", "false")
    }

    private fun git(
        dir: File,
        vararg args: String,
    ) {
        val pb = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0) {
            throw RuntimeException("git ${args.joinToString(" ")} failed (exit=$code): $out")
        }
    }

    private fun gitOutput(
        dir: File,
        vararg args: String,
    ): String {
        val pb = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        val code = p.waitFor()
        if (code != 0) {
            throw RuntimeException("git ${args.joinToString(" ")} failed (exit=$code): $out")
        }
        return out
    }

    private fun gitSucceeds(
        dir: File,
        vararg args: String,
    ): Boolean {
        val pb = ProcessBuilder("git", *args).directory(dir).redirectErrorStream(true)
        val p = pb.start()
        p.inputStream.bufferedReader().readText()
        return p.waitFor() == 0
    }

    @Test
    fun clearReadHistoryAllowsReReadingPreviouslyReadRangeAfterCompaction() {
        val guard = ExplorationBudgetGuard()
        val args = JSONObject().put("path", "core/Foo.kt").put("start_line", 1).put("end_line", 80)
        assertTrue(guard.evaluate("read_file", args).allowed)
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, guard.evaluate("read_file", args).action)

        guard.clearReadHistory()
        assertEquals(0, guard.trackedReadCount())
        assertTrue(guard.evaluate("read_file", args).allowed)
    }

    @Test
    fun `blocked calls do not advance the consecutive counter`() {
        val guard = ExplorationBudgetGuard(warnThreshold = 2, blockThreshold = 4)
        fun read(p: String) = JSONObject().put("path", p)
        assertTrue(guard.evaluate("read_file", read("a.kt")).allowed)
        val dup = guard.evaluate("read_file", read("a.kt"))
        assertEquals(ExplorationBudgetGuard.Action.BLOCKED_DUPLICATE_READ, dup.action)
        assertEquals(1, guard.consecutiveCount())
        guard.evaluate("read_file", read("b.kt"))
        guard.evaluate("read_file", read("c.kt"))
        assertEquals(3, guard.consecutiveCount())
        repeat(5) {
            val d = guard.evaluate("read_file", read("d.kt"))
            assertEquals(ExplorationBudgetGuard.Action.BLOCKED_BUDGET_EXHAUSTED, d.action)
        }
        assertEquals(3, guard.consecutiveCount())
    }

    @Test
    fun `targeted read exemption passes budget and duplicate blocks without counting`() {
        val guard = ExplorationBudgetGuard(warnThreshold = 2, blockThreshold = 3)
        fun read(p: String) = JSONObject().put("path", p)
        guard.evaluate("read_file", read("a.kt"))
        guard.evaluate("read_file", read("b.kt"))
        assertFalse(guard.evaluate("read_file", read("target.kt")).allowed)
        val exempt = guard.evaluate("read_file", read("target.kt"), targetedReadExempt = true)
        assertTrue(exempt.allowed)
        assertEquals(2, guard.consecutiveCount())
        // Exempt read of an already-seen range is also allowed.
        assertTrue(guard.evaluate("read_file", read("target.kt"), targetedReadExempt = true).allowed)
        // Without the exemption other reads stay blocked.
        assertFalse(guard.evaluate("read_file", read("other.kt")).allowed)
    }

    @Test
    fun `reading a file the job already edited is never blocked by the budget cap`() {
        val guard = ExplorationBudgetGuard(warnThreshold = 2, blockThreshold = 3)
        val p = { path: String -> JSONObject().put("path", path) }
        assertTrue(guard.evaluate("write_file", p("src/Mine.kt")).allowed)
        // Fill the budget with exploration of other files.
        guard.evaluate("rg_search", JSONObject().put("pattern", "a"))
        guard.evaluate("rg_search", JSONObject().put("pattern", "b"))
        assertFalse(guard.evaluate("read_file", p("src/Other.kt")).allowed)
        val before = guard.consecutiveCount()
        // After context compaction the worker reads its own edit back to check it.
        guard.clearReadHistory()
        val own = guard.evaluate("read_file", p("./src/Mine.kt"))
        assertTrue(own.allowed)
        assertEquals(before + 1, guard.consecutiveCount())
        // Other files stay blocked at the cap.
        assertFalse(guard.evaluate("read_file", p("src/Other.kt")).allowed)
        // The same range again with no new edit or compaction is still a duplicate read.
        assertFalse(guard.evaluate("read_file", p("src/Mine.kt")).allowed)
    }

    @Test
    fun `a gradle run restarts the exploration budget but keeps read history`() {
        val guard = ExplorationBudgetGuard(warnThreshold = 2, blockThreshold = 3)
        val p = { path: String -> JSONObject().put("path", path) }
        assertTrue(guard.evaluate("read_file", p("a.kt")).allowed)
        guard.evaluate("rg_search", JSONObject().put("pattern", "x"))
        assertFalse(guard.evaluate("read_file", p("b.kt")).allowed)
        guard.recordVerification()
        assertEquals(0, guard.consecutiveCount())
        assertTrue(guard.evaluate("read_file", p("b.kt")).allowed)
        // a.kt was read before the run and nothing changed it, so it stays a duplicate.
        assertFalse(guard.evaluate("read_file", p("a.kt")).allowed)
    }
}
