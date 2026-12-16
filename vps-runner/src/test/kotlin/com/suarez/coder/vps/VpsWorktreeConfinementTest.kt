package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class VpsWorktreeConfinementTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun runShell_blocksPathsOutsideAssignedWorktreeWithoutStartingProcess() {
        val root = tmp.newFolder("worktrees", "job-a")
        val sibling = File(root.parentFile, "job-b").apply { mkdirs() }
        val calls = AtomicInteger()
        val tools =
            VpsLocalTools(
                root = root,
                shellRunner = { _, _, _ ->
                    calls.incrementAndGet()
                    VpsLocalTools.CommandResult(0, "must not run")
                },
            )
        val blocked =
            listOf(
                "printf bad > /opt/taktikx/pwned",
                "git -C ${sibling.absolutePath} status",
                "cat ${root.parentFile.absolutePath}/settings.gradle.kts",
                "git worktree add ${sibling.absolutePath} feat/other",
                "git worktree add ../job-b feat/other",
                "git -C .. status",
                "printf bad > /",
                "printf bad > ~/outside",
            )

        blocked.forEach { command ->
            val result = tools.runShell(command)
            assertEquals(command, 126, result.exitCode)
            assertTrue(command, result.output.contains("ENGELLENDİ"))
        }
        assertEquals(0, calls.get())
    }

    @Test
    fun runShell_allowsPathsInsideAssignedWorktree() {
        val root = tmp.newFolder("job-a")
        val inside = File(root, "artifacts").apply { mkdirs() }
        val calls = AtomicInteger()
        val tools =
            VpsLocalTools(
                root = root,
                shellRunner = { _, workdir, _ ->
                    calls.incrementAndGet()
                    assertEquals(root.canonicalFile, workdir.canonicalFile)
                    VpsLocalTools.CommandResult(0, "ok")
                },
            )

        assertEquals(0, tools.runShell("git status && printf ok > artifacts/result.txt").exitCode)
        assertEquals(0, tools.runShell("git worktree add ${inside.absolutePath}/child feat/child").exitCode)
        assertEquals(0, tools.runShell("git ls-remote https://github.com/Suarez1907/Tessera.git HEAD").exitCode)
        assertEquals(3, calls.get())
    }

    @Test
    fun globalGitConfigIsAlwaysBlockedIncludingNestedShell() {
        listOf(
            "git config --global user.name attacker",
            "git -c color.ui=false config --global core.editor vim",
            "bash -lc 'git config --global user.email attacker@example.com'",
        ).forEach { command ->
            assertNotNull(command, VpsLocalTools.shellBlockReason(command))
        }
        assertNull(VpsLocalTools.shellBlockReason("git config user.name Tessera"))
        assertNull(VpsLocalTools.shellBlockReason("git config --local user.name Tessera"))
    }

    @Test
    fun workflowDetectionRequiresTopLevelYmlOrYamlWorkflow() {
        val root = tmp.newFolder("ci-skip")
        assertFalse(VpsLocalTools.hasGitHubWorkflows(root))
        val workflows = File(root, ".github/workflows").apply { mkdirs() }
        File(workflows, "README.md").writeText("not a workflow")
        File(workflows, "nested").mkdirs()
        File(workflows, "nested/ignored.yml").writeText("ignored")
        assertFalse(VpsLocalTools.hasGitHubWorkflows(root))

        File(workflows, "build.yaml").writeText("on: push\n")
        assertTrue(VpsLocalTools.hasGitHubWorkflows(root))
    }

    @Test
    fun markPullRequestReadyForReviewUsesGraphQlMutation() =
        runBlocking {
            val server = MockWebServer()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"data":{"markPullRequestReadyForReview":{"pullRequest":{"id":"PR_node","isDraft":false}}}}""",
                ),
            )
            server.start()
            try {
                val tools =
                    VpsLocalTools(
                        root = tmp.newFolder("ready-pr"),
                        githubApiBase = server.url("/").toString().trimEnd('/'),
                    )
                assertTrue(tools.markPullRequestReadyForReview("PR_node", "test-token"))
                val request = server.takeRequest(2, TimeUnit.SECONDS)
                assertNotNull(request)
                assertEquals("/graphql", request!!.path)
                val body = JSONObject(request.body.readUtf8())
                assertTrue(body.getString("query").contains("markPullRequestReadyForReview"))
                assertEquals("PR_node", body.getJSONObject("variables").getString("pullRequestId"))
            } finally {
                server.shutdown()
            }
        }
}
