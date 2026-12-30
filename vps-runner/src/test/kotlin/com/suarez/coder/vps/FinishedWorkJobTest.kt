package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Work that is done reaches its pull request, and a provider that says no does not hold the job up. All of it happened to jobs of a user. */
class FinishedWorkJobTest : ChatJobTestBase() {
    private val worker get() = binding("worker", "worker-model")
    private val critic get() = binding("critic", "critic-model")

    /** A repository that the runner has no build for. */
    private fun withoutGradle() {
        val clone = File(workspaces, "plain")
        git(workspaces, "clone", "-q", origin.path, clone.path)
        git(clone, "rm", "-q", "gradlew", "settings.gradle.kts", "build.gradle.kts")
        git(clone, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "plain")
        git(clone, "push", "-q", "origin", "HEAD:main")
    }

    private val reviews = ArrayList<String>()

    private fun criticSays(vararg issues: String?) {
        val left = ArrayDeque(issues.toList())
        answer = { body ->
            if (body.optString("model") != "critic-model") {
                null
            } else {
                reviews += body.toString()
                val issue = if (left.size > 1) left.removeFirst() else left.first()
                val findings = JSONArray()
                if (issue != null) findings.put(JSONObject().put("severity", "HIGH").put("file", "src/main/kotlin/demo/Hello.kt").put("issue", issue).put("fix", "Repair it."))
                response(text = JSONObject().put("verdict", if (issue == null) "PASS" else "FIX_REQUIRED").put("findings", findings).toString())
            }
        }
    }

    private fun reviewed() =
        run(spec(worker, critic).copy(enableCriticReview = true, conversation = ConversationSpec("chat-review", "hello() \"hello world\" döndürsün")), jobId = "job-review")

    @Test
    fun theCriticHearsWhatTheJobRanAndDoesNotBlockForWantOfABuild() {
        withoutGradle()
        criticSays("No passing verification: VERIFIER_EVIDENCE exitCode=NONE, NO_VERIFIER_RUN_RECORDED.")
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "python3 -m unittest --help >/dev/null && python3 -m unittest -h"))
        reply(call("finish", "summary" to "hello() greets the world."))

        val job = reviewed()

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("one review, no repair", 1, reviews.size)
        assertFalse(reviews[0], "NO_VERIFIER_RUN_RECORDED" in reviews[0])
        assertTrue(job.trace(), job.end().getString("prUrl").endsWith("/pull/9"))
    }

    @Test
    fun aReplyToTheCriticWithoutAnEditStillDeliversTheChange() {
        withoutGradle()
        criticSays("hello() may be used elsewhere.", null)
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() greets the world."))
        reply(text = "Baktım, başka yerde kullanılmıyor; değiştirecek bir şey yok.")

        val job = reviewed()

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.trace(), job.end().optString("prUrl").endsWith("/pull/9"))
        assertTrue(pullRequest!!.getString("body"), "greets the world" in pullRequest!!.getString("body"))
    }

    @Test
    fun aRealFindingStillBlocksAndTheUserHearsWhereTheWorkIs() {
        withoutGradle()
        criticSays("hello() breaks its callers.")
        reply(edit("\"hello\"", "\"hello world\""))
        repeat(6) { reply(call("finish", "summary" to "hello() greets the world.")) }

        val job = reviewed()

        assertEquals("error", job.status)
        val words = job.end().getString("message")
        assertTrue(words, "devam et" in words && "Çözülmemiş" in words && "PASS" !in words)
        assertEquals(listOf("main"), remoteBranches())
    }

    @Test
    fun aQuotaThatIsUsedUpIsNotWaitedFor() {
        fun usedUp() = JSONObject().put(STATUS, 429).put(ERROR, "insufficient_quota: You have used all your points for this period.")
        answer = { if (it.optString("model") == "worker-model") usedUp() else null }
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        val moved = run(spec(worker, binding("architect", "other-model"), evalOnly = true), SkippedTime())
        assertEquals(moved.trace(), "completed", moved.status)
        assertEquals(0, moved.payloads("llm_retry").size)
        assertEquals("the empty model is asked once in the whole job", 1, requests.count { it.optString("model") == "worker-model" })

        requests.clear()
        answer = { usedUp() }
        val alone = run(spec(worker, evalOnly = true), SkippedTime(), jobId = "job-alone")
        assertEquals("error", alone.status)
        assertEquals("every model is asked once", requests.size, requests.map { it.optString("model") }.distinct().size)
        assertEquals(0, alone.payloads("llm_retry").size)
        assertTrue(alone.end().toString(), "kotası bitti" in alone.end().getString("message"))
    }

    @Test
    fun aLimitThatHoldsForMinutesMovesTheJobToAnotherModel() {
        answer = { if (it.optString("model") == "worker-model") JSONObject().put(STATUS, 429).put(ERROR, "RateLimitReached") else null }
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        val clock = SkippedTime()
        val from = clock.now

        val job = run(spec(worker, binding("architect", "other-model"), evalOnly = true), clock)

        assertEquals(job.trace(), "completed", job.status)
        assertTrue("${clock.now - from}", clock.now - from < 3 * 60_000L)
    }

    @Test
    fun theNextMessageKnowsThatAChangeIsInNoPullRequestYet() {
        maxTurns = 1
        reply(edit("\"hello\"", "\"hello wrld\""))
        reply(text = "Yarısı bitti.")
        say("hello() \"hello world\" döndürsün")
        maxTurns = 0
        reply(edit("\"hello wrld\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))

        val job = say("neden PR açmadın?")

        assertTrue(lastSeen().joinToString("\n"), requests.any { "are in no pull request yet: src/main/kotlin/demo/Hello.kt" in it.toString().replace("\\/", "/") })
        assertTrue(job.trace(), job.end().getString("prUrl").endsWith("/pull/9"))
    }
}
