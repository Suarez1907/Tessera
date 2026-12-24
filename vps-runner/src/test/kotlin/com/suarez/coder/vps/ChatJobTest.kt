package com.suarez.coder.vps

import com.suarez.coder.vps.conversation.ConversationSpec
import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.concurrent.thread

/** A chat on the core harness: every message is a job, and the model decides what the message needs. */
class ChatJobTest : ChatJobTestBase() {
    @Test
    fun talkIsAnsweredAndNothingElseHappens() {
        reply(text = "Merhaba! Ne yapalım?")

        val job = say("merhaba")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().getBoolean("answered"))
        assertEquals("Merhaba! Ne yapalım?", job.end().getString("answer"))
        assertTrue(job.end().isNull("prUrl"))
        assertEquals("one call is all it takes", 1, requests.size)
        assertEquals("talk is no run that failed", 0, job.payloads("benchmark_summary").size)
        assertTrue(lastSeen()[0], "running chat" in lastSeen()[0] && "The model behind you is deepseek-v4.1-flash." in lastSeen()[0])
        assertTrue("the model reads what the user wrote", "merhaba" in lastSeen()[1] && "As one text" !in lastSeen()[1])
        assertEquals(emptyList<String>(), builds())
        assertEquals(listOf("main"), remoteBranches())
        assertNull(pullRequest)
        assertEquals("the worktree is gone", emptyList<String>(), workspaces.walk().filter { it.name == "Hello.kt" }.map { it.path }.toList())
    }

    @Test
    fun whatTheUserAlwaysWantsIsKnownAndAChangeIsToldOnce() {
        fun next(words: String): String {
            instructions = words
            reply(text = "Tamam.")
            say("devam $sent")
            return lastSeen().last()
        }
        next("Commit mesajları Türkçe olsun.\n\nKısa yaz.")
        val beginning = lastSeen()[0]
        assertTrue(beginning, "from the settings of the app:\nCommit mesajları Türkçe olsun.\n\nKısa yaz." in beginning.replace("\\n", "\n"))
        assertFalse("[harness] What the user wants" in next("Commit mesajları Türkçe olsun.\n\nKısa yaz."))
        val changed = next("Hep test yaz.")
        assertTrue(changed, "(these replace the earlier ones)" in changed && "Hep test yaz." in changed)
        assertFalse("[harness] What the user wants" in next("Hep test yaz."))
        assertTrue("nothing any more." in next(""))
        assertFalse("[harness] What the user wants" in next(""))
        assertEquals("the cached beginning stays", beginning, lastSeen()[0])
    }

    @Test
    fun aQuestionAboutTheCodeIsLookedUpAndNothingIsChanged() {
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), text = "Bakıyorum.")
        reply(text = "`hello()` returns \"hello\" (src/main/kotlin/demo/Hello.kt:3).")

        val job = say("hello() ne döndürüyor?")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().getString("answer"), "Hello.kt:3" in job.end().getString("answer"))
        assertEquals("Bakıyorum.", job.payloads("assistant").first { it.optBoolean("progress") }.getString("message"))
        assertEquals(emptyList<String>(), testRuns())
        assertEquals(listOf("main"), remoteBranches())
    }

    @Test
    fun anAnswerNamesThePathsThatStandInTheCode() {
        val copy = File(workspaces, "copy")
        git(workspaces, "clone", "-q", origin.path, copy.path)
        File(copy, "src/main/kotlin/demo/Store.kt").writeText("package demo\n\nval chats = java.io.File(\"/opt/demo/data\", \"chat-sessions\")\n")
        git(copy, "add", "-A")
        git(copy, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "store")
        git(copy, "push", "-q", "origin", "HEAD:main")
        reply(text = "Sohbetler `/opt/demo/data/chat-sessions/` içinde. Ben ${workspaces.path}/x içinde çalışıyorum.")

        val job = say("Sohbetler hangi klasörde?")

        assertEquals("Sohbetler `/opt/demo/data/chat-sessions/` içinde. Ben [path] içinde çalışıyorum.", job.end().getString("answer"))
    }

    @Test
    fun aQuestionThatUsesUpItsBudgetIsStillAnsweredAndNothingIsBuilt() {
        budget = 0.000_001
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"), text = "Bakıyorum.")
        reply(text = "Bütçe bitti. Gördüğüm kadarıyla `hello()` \"hello\" döndürüyor.")

        val job = say("hello() ne döndürüyor?")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().getString("answer"), "Gördüğüm kadarıyla" in job.end().getString("answer"))
        assertEquals("one look and one answer", 2, requests.size)
        assertTrue(lastSeen().last(), "is used up, so this is your last reply" in lastSeen().last())
        assertEquals(emptyList<String>(), testRuns())
        assertEquals(listOf("main"), remoteBranches())

        // A model that gives no answer even then ends the job without a build of files nobody touched.
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        val silent = say("peki neden?")
        assertTrue(silent.trace(), "Bot bütçesi" in silent.end().getString("message"))
        assertEquals(emptyList<String>(), testRuns())
    }

    @Test
    fun aMessageThatUsesUpItsStepsEndsWithAWordAndNotWithAnError() {
        maxTurns = 1
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        reply(text = "Şu ana kadar: `hello()` \"hello\" döndürüyor, gerisine bakamadım.")
        val asked = say("hello() nerelerde kullanılıyor?")
        assertEquals(asked.trace(), "completed", asked.status)
        assertTrue(asked.end().getString("answer"), "Şu ana kadar" in asked.end().getString("answer"))
        assertEquals(emptyList<String>(), testRuns())

        // A model that says nothing ends the job with the reason, and nothing is built for it.
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        val silent = say("peki neden?")
        assertTrue(silent.trace(), "1 turda bitiremedi" in silent.end().getString("message"))
        assertEquals(emptyList<String>(), testRuns())

        reply(edit("\"hello\"", "\"hello wrld\""))
        reply(text = "hello() değişti ama testi henüz geçmiyor.")
        val cut = say("hello() \"hello world\" döndürsün")
        assertEquals(cut.trace(), "completed", cut.status)
        val answer = cut.end().getString("answer")
        assertTrue(answer, answer.startsWith("hello() değişti ama testi henüz geçmiyor.\n\nBu mesajın 1 adımlık sınırı burada doldu.") && answer.endsWith("“Devam et” yazarsan yeni adımlarla kaldığı yerden sürer."))
        assertEquals("nothing half-done leaves the server", listOf("main"), remoteBranches())
    }

    @Test
    fun aChangeThatUsesUpItsBudgetIsKeptAndTheUserHearsHowFarItIs() {
        budget = 0.000_001
        reply(edit("\"hello\"", "\"hello wrld\""))
        reply(text = "hello() değişti ama testi henüz geçmiyor.")
        val cut = say("hello() \"hello world\" döndürsün")

        assertEquals(cut.trace(), "completed", cut.status)
        val answer = cut.end().getString("answer")
        assertTrue(answer, answer.startsWith("hello() değişti ama testi henüz geçmiyor.\n\nBu mesajın 0.00 \$ bütçesi burada doldu.") && "“Devam et” yazarsan" in answer)
        assertTrue(lastSeen().last(), "It is kept in this chat" in lastSeen().last())
        assertEquals("nothing half-done leaves the server", listOf("main"), remoteBranches())

        budget = 1.0
        reply(edit("\"hello wrld\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = say("devam et")
        assertEquals(job.trace(), "completed", job.status)
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
    }

    @Test
    fun talkTurnsIntoWorkAndAFollowUpGoesOnInTheSameConversationAndPullRequest() {
        reply(text = "Selam!")
        say("selam")

        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val work = say("hello() \"hello world\" döndürsün")
        assertEquals(work.trace(), "completed", work.status)
        assertFalse(work.end().optBoolean("answered"))
        assertEquals("hello() now greets the world.", work.end().getString("answer"))
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
        val title = pullRequest!!.getString("title")

        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye."))
        val more = say("bye() de \"goodbye\" desin")
        assertEquals(more.trace(), "completed", more.status)

        for (i in 1 until requests.size) {
            val before = messages(requests[i - 1])
            assertEquals("request ${i + 1} repeats everything before it, so the provider's cache holds over the whole chat", before, messages(requests[i]).take(before.size))
        }
        assertEquals("both changes are on the branch of the first", listOf("feat/chat-2", "main"), remoteBranches().sorted())
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\"") && on("feat/chat-2", "Bye").orEmpty().contains("\"goodbye\""))
        assertEquals(9, pullRequest!!.getInt("number"))
        assertEquals(title, pullRequest!!.getString("title"))
        val body = pullRequest!!.getString("body")
        assertTrue(body, body.indexOf("bye() says goodbye.") in 0 until body.indexOf("Earlier in this pull request"))
        assertTrue(body, body.indexOf("hello() now greets the world.") > body.indexOf("Earlier in this pull request"))
        assertTrue("the numbers are those of the whole pull request", "2 files changed, 2 insertions(+), 2 deletions(-)" in body)
        assertEquals("the checks of the first step are out of date", 1, Regex("## Security & Lint Gate").findAll(body).count())
        val asked = messages(requests[3]).last()
        assertTrue(asked, "pull/9" in asked && "A new change is added to it" in asked)
    }

    @Test
    fun workThatWasStoppedIsThereAgainForTheNextMessage() {
        lateinit var running: VpsJobRegistry.Job
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("run_shell", "command" to "./gradlew test"), before = { registry.control(running, "cancel") })
        val stopped = say("hello() \"hello world\" döndürsün") { running = it }
        assertEquals("cancelled", stopped.status)
        assertEquals(listOf("main"), remoteBranches())

        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = say("devam et")

        assertEquals(job.trace(), "completed", job.status)
        val note = lastSeen().last { "devam et" in it }
        assertTrue(note, "was not delivered. It is in the worktree again" in note && "Hello.kt" in note)
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
    }

    @Test
    fun aCommandEndsWithTheJobThatIsStopped() {
        lateinit var running: VpsJobRegistry.Job
        reply(call("run_shell", "command" to "echo started > started; sleep 100"))
        thread(isDaemon = true) {
            while (!File(workspaces, "job-1/started").exists()) Thread.sleep(20)
            registry.control(running, "cancel")
        }

        val startedAt = System.nanoTime()
        val job = say("bir dakika bekle") { running = it }

        assertEquals(job.trace(), "cancelled", job.status)
        assertTrue("the next message need not wait for it", (System.nanoTime() - startedAt) / 1_000_000_000 < 40)
    }

    @Test
    fun afterAMergeTheNextChangeGetsAPullRequestOfItsOwn() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        say("hello() \"hello world\" döndürsün")
        git(origin, "update-ref", "refs/heads/main", "feat/chat-1")
        git(origin, "branch", "-D", "feat/chat-1")
        pullRequest!!.put("state", "closed").put("merged", true)

        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "done"))
        val job = say("bye() de \"goodbye\" desin")

        assertEquals(job.trace(), "completed", job.status)
        val asked = messages(requests[2]).last()
        assertTrue(asked, "pull/9 is merged" in asked)
        assertEquals(10, pullRequest!!.getInt("number"))
        assertEquals(listOf("feat/chat-2", "main"), remoteBranches().sorted())
        assertTrue(on("feat/chat-2", "Hello").orEmpty().contains("\"hello world\""))
    }

    /** The build of the stand-in repository is red without a change to Hello.kt, so what comes after that is about a text. */
    private val writeNotes = arrayOf(call("write_file", "path" to "NOTES.md", "content" to "Notes\n"), call("finish", "summary" to "NOTES.md is there."))

    @Test
    fun takingBackTheWholeChangeClosesItsPullRequest() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        say("hello() \"hello world\" döndürsün")
        val delivered = git(origin, "rev-parse", "feat/chat-1")
        val tested = testRuns()

        reply(edit("\"hello world\"", "\"hello\""), call("finish", "summary" to "hello() is as it was."))
        val undone = say("vazgeçtim, geri al")

        assertEquals(undone.trace(), "completed", undone.status)
        assertEquals("hello() is as it was.", undone.end().getString("answer"))
        assertTrue(undone.end().getBoolean("prClosed") && undone.end().getString("prUrl").endsWith("/pull/9"))
        assertEquals("closed", pullRequest!!.getString("state"))
        assertEquals("GitHub can open it again with the change", delivered, git(origin, "rev-parse", "feat/chat-1"))
        assertEquals("the files of the base branch need no test", tested, testRuns())

        reply(*writeNotes)
        val next = say("NOTES.md yaz")
        assertEquals(next.trace(), "completed", next.status)
        val asked = lastSeen().last { "NOTES.md yaz" in it }
        assertTrue(asked, "closed without being merged" in asked && "not delivered" !in asked)
        assertEquals(10, pullRequest!!.getInt("number"))
        assertTrue(on("feat/chat-3", "Hello").orEmpty().contains("\"hello\""))
        assertEquals("Notes\n", git(origin, "show", "feat/chat-3:NOTES.md"))
    }

    @Test
    fun whatTheWorkerTookBackWithGitItselfClosesThePullRequestToo() {
        reply(*writeNotes)
        say("NOTES.md yaz")

        reply(call("run_shell", "command" to "git reset --hard HEAD~1"))
        reply(text = "Geri aldım: NOTES.md artık yok.")
        val undone = say("vazgeçtim, geri al")

        assertEquals(undone.trace(), "completed", undone.status)
        assertTrue(undone.trace(), undone.end().getBoolean("prClosed"))
        assertEquals("Geri aldım: NOTES.md artık yok.", undone.end().getString("answer"))
        assertEquals("closed", pullRequest!!.getString("state"))
    }

    @Test
    fun aPullRequestThatCannotBeClosedGetsTheChangeBack() {
        reply(*writeNotes)
        say("NOTES.md yaz")
        val delivered = git(origin, "rev-parse", "feat/chat-1").trim()

        canClosePullRequests = false
        reply(call("run_shell", "command" to "git revert --no-edit HEAD"), call("finish", "summary" to "NOTES.md is gone."))
        val undone = say("vazgeçtim, geri al")

        assertEquals(undone.trace(), "completed", undone.status)
        assertFalse(undone.end().optBoolean("prClosed"))
        assertEquals("open", pullRequest!!.getString("state"))
        assertEquals(delivered, git(origin, "rev-parse", "feat/chat-1~1").trim())
        assertEquals("", git(origin, "ls-tree", "--name-only", "feat/chat-1", "NOTES.md"))
    }

    @Test
    fun aQuestionClosesNothing() {
        reply(*writeNotes)
        say("NOTES.md yaz")
        reply(text = "Sadece bir not dosyası eklendi.")
        val answered = say("ne değişti?")

        assertEquals(answered.trace(), "completed", answered.status)
        assertFalse(answered.end().optBoolean("prClosed"))
        assertEquals("open", pullRequest!!.getString("state"))
        val asked = lastSeen().last { "ne değişti?" in it }
        val fork = git(origin, "rev-parse", "main").take(12)
        assertTrue(asked, "git diff $fork shows all that it brings" in asked)
    }

    @Test
    fun aCommitOfTheWorkerIsDeliveredLikeAnyOtherWork() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("run_shell", "command" to "git add -A && git commit -q -m mine"))
        reply(call("finish", "summary" to "hello() greets the world."))
        val job = say("hello() \"hello world\" döndürsün")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(on("feat/chat-1", "Hello").orEmpty().contains("\"hello world\""))
        assertEquals("one commit, made by the harness", "1", git(origin, "rev-list", "--count", "main..feat/chat-1").trim())
        assertTrue(git(origin, "log", "-1", "--format=%s", "feat/chat-1") != "mine\n")
        assertTrue("the check before the finish saw it", builds().any { "HelloTest" in it })
    }

    @Test
    fun anEditedMessageStartsAgainFromWhatTheUserSees() {
        reply(text = "Mavi güzel.")
        say("en sevdiğin renk ne?")

        reply(text = "Kırmızı güzel.")
        val edited = listOf(ConversationSpec.Turn(true, "en sevdiğin sıcak renk ne?"), ConversationSpec.Turn(false, "Turuncu."))
        say("başka?", history = edited)

        assertEquals("system prompt and one message", 2, requests.last().getJSONArray("messages").length())
        val asked = lastSeen().last()
        assertTrue(asked, "User: en sevdiğin sıcak renk ne?" in asked && "You: Turuncu." in asked && "Mavi" !in asked)
    }

    @Test
    fun anotherModelGoesOnWithoutTheThoughtsOfTheFirst() {
        reply(text = "Selam!", reasoning = "A greeting.")
        say("selam")
        assertFalse(requests.last().toString().contains("A greeting."))

        reply(text = "İyiyim.")
        say("nasılsın?")
        assertTrue("the same model reads its own thoughts", requests.last().toString().contains("A greeting."))

        reply(text = "Hoşça kal.")
        say("görüşürüz", binding("worker", "qwen4-35b-a3b"))
        assertTrue(lastSeen().any { "Selam!" in it })
        assertFalse(requests.last().toString().contains("A greeting."))
    }

    @Test
    fun aMessageThatArrivesWithTheAnswerIsAnsweredToo() {
        lateinit var running: VpsJobRegistry.Job
        reply(text = "Selam!", before = { running.inbox.add(UserMessage("Bir de saat kaç?")) })
        reply(text = "Saati bilmiyorum.")

        val job = say("selam") { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Saati bilmiyorum.", job.end().getString("answer"))
        assertTrue(job.trace(), job.payloads("assistant").any { it.getString("message") == "Selam!" })
        assertTrue(lastSeen().last(), "Bir de saat kaç?" in lastSeen().last())
    }

    /** A job in a repository with CI. [messages] reach it one by one, each while it waits for the checks of its last push. */
    private fun sayWithCi(
        message: String,
        vararg messages: String,
    ): VpsJobRegistry.Job {
        addWorkflow()
        lateinit var running: VpsJobRegistry.Job
        val waiting = ArrayDeque(messages.toList())
        checkRuns = {
            val next = waiting.removeFirstOrNull()
            if (next != null) running.inbox.add(UserMessage(next))
            JSONArray().apply { if (next == null && running.inbox.isEmpty()) put(JSONObject("""{"id":1,"name":"test","status":"completed","conclusion":"success"}""")) }
        }
        return say(message, waitForCi = true) { running = it }
    }

    /** Gives the repository a workflow, without which no job waits for CI. */
    private fun addWorkflow() {
        val clone = File(tmp.newFolder(), "work")
        git(clone.parentFile, "clone", "-q", origin.path, clone.path)
        File(clone, ".github/workflows/ci.yml").apply { parentFile.mkdirs() }.writeText("on: push\n")
        git(clone, "add", "-A")
        git(clone, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "ci")
        git(clone, "push", "-q", "origin", "main")
    }

    @Test
    fun theWorkIsShownBeforeCiEndsAndAQuestionInBetweenIsAnswered() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("run_shell", "command" to "./gradlew test --tests '*HelloTest'"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(text = "Yalnızca bir dosya değişti.")

        val job = sayWithCi("hello() \"hello world\" döndürsün", "Kaç dosya değişti?")

        assertEquals(job.trace(), "completed", job.status)
        val shown = job.payloads("delivered").first()
        assertEquals("hello() now greets the world.", shown.getString("message"))
        assertEquals("PENDING", shown.getString("ciStatus"))
        assertEquals(9, shown.getInt("prNumber"))
        assertEquals("src/main/kotlin/demo/Hello.kt", shown.getJSONArray("files").getJSONObject(0).getString("path"))
        assertTrue(shown.toString(), shown.getJSONArray("checks").getJSONObject(0).getBoolean("passed"))
        val asked = lastSeen().last()
        assertTrue(asked, "Kaç dosya değişti?" in asked && "pull/9" in asked)
        assertEquals("Yalnızca bir dosya değişti.", job.payloads("assistant").last().getString("message"))
        assertEquals("Yalnızca bir dosya değişti.", job.end().getString("answer"))
        assertEquals("GREEN", job.end().getString("ciStatus"))
        assertEquals(9, job.end().getInt("prNumber"))
        assertEquals("the question changed nothing", "1", git(origin, "rev-list", "--count", "main..feat/chat-1").trim())
    }

    private fun check(
        id: Int,
        name: String,
        conclusion: String,
    ) = JSONObject().put("id", id).put("name", name).put("status", "completed").put("conclusion", conclusion).put("details_url", "https://github.com/o/r/actions/runs/5/job/$id")

    /** As GitHub sends it: a time in front of every line, and the environment between the command and its output. */
    private val redLog =
        listOf(
            "\uFEFF2026-12-23T02:11:30.1234567Z ##[group]Run actions/checkout@v4",
            "2026-12-23T02:11:30.1234567Z ##[endgroup]",
            "2026-12-23T02:11:31.1234567Z ##[group]Run ./gradlew test",
            "2026-12-23T02:11:31.1234567Z \u001B[36;1m./gradlew test\u001B[0m",
            "2026-12-23T02:11:31.1234567Z shell: /usr/bin/bash -e {0}",
            "2026-12-23T02:11:31.1234567Z env:",
            "2026-12-23T02:11:31.1234567Z   KEY: ghp_" + "Z9y8X7w6V5u4T3s2R1q0P9o8N7m6L5k4J3i2",
            "2026-12-23T02:11:31.1234567Z ##[endgroup]",
            "2026-12-23T02:11:40.1234567Z > Task :compileKotlin",
            "2026-12-23T02:11:41.1234567Z ByeTest > greets() FAILED",
            "2026-12-23T02:11:41.1234567Z     org.junit.ComparisonFailure at ByeTest.kt:5",
            "2026-12-23T02:11:42.1234567Z token was ghp_" + "Z9y8X7w6V5u4T3s2R1q0P9o8N7m6L5k4J3i2",
            "2026-12-23T02:11:42.1234567Z ##[error]Process completed with exit code 1.",
            "2026-12-23T02:11:43.1234567Z Post job cleanup.",
        ).joinToString("\r\n")

    @Test
    fun theNextMessageKnowsWhyCiIsRed() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        say("hello() \"hello world\" döndürsün")

        checkRuns = { JSONArray().put(check(12, "summary", "failure")).put(check(11, "Test (app)", "failure")).put(check(10, "lint", "success")) }
        jobLogs[11] = redLog
        reply(call("read_file", "path" to ".tessera/tmp/ci-test-app.log"))
        reply(text = "ByeTest geçmemiş: bye() \"goodbye\" döndürmüyor.")
        val job = say("CI neden kırmızı?")

        assertEquals(job.trace(), "completed", job.status)
        val asked = messages(requests[2]).last()
        val commit = git(origin, "rev-parse", "feat/chat-1").take(12)
        assertTrue(asked, "GitHub CI on commit $commit: failed: Test (app), summary; 1 passed." in asked)
        assertTrue(asked, "Test (app) failed in: ./gradlew test\\nByeTest > greets() FAILED\\n    org.junit.ComparisonFailure at ByeTest.kt:5" in asked)
        assertTrue("a check without a log is named with its address: $asked", "summary: https:" in asked)
        val file = lastSeen().last()
        assertTrue(file, "$ ./gradlew test" in file && "ByeTest > greets() FAILED" in file && "Post job" !in file && "02:11" !in file)
        assertTrue("secrets of a log stay out", "Z9y8X7w6" !in asked && "Z9y8X7w6" !in file)
    }

    @Test
    fun aRedCiIsRepairedWithTheErrorsOfItsLog() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "done"))
        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye now."))
        jobLogs[11] = redLog
        addWorkflow()
        checkRuns = { JSONArray().put(if (requests.size < 4) check(11, "test", "failure") else check(13, "test", "success")) }

        val job = say("hello() \"hello world\" döndürsün", waitForCi = true)

        assertEquals(job.trace(), "completed", job.status)
        val told = messages(requests[2]).last()
        assertTrue(told, "repair 1 of" in told && "ByeTest > greets() FAILED" in told && ".tessera/tmp/ci-test.log" in told)
        assertEquals("GREEN", job.end().getString("ciStatus"))
        assertTrue(on("feat/chat-1", "Bye").orEmpty().contains("\"goodbye\""))
    }

    @Test
    fun whatWasSaidDuringAJobIsNotToldAgain() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(text = "Yalnızca bir dosya değişti.")
        sayWithCi("hello() \"hello world\" döndürsün", "Kaç dosya\n değişti?")
        said.add(1, ConversationSpec.Turn(true, "Kaç dosya\n değişti?"))

        reply(text = "Rica ederim.")
        val job = say("teşekkürler")

        assertEquals(job.trace(), "completed", job.status)
        val last = lastSeen().last()
        assertTrue(last, "teşekkürler" in last && "Also said in this chat" !in last)
        assertTrue("the chat goes on where it was", lastSeen().any { "Yalnızca bir dosya" in it })
    }

    @Test
    fun aWishDuringCiJoinsTheSamePullRequest() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(edit("\"bye\"", "\"goodbye\"", "Bye"))
        reply(call("finish", "summary" to "bye() says goodbye."))

        val job = sayWithCi("hello() \"hello world\" döndürsün", "bye() de \"goodbye\" desin")

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("hello() now greets the world.", "bye() says goodbye."), job.payloads("delivered").map { it.getString("message") })
        assertEquals("bye() says goodbye.", job.end().getString("answer"))
        assertEquals(9, job.end().getInt("prNumber"))
        assertEquals("GREEN", job.end().getString("ciStatus"))
        assertTrue(on("feat/chat-1", "Hello").orEmpty().contains("\"hello world\"") && on("feat/chat-1", "Bye").orEmpty().contains("\"goodbye\""))
    }

    @Test
    fun workThatNeverPassesItsTestsIsSaidToBeThat() {
        reply(edit("\"hello\"", "\"helo\""))
        repeat(16) { reply(call("finish", "summary" to "hello() düzeltildi.")) }

        val job = say("hello() \"hello world\" döndürsün")

        assertEquals(job.trace(), "error", job.status)
        val said = job.end().getString("message")
        assertTrue(said, "son kontrolden geçmedi" in said && "hello() düzeltildi." in said)
        assertNull(pullRequest)

        replies.clear()
        repeat(12) { reply(text = "") }
        val silent = say("tamam, bir daha dene")
        assertTrue(silent.end().getString("message"), "boş cevap" in silent.end().getString("message"))
    }

    @Test
    fun aChangeTakenBackDuringCiClosesItsPullRequest() {
        canClosePullRequests = true
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(call("run_shell", "command" to "git checkout main -- ."))
        reply(call("finish", "summary" to "Geri aldım."))

        val job = sayWithCi("hello() \"hello world\" döndürsün", "vazgeçtim, geri al")

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.end().toString(), job.end().getBoolean("prClosed"))
        assertEquals("Geri aldım.", job.end().getString("answer"))
        assertEquals("closed", pullRequest!!.getString("state"))
    }

    @Test
    fun aClientThatActsOnCiGetsItsResultInARepositoryItCouldTrust() {
        val ledger = CiParityLedger(File(workspaces.absoluteFile.parentFile, "ci-parity-${workspaces.name}.jsonl"))
        repeat(CiParityLedger.TRUST_WINDOW) { n ->
            ledger.record(CiParityLedger.Entry(repo = "Suarez1907/Tessera", pr = n + 1, sha = "$n".repeat(40), mode = CiParityLedger.MODE_WAITED, localPassed = true, ci = VpsGitHubCiWatcher.STATUS_GREEN))
        }
        addWorkflow()
        checkRuns = { JSONArray().put(check(1, "test", "success")) }
        val trusting = { background: Boolean ->
            reply(edit("\"hello\"", "\"hello world\""))
            reply(call("finish", "summary" to "done"))
            val number = ++sent
            run(spec(prompt = "x").copy(newBranch = "feat/chat-$number", waitForCi = true, ciInBackground = background, conversation = ConversationSpec("chat-$number", "x")), jobId = "job-$number")
        }

        assertEquals("BACKGROUND", trusting(true).end().getString("ciStatus"))
        assertEquals("GREEN", trusting(false).end().getString("ciStatus"))
    }

    @Test
    fun theAnswerCanBeWatchedWhileItIsWritten() {
        val stream =
            listOf(
                """data: {"choices":[{"delta":{"role":"assistant","content":"Mer"}}]}""",
                """data: {"choices":[{"delta":{"content":"haba!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":1000,"completion_tokens":5}}""",
                "data: [DONE]",
            ).joinToString("\n\n", postfix = "\n\n")
        replies += { JSONObject().put(STREAM, stream) }

        lateinit var running: VpsJobRegistry.Job
        val job = say("merhaba") { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("Merhaba!", job.end().getString("answer"))
        val shown = running.live.newsFor(LiveReply.Seen())!!
        assertEquals(1, shown.getInt("call"))
        assertTrue(shown.toString(), "Merhaba!".startsWith(shown.getString("text")))
    }

    @Test
    fun aSecretInTheChatIsNotStored() {
        val secret = "ghp_" + "Z9y8X7w6V5u4T3s2R1q0P9o8N7m6L5k4J3i2"
        reply(text = "Bunu bir yere yazma.")
        say("token bu: $secret")
        val kept = File(workspaces.parentFile, "tool-endpoints/conversations/chat-1.json").readText()
        assertTrue(kept, "token bu:" in kept)
        assertFalse(kept, secret in kept)
        assertFalse(kept, "__TESSERA_SECRET" in kept)
    }

    @Test
    fun theChatOfAJobIsReadFromTheRequest() {
        val chat = ConversationSpec("chat-1", "selam")
        val request = JSONObject("""{"repo":"o/r","baseBranch":"main","prompt":"selam"}""")
        assertNull("a job that names no chat stays as it was", VpsJobSpec.fromJson(request, "job-1").conversation)
        request.put("conversation", JSONObject("""{"id":"chat-1","message":" selam ","history":[{"role":"user","text":"a"},{"role":"assistant","text":"b"},{"role":"user","text":"  "}]}"""))
        val read = VpsJobSpec.fromJson(request, "job-1").conversation
        assertEquals(chat.copy(history = listOf(ConversationSpec.Turn(true, "a"), ConversationSpec.Turn(false, "b"))), read)
        assertNull(ConversationSpec.fromJson(JSONObject("""{"id":"../x","message":"selam"}""")))
        assertNull(ConversationSpec.fromJson(JSONObject("""{"id":"chat-1","message":" "}""")))
    }
}
