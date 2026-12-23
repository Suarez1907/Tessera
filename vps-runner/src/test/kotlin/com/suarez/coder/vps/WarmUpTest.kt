package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** What the runner does while the user still types, and what the next job saves by it. */
class WarmUpTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val log = ArrayList<List<String>>()

    /** The branch that another worktree has checked out. */
    private var held = ""

    private fun tools(name: String) =
        VpsLocalTools(
            File(folder.root, name),
            commandRunner = { args, _ ->
                log += args
                if (args.contains("clone")) File(args.last()).mkdirs()
                val other = File(folder.root, "other").path
                VpsLocalTools.CommandResult(0, if (args.contains("--porcelain") && held.isNotEmpty()) "worktree $other\nHEAD abc\nbranch refs/heads/$held\n" else "")
            },
        )

    private fun asksGitHub(work: () -> Unit): Int {
        log.clear()
        work()
        return log.count { it.contains("clone") || it.contains("fetch") }
    }

    @Test
    fun theNextJobAsksGitHubNothing() {
        assertEquals(1, asksGitHub { tools("warm-up").warmUp("o/warm", "main", "") })
        assertEquals("typing on does not ask again", 0, asksGitHub { tools("warm-up").warmUp("o/warm", "main", "") })
        assertEquals(0, asksGitHub { tools("job-1").prepareWorktree("o/warm", "main", "", "feat/a") })
        assertEquals("the one after it looks for itself", 1, asksGitHub { tools("job-2").prepareWorktree("o/warm", "main", "", "feat/b") })
    }

    @Test
    fun aBranchThatSomebodyHoldsIsLookedUpAgain() {
        File(folder.root, "other").mkdirs()
        tools("warm-up").warmUp("o/held", "main", "")
        held = "feat/a"
        assertTrue(asksGitHub { tools("job-1").prepareWorktree("o/held", "main", "", "feat/a") } > 0)
    }

    @Test
    fun theServerAnswersAtOnceAndPassesItOn() {
        val asked = LinkedBlockingQueue<String>()
        val engine =
            object : VpsJobEngine {
                override suspend fun run(ctx: VpsJobContext) = Unit

                override fun warmUp(
                    repo: String,
                    baseBranch: String,
                    githubToken: String,
                ) {
                    asked += "$repo $baseBranch"
                    error("nobody hears of this")
                }
            }
        val server = VpsHttpServer(requestedPort = 0, token = "t", jobsToken = "jobs", engine = engine, envProvider = { null }, toolWorkspacesRoot = folder.root)
        server.start()
        try {
            fun post(body: String): Int {
                val connection = URI("http://127.0.0.1:${server.port}/v2/jobs/warm").toURL().openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.setRequestProperty("Authorization", "Bearer jobs")
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray()) }
                return connection.responseCode
            }
            assertEquals(202, post("""{"repo":"o/r","baseBranch":"dev"}"""))
            assertEquals("o/r dev", asked.poll(5, TimeUnit.SECONDS))
            assertEquals(202, post(JSONObject().put("repo", "o/r").toString()))
            assertEquals("o/r main", asked.poll(5, TimeUnit.SECONDS))
            assertEquals(400, post("""{"repo":"../etc"}"""))
            assertFalse(asked.isNotEmpty())
        } finally {
            server.stop()
        }
    }
}
