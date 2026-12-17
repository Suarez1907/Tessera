package com.suarez.coder.vps.resume

import com.suarez.coder.vps.checkpoint.JobCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class JobResumeServiceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun commitsEveryFourthMutatingTurnAndPersistsResumeState() {
        val worktree = tmp.newFolder("worktree")
        val store = JobCheckpointStore(tmp.newFile("checkpoints.json"), clock = { 42L })
        val commits = AtomicInteger()
        val service =
            JobResumeService(store) { _, branch, turn ->
                assertEquals("feat/resume", branch)
                assertEquals(4, turn)
                commits.incrementAndGet()
                "abc1234"
            }

        for (turn in 1..3) {
            assertNull(
                service.checkpoint(
                    jobId = "job-old",
                    repo = "owner/repo",
                    branch = "feat/resume",
                    turn = turn,
                    worktreePath = worktree,
                    prompt = "finish the task",
                ),
            )
        }
        val checkpoint =
            service.checkpoint(
                jobId = "job-old",
                repo = "owner/repo",
                branch = "feat/resume",
                turn = 4,
                worktreePath = worktree,
                prompt = "finish the task",
            )!!

        assertEquals(1, commits.get())
        assertEquals("abc1234", checkpoint.headSha)
        assertEquals(4, checkpoint.turn)
        assertEquals(worktree.absolutePath, checkpoint.worktreePath)
        assertEquals("feat/resume", store.get("job-old")!!.branch)
    }

    @Test
    fun forceCheckpointAndResumeRequestKeepAutoMergeDisabled() {
        val worktree = tmp.newFolder("worktree")
        val store = JobCheckpointStore(tmp.newFile("checkpoints.json"))
        val service = JobResumeService(store) { _, _, _ -> "def5678" }
        service.checkpoint(
            jobId = "job-source",
            repo = "owner/repo",
            baseBranch = "main",
            branch = "feat/wip",
            turn = 7,
            worktreePath = worktree,
            prompt = "original prompt",
            force = true,
        )

        val request = service.buildResumeRequest("job-source")!!
        assertEquals("job-source", request.resumedFromJobId)
        assertEquals("owner/repo", request.repo)
        assertEquals("main", request.baseBranch)
        assertEquals("feat/wip", request.newBranch)
        assertEquals("def5678", request.headSha)
        assertTrue(request.prompt.contains("AUTO_WIP_RESUME"))
        assertTrue(request.prompt.contains("original prompt"))
        assertFalse(request.allowAutoMerge)
        assertFalse(request.toJobSpec().allowAutoMerge)
        assertEquals("job-source", request.toJobSpec().resumedFromJobId)
        assertEquals("def5678", request.toJobSpec().resumeHeadSha)
        assertEquals("wip(vps): checkpoint turn 7", JobResumeService.commitMessage(7))
    }
}
