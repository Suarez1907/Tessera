package com.suarez.coder.vps

import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Whole jobs on the core harness, from the description of the work to the draft pull request. */
class CoreHarnessJobTest : CoreJobTestBase() {
    // ---- the jobs ----------------------------------------------------------------------------------------------------

    @Test
    fun aReplayJobIsWorkedOnAndScoredAndNothingLeavesTheMachine() {
        reply(
            call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"),
            call("run_shell", "command" to "./gradlew test 2>&1 | tail -5"),
            reasoning = "The greeting must live in Hello.kt.",
        )
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "./gradlew test 2>&1 | tail -5"))
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true).copy(evalVerifyCommand = "echo \"proxy=[\$https_proxy]\"; ./gradlew test"))

        assertEquals(job.trace(), "completed", job.status)
        val done = JSONObject(job.events.last().data)
        assertEquals("core", done.getString("harness"))
        assertEquals("completed", done.getString("stopReason"))
        assertEquals("hello() now greets the world.", done.getString("summary"))
        assertEquals("[\"src/main/kotlin/demo/Hello.kt\"]", done.getJSONArray("changedFiles").toString())
        val score = job.payloads("eval_result").single()
        assertTrue(score.getBoolean("passed"))
        assertTrue("the agent works without the network, the verify command has it", score.getString("output").contains("proxy=[${System.getenv("https_proxy").orEmpty()}]"))
        assertEquals(0, github.requestCount)
        assertEquals("only main exists on the remote", "main", git(origin, "branch", "--format=%(refname:short)").trim())

        // The failing run was behind a pipe. The model still saw that it failed.
        assertTrue(messages(requests[1]).last().contains("exit=1"))
        // Every request of the conversation repeats the one before it word for word, so the provider's cache holds.
        assertEquals(3, requests.size)
        for (i in 1 until 3) {
            val before = messages(requests[i - 1])
            assertEquals(before, messages(requests[i]).take(before.size))
            assertEquals(requests[0].getJSONArray("tools").toString(), requests[i].getJSONArray("tools").toString())
        }
        assertEquals(16_384, requests[0].optInt("max_tokens", requests[0].optInt("max_completion_tokens")))
        // The model reads its own thoughts of the earlier turns, thinks long, and samples as its maker advises.
        assertEquals("The greeting must live in Hello.kt.", requests[2].getJSONArray("messages").getJSONObject(2).getString("reasoning_content"))
        assertEquals("high", requests[0].getString("reasoning_effort"))
        assertFalse(requests[0].has("temperature"))

        assertEquals("the job statistics count the core's tools too", 5, job.payloads("benchmark_summary").single().getInt("totalSteps"))
        assertTrue(job.payloads("job_summary").single().toString().contains("\"tool\":\"edit_file\""))
    }

    /** It tries the tests again on broken copies of the change and only reports; on the user's server that took 11 to 14 minutes. */
    @Test
    fun anOlderAppCannotHoldADeliveryUpWithTheMutationGate() {
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "./gradlew test"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = run(spec().copy(mutationGateEnabled = true, mutationMaxMutants = 3))
        assertEquals(job.trace(), "completed", job.status)
        assertEquals(emptyList<JSONObject>(), job.payloads("mutation_kill_score"))
        assertTrue(pushed("src/main/kotlin/demo/Hello.kt")!!.contains("hello world"))
        assertFalse(pullRequest!!.getString("body"), "Mutation" in pullRequest!!.getString("body"))
    }

    @Test
    fun aToolThatTheWorkerDownloadedStaysOutOfThePullRequestAndTheUserIsTold() {
        // What `curl -LO` and `git clone` leave behind, and a worker that stages everything by itself.
        val fetch = "truncate -s 81525848 obscura && git init -q other && touch other/x && git -C other add x && git -C other -c user.name=o -c user.email=o@localhost -c commit.gpgsign=false commit -qm o"
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "$fetch && git add -A"), call("run_shell", "command" to "./gradlew test"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        reply(call("finish", "summary" to "hello() now greets the world. The tool is not in the pull request."))

        val job = run(spec())
        assertEquals(job.trace(), "completed", job.status)
        assertEquals("the worker is told once", 3, requests.size)
        assertTrue(messages(requests[2]).last(), "./obscura (82 MB), ./other (a repository of its own)" in messages(requests[2]).last().replace("\\/", "/"))
        assertEquals("src/main/kotlin/demo/Hello.kt", git(origin, "diff", "--name-only", "main", "feat/core-job").trim())
        val note = "PR'a koymadım: `./obscura` (82 MB), `./other` (indirilmiş başka bir depo). Depoyu kalıcı olarak şişirirdi. Gerekliyse yolunu yazarak iste, örneğin: \"./obscura dosyasını PR'a ekle\"."
        assertTrue(pullRequest!!.getString("body"), note in pullRequest!!.getString("body"))
        val completed = job.payloads("completed").single()
        assertTrue("the chat shows it", note in completed.getString("answer"))
        assertEquals("[\"src/main/kotlin/demo/Hello.kt\"]", job.payloads("job_summary").single().getJSONArray("modifiedFiles").toString())
    }

    /** Seen when a job made slides: git names a new folder and not what is in it, and the work was taken for nothing. */
    @Test
    fun filesThatACommandPutsIntoANewFolderAreDelivered() {
        reply(call("run_shell", "command" to "mkdir -p belgeler/2026 && printf 'PK\\001\\002' > 'belgeler/2026/Yatırımcı sunumu.pptx'"))
        reply(call("finish", "summary" to "Sunum hazır."))
        val job = run(spec())
        assertEquals(job.trace(), "completed", job.status)
        assertEquals("belgeler/2026/Yatırımcı sunumu.pptx", git(origin, "-c", "core.quotePath=false", "diff", "--name-only", "main", "feat/core-job").trim())
        assertTrue(pullRequest!!.getString("body"), "sunumu.pptx" in pullRequest!!.getString("body"))
    }

    @Test
    fun aLargeFileThatTheUserNamesIsDelivered() {
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "truncate -s 6000000 scorer.onnx && ./gradlew test"))
        reply(call("finish", "summary" to "hello() now greets the world, and the model is there."))
        val job = run(spec().let { it.copy(prompt = it.prompt + "\nAdd scorer.onnx to the repository too.") })
        assertEquals(job.trace(), "completed", job.status)
        assertEquals(2, requests.size)
        assertTrue("scorer.onnx" in git(origin, "diff", "--name-only", "main", "feat/core-job"))
        assertFalse("koymadım" in pullRequest!!.getString("body"))
    }

    /** Puts [files] on main; [withoutGradle] takes the Gradle project away. */
    private fun onMain(
        files: Map<String, String>,
        withoutGradle: Boolean = false,
    ) {
        val clone = tmp.newFolder()
        git(clone, "clone", "-q", origin.path, ".")
        files.forEach { (path, text) -> File(clone, path).apply { parentFile.mkdirs() }.writeText(text) }
        if (withoutGradle) git(clone, "rm", "-q", "-r", "gradlew", "src", "settings.gradle.kts", "build.gradle.kts")
        git(clone, "add", "-A")
        git(clone, "-c", "user.name=s", "-c", "user.email=s@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "files")
        git(clone, "push", "-q", "origin", "main")
    }

    @Test
    fun aPullRequestWithoutGradleNamesTheTestsThatTheWorkerRan() {
        val test = "import unittest\n\n\nclass T(unittest.TestCase):\n    def test(self):\n        self.assertIn('hello world', open('hello.py').read())\n"
        onMain(mapOf("test_hello.py" to test, "hello.py" to "def hello():\n    return 'hello'\n"), withoutGradle = true)
        // A machine without pytest: the finish check cannot run there, and that is not the change's fault.
        program("python3", "case \"\$*\" in *pytest*) echo \"/usr/bin/python3: No module named pytest\" >&2; exit 1 ;; esac\nPATH=\"\${PATH#*:}\" exec python3 \"\$@\"")

        reply(call("edit_file", "path" to "hello.py", "old_string" to "'hello'", "new_string" to "'hello world'"), call("run_shell", "command" to "python3 -m unittest -q"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = run(spec())
        assertEquals(job.trace(), "completed", job.status)
        val body = pullRequest!!.getString("body")
        assertTrue(body, "## Tests\nSKIPPED" in body && "- `python3 -m unittest -q`: geçti\n" in body)
    }

    /** A setting of the server that Gradle 9 refuses kept a finished and tested change from its user twice. */
    @Test
    fun aBuildThatTheServerItselfBreaksDoesNotHoldAChangeBack() {
        val broken = "echo \"* Where:\"; echo \"Initialization script '/opt/gradle-home/init.d/old.gradle' line: 4\"; echo; echo '* What went wrong:'; echo 'Could not set unknown property'; echo 'BUILD FAILED in 1s'; exit 1"
        onMain(mapOf("gradlew" to buildScript.replace("ok=1\n", "[ -n \"\${WORKS:-}\" ] || { $broken; }\nok=1\n")))
        reply(edit("\"hello\"", "\"hello world\""), call("run_shell", "command" to "WORKS=1 ./gradlew test"))
        reply(call("finish", "summary" to "hello() now greets the world."))
        val job = run(spec())
        assertEquals(job.trace(), "completed", job.status)
        assertEquals("the worker is not sent to repair what it cannot reach", 2, requests.size)
        val body = pullRequest!!.getString("body")
        assertTrue(body, "sunucudaki Gradle ayarı old.gradle çalışmıyor, satır 4: Could not set unknown property" in body)
        assertTrue(body, "- `WORKS=1 ./gradlew test`: geçti\n" in body)
    }

    @Test
    fun aRustChangeIsCheckedWithCargoAndLeavesItsBuildForTheNextJob() {
        val calls = File(tmp.root, "cargo.log")
        val packages =
            """{"packages":[{"name":"kore","manifest_path":"@/backend/Cargo.toml","targets":[{"kind":["lib"],"name":"kore","src_path":"@/backend/src/lib.rs"}],"dependencies":[]}],"workspace_root":"@/backend"}"""
        onMain(mapOf("backend/Cargo.toml" to "[package]\nname = \"kore\"\n", "backend/src/lib.rs" to "pub fn price() -> u32 {\n    1\n}\n\n#[cfg(test)]\nmod tests {}\n"))
        program(
            "cargo",
            """
            if [ "${'$'}1" = metadata ]; then echo '$packages' | sed "s|@|${'$'}PWD|g"; exit 0; fi
            echo "${'$'}*" >> '${calls.path}'
            [ "${'$'}1" = test ] || exit 0
            [ -d backend/target ] && echo "found a build" >> '${calls.path}'
            mkdir -p backend/target
            grep -q '^    2' backend/src/lib.rs && exit 0
            echo "thread 'tests::two' (17) panicked at src/lib.rs:2:5:"; exit 101
            """.trimIndent(),
        )

        fun work(
            old: String,
            new: String,
        ) = reply(call("edit_file", "path" to "backend/src/lib.rs", "old_string" to old, "new_string" to new), call("finish", "summary" to "price() is $new now."))
        work("    1", "    3")
        work("    3", "    2")
        val job = run(spec(prompt = "price() must return 2."))
        assertEquals(job.trace(), "completed", job.status)
        val test = "test -q --manifest-path backend/Cargo.toml -p kore --no-fail-fast --lib"
        assertEquals(
            listOf(test, test, "found a build", "fmt --manifest-path backend/Cargo.toml -- --check -l", "clippy -q --all-targets --manifest-path backend/Cargo.toml --message-format=short"),
            calls.readLines(),
        )
        assertTrue("the failed finish says why", messages(requests[1]).last().contains("thread 'tests::two' panicked at src/lib.rs:2:5:"))
        assertTrue("the prompt says how to run one test", "backend/ is a Rust workspace with the crates kore." in messages(requests[0]).first())
        val body = pullRequest!!.getString("body")
        assertTrue(body, "## Tests\nCargo doğrulaması geçti" in body && "- `cargo $test`: geçti\n" in body)
        assertFalse("nothing in the Gradle project changed", File(workspaces, "gradle.log").let { it.isFile && "Test" in it.readText().replace("testClasses", "") })

        calls.delete()
        pullRequest = null
        work("    1", "    2")
        assertEquals("completed", run(spec(prompt = "price() must return 2.").copy(newBranch = "feat/core-job-2"), jobId = "job-core-2").status)
        assertEquals(listOf(test, "found a build"), calls.readLines().take(2))
    }

    @Test
    fun aBedrockModelThatWasCutOffInItsThoughtHasToCallATool() {
        fun converse(
            stop: String,
            vararg calls: JSONObject,
        ) {
            val content = JSONArray().put(JSONObject().put("reasoningContent", JSONObject().put("redactedContent", "c2VhbGVk")))
            for (call in calls) {
                val function = call.getJSONObject("function")
                content.put(JSONObject().put("toolUse", JSONObject().put("toolUseId", call.getString("id")).put("name", function.getString("name")).put("input", JSONObject(function.getString("arguments")))))
            }
            replies += {
                JSONObject()
                    .put("output", JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)))
                    .put("stopReason", stop)
                    .put("usage", JSONObject().put("inputTokens", 1_000).put("outputTokens", 16_384))
            }
        }
        converse("max_tokens")
        converse("tool_use", edit("\"hello\"", "\"hello world\""))
        converse("tool_use", call("finish", "summary" to "hello() now greets the world."))
        val ergo = VpsModelBinding("worker", "bedrock", "us.amazon.ergo-1.0", llm.url("/openai/v1").toString(), "sk-test-key-123456")

        val job = run(spec(ergo, evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf(16_384), requests.map { it.getJSONObject("inferenceConfig").getInt("maxTokens") }.distinct())
        assertEquals("only right after the cut", listOf(false, true, false), requests.map { it.getJSONObject("toolConfig").has("toolChoice") })
        assertTrue("its sealed thought goes back", requests[1].toString().contains("c2VhbGVk"))
    }

    @Test
    fun aProviderThatIsDownForMinutesDoesNotCostTheWork() {
        reply(edit("\"hello\"", "\"hello world\""))
        repeat(9) { replies += { JSONObject().put(STATUS, 503) } }
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf(15_000L, 30_000L), job.outagePauses())
        assertEquals("the call is repeated as it was", 1, requests.drop(1).map { messages(it) }.distinct().size)
    }

    @Test
    fun aProviderThatStaysDownEndsTheJob() {
        repeat(100) { replies += { JSONObject().put(STATUS, 503) } }

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals("error", job.status)
        assertTrue(job.trace(), JSONObject(job.events.last().data).getString("message").contains("LLM HTTP 503"))
        assertEquals("a quarter of an hour is enough", 945_000L, job.outagePauses().sum())
    }

    @Test
    fun aThoughtThatWasCutIsFollowedByAnActWithLittleThinking() {
        val thought = "data: " + JSONObject().put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("reasoning_content", "so ".repeat(7_000))))) + "\n\n"
        replies += { JSONObject().put(STREAM, thought + "data: [DONE]\n\n") }
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("high", "low", "high"), requests.map { it.getString("reasoning_effort") })
        assertTrue("the thought is not lost", requests[1].getJSONArray("messages").toString().contains("so so so"))
    }

    @Test
    fun aStreamThatBreaksOffIsAskedForAgain() {
        reply(edit("\"hello\"", "\"hello world\""))
        replies += { JSONObject().put(STREAM, "data: [DONE]\n\n") }
        replies += { JSONObject().put(STREAM, "data: {\"error\":{\"message\":\"server overloaded\",\"type\":\"server_error\"}}\n\n") }
        reply(call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true), SkippedTime())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("the model hears nothing of it", 1, requests.drop(1).map { messages(it) }.distinct().size)
    }

    @Test
    fun aCallWithBrokenArgumentsGoesBackAsJsonEveryServerTakes() {
        fun raw(arguments: Any) =
            reply(JSONObject().put("id", "c${replies.size}").put("type", "function").put("function", JSONObject().put("name", "run_shell").put("arguments", arguments)))
        raw("")
        raw("{'command': 'echo one',}")
        raw("{\"command\": \"echo tw")
        raw(JSONObject().put("command", "echo three"))
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        val sent = messages(requests.last()).map { JSONObject(it) }
        val arguments = sent.mapNotNull { it.optJSONArray("tool_calls") }.map { it.getJSONObject(0).getJSONObject("function").get("arguments") }
        assertEquals(listOf<Any>("{}", """{"command":"echo one"}""", "{}", """{"command":"echo three"}"""), arguments)
        val results = sent.filter { it.optString("role") == "tool" }.map { it.getString("content") }
        assertTrue(results[1], results[1].contains("one"))
        assertTrue(results[2], results[2].startsWith("ERROR: the arguments of this call were cut off"))
        assertTrue(results[3], results[3].contains("three"))
    }

    @Test
    fun aModelThatOnlyThinksIsCalledBackToWorkWithItsThoughts() {
        val chunk = JSONObject("""{"choices":[{"index":0,"delta":{"reasoning_content":"${"think ".repeat(100)}"}}]}""")
        val end = """{"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}"""
        val endless = JSONObject().put(STREAM, "data: $chunk\n\n".repeat(100) + "data: $end\n\n")
        repeat(3) { replies += { endless } }
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec(evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        val conversation = requests[3].getJSONArray("messages")
        val roles = (0 until conversation.length()).map { conversation.getJSONObject(it).getString("role") }
        assertEquals(listOf("system", "user", "assistant", "user", "assistant", "user", "assistant", "user"), roles)
        val lengths = listOf(2, 4, 6).map { conversation.getJSONObject(it).getString("reasoning_content").length }
        assertEquals("twice it is called back early, the third time it may think to its end", listOf(20_400, 20_400, 60_000), lengths)
        assertTrue(conversation.getJSONObject(3).getString("content").contains("Your thoughts so far are kept"))
        assertEquals(5_100, job.payloads("cache").first().getInt("outputTokens"))
    }

    @Test
    fun anOrdinaryJobEndsInADraftPrAndAWrongFinishIsSentBackFirst() {
        reply(edit("\"hello\"", "\"hello moon\""), call("finish", "summary" to "done"))
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec())

        assertEquals(job.trace(), "completed", job.status)
        assertEquals(2, requests.size)
        assertTrue(messages(requests[1]).last(), messages(requests[1]).last().contains("greets() FAILED"))
        assertTrue(pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("hello world"))
        assertEquals("https://github.com/Suarez1907/Tessera/pull/9", JSONObject(job.events.last().data).getString("prUrl"))
        val delivered = JSONObject(job.events.last().data)
        val stat = delivered.getString("diffStat")
        assertEquals("every file is listed once: $stat", 1, stat.lines().count { "Hello.kt" in it })
        val file = delivered.getJSONArray("files").getJSONObject(0)
        assertEquals("src/main/kotlin/demo/Hello.kt +1 -1", "${file.getString("path")} +${file.getInt("added")} -${file.getInt("removed")}")
        val check = delivered.getJSONArray("checks").getJSONObject(0)
        assertTrue(check.toString(), check.getBoolean("passed") && check.getString("kind") == "test" && "HelloTest" in check.getString("command"))
        assertEquals(listOf("landing", "loop", "start", "batch", "map", "suite", "merge", "downloads", "wrapup", "contract", "verify", "tests_first", "stuck", "checkpoint"), layersOf(job))
        val builds = File(workspaces, "gradle.log").readLines()
        assertTrue("the finish ran only the test that covers the change: $builds", ":test --tests *.HelloTest" in builds)
    }

    @Test
    fun aResumedJobChecksWhatItHadDoneBefore() {
        val seed = File(origin.parentFile, "seed")
        git(seed, "checkout", "-q", "-b", "feat/core-job")
        File(seed, "src/main/kotlin/demo/Hello.kt").writeText("package demo\n\nfun hello() = \"hello moon\"\n")
        git(seed, "add", "src")
        git(seed, "-c", "user.name=t", "-c", "user.email=t@localhost", "-c", "commit.gpgsign=false", "commit", "-q", "-m", "wip(vps): checkpoint turn 3")
        git(seed, "push", "-q", origin.path, "feat/core-job")
        reply(call("finish", "summary" to "The earlier job had done it."))
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "hello() now greets the world."))

        val job = run(spec().copy(resumedFromJobId = "job-old", resumeHeadSha = git(seed, "rev-parse", "HEAD").trim()))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[1]).last(), messages(requests[1]).last().contains("greets() FAILED"))
        assertTrue(pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("hello world"))
        val builds = File(workspaces, "gradle.log").readLines()
        assertEquals("both finishes ran the test that covers the change: $builds", 2, builds.count { it == ":test --tests *.HelloTest" })
    }

    @Test
    fun aStuckCheapModelHandsTheWorkOverAndNotItsConversation() {
        reply(edit("\"hello\"", "\"hello moon\""), call("run_shell", "command" to "./gradlew test"))
        repeat(7) { reply() } // one more than the core puts up with
        reply(edit("\"hello moon\"", "\"hello world\""), call("finish", "summary" to "fixed by the second model"))

        val job = run(spec(binding("worker", "deepseek-v4.1-flash"), binding("escalation", "gpt-5.5"), evalOnly = true))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals("deepseek-v4.1-flash", requests.first().getString("model"))
        val last = requests.last()
        assertEquals(job.trace(), "gpt-5.5", last.getString("model"))
        val seen = messages(last)
        assertEquals("system message and task, nothing of the first conversation", 2, seen.size)
        assertTrue(seen[1], seen[1].contains("hello() must return") && seen[1].contains("src/main/kotlin/demo/Hello.kt") && seen[1].contains("greets() FAILED"))
    }

    @Test
    fun aCheapWorkerThatLooksAroundForLongGetsAPlanFromTheArchitect() {
        val files = listOf("Hello.kt", "Bye.kt", "Hello.kt", "Bye.kt", "Hello.kt", "Bye.kt")
        var worked = 0
        answer = { request ->
            when {
                request.getString("model") == "gpt-5.5" -> response(text = "Return hello world from Hello.kt.")
                worked < files.size -> response(call("read_file", "path" to "src/main/kotlin/demo/${files[worked++]}"))
                worked++ == files.size -> response(edit("\"hello\"", "\"hello world\""))
                else -> response(call("finish", "summary" to "done"))
            }
        }

        val job = run(spec(binding("worker", "deepseek-v4.1-flash"), binding("architect", "gpt-5.5"), evalOnly = true, flags = mapOf("TESSERA_CORE_ARCHITECT" to true)))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        val asked = requests.single { it.getString("model") == "gpt-5.5" }
        assertFalse("the architect only answers", asked.has("tools"))
        assertTrue(messages(asked)[1], messages(asked)[1].contains("hello() must return") && messages(asked)[1].contains("fun hello()"))
        assertEquals("plan", job.payloads("core_architect").single().getString("purpose"))
        val next = requests[requests.indexOf(asked) + 1]
        assertTrue(messages(next).last(), messages(next).last().contains("Return hello world from Hello.kt."))
        val before = requests[requests.indexOf(asked) - 1]
        assertEquals("the plan comes after everything the worker's cache holds", messages(before), messages(next).take(messages(before).size))
    }

    @Test
    fun anArchitectThatDoesNotAnswerCostsTheWorkerNothing() {
        var worked = 0
        answer = { request ->
            when {
                request.getString("model") == "gpt-5.5" -> JSONObject().put(STATUS, 400)
                worked++ < 6 -> response(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
                worked == 7 -> response(edit("\"hello\"", "\"hello world\""))
                else -> response(call("finish", "summary" to "done"))
            }
        }

        val job = run(spec(binding("worker", "deepseek-v4.1-flash"), binding("architect", "gpt-5.5"), evalOnly = true, flags = mapOf("TESSERA_CORE_ARCHITECT" to true)))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals(0, job.payloads("core_architect").size)
        assertEquals("a layer without an answer stays on", 0, job.payloads("core_layer_off").size)
    }

    @Test
    fun aLayerThatFailsDoesNotStopTheJob() {
        reply(edit("\"hello\"", "\"hello world\""), call("finish", "summary" to "done"))
        // The review gets an error from the server: no reply is left for it.

        val job = run(spec(evalOnly = true, flags = mapOf("TESSERA_CORE_REVIEW" to true)))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.payloads("eval_result").single().getBoolean("passed"))
        assertEquals("review", job.payloads("core_layer_off").single().getString("layer"))
    }

    @Test
    fun swarmBranchesWorkOnTheirOwnFilesAndTheMainConversationFinishes() {
        val part = { id: String, file: String ->
            """{"id":"$id","title":"$file","ownedPaths":["src/main/kotlin/demo/$file.kt"],"moduleScope":"src","instructions":"Change $file.kt","verifyCommand":"","dependsOn":[]}"""
        }
        val split = """{"sharedInterfaceContract":"none","subtasks":[${part("a", "Hello")},${part("b", "Bye")}],"integrationVerifyCommand":""}"""
        answer = { request ->
            val messages = messages(request)
            val task = messages[1]
            when {
                "PARALEL SWARM DAG" in messages[0] -> response(text = split)
                "Your part is \\\"Hello\\\"" in task && messages.size == 2 -> response(edit("\"hello\"", "\"hello world\""), edit("\"bye\"", "\"mine now\"", "Bye"))
                "Your part is \\\"Bye\\\"" in task && messages.size == 2 -> response(edit("\"bye\"", "\"goodbye\"", "Bye"))
                else -> response(call("finish", "summary" to "done"))
            }
        }

        val job = run(spec(swarm = true, prompt = "hello() must return \"hello world\" and bye() must return \"goodbye\"."))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.trace(), pushed("src/main/kotlin/demo/Hello.kt").orEmpty().contains("\"hello world\""))
        assertTrue(job.trace(), pushed("src/main/kotlin/demo/Bye.kt").orEmpty().contains("\"goodbye\""))
        val refused = job.payloads("tool_result").map { it.getString("preview") }.single { it.startsWith("BLOCKED") }
        assertTrue(refused, "Bye.kt belongs to another branch" in refused)
        val main = requests.map { messages(it) }.first { "[SWARM v2" in it[1] }
        assertTrue(main[1], "hello() must return" in main[1])
        val builds = File(workspaces, "gradle.log").readLines()
        assertTrue("the last conversation checked the work of both branches: $builds", ":test --tests *.ByeTest --tests *.HelloTest" in builds)
    }

    @Test
    fun aBranchIsNotAskedForTheFilesOfTheOthers() {
        val part = { name: String ->
            """{"id":"$name","title":"$name","ownedPaths":["src/main/kotlin/demo/$name.kt","docs/$name.md"],"moduleScope":"src","instructions":"Change $name.kt","verifyCommand":"","dependsOn":[]}"""
        }
        val split = """{"sharedInterfaceContract":"none","subtasks":[${part("Hello")},${part("Bye")}],"integrationVerifyCommand":""}"""
        answer = { request ->
            val messages = messages(request)
            val name = Regex("""Your part is \\"(\w+)\\"""").find(messages[1])?.groupValues?.get(1)
            when {
                "PARALEL SWARM DAG" in messages[0] -> response(text = split)
                name != null && messages.size == 2 ->
                    response(
                        call("run_shell", "command" to "cat > $name.txt <<'EOF'\n$(date)\nEOF\nrm $name.txt"),
                        if (name == "Hello") edit("\"hello\"", "\"hello world\"") else edit("\"bye\"", "\"goodbye\"", "Bye"),
                        call("write_file", "path" to "docs/$name.md", "content" to "# $name\n"),
                    )
                else -> response(call("finish", "summary" to "done"))
            }
        }

        val job = run(spec(swarm = true, prompt = "hello() must return \"hello world\" and bye() \"goodbye\". Say so in docs/Hello.md and docs/Bye.md."))

        assertEquals(job.trace(), "completed", job.status)
        assertEquals("# Hello\n# Bye\n", pushed("docs/Hello.md").orEmpty() + pushed("docs/Bye.md").orEmpty())
        assertEquals("no branch was sent back", emptyList<String>(), job.payloads("contract_check").map { it.getString("message") })
        assertEquals("a heredoc is no set-up", emptyList<String>(), job.payloads("tool_result").map { it.getString("preview") }.filter { "BLOCKED" in it })
        val last = requests.map { messages(it) }.first { "[SWARM v2" in it[1] }
        assertTrue(last[1], "Do not go through finished parts again" in last[1])
    }

    @Test
    fun aQuestionIsAnsweredWithoutTouchingTheRepository() {
        reply(call("read_file", "path" to "src/main/kotlin/demo/Hello.kt"))
        reply(call("finish", "summary" to "It returns \"hello\", see src/main/kotlin/demo/Hello.kt:3."))

        val job = run(spec(readOnly = true, prompt = "What does hello() return?"))

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(job.trace(), JSONObject(job.events.last().data).toString().contains("Hello.kt:3"))
        val tools = requests[0].getJSONArray("tools").let { t -> (0 until t.length()).map { t.getJSONObject(it).getJSONObject("function").getString("name") } }
        assertFalse(tools.toString(), "edit_file" in tools || "write_file" in tools)
        assertFalse("nothing was built", File(workspaces, "gradle.log").exists())
        assertEquals("main", git(origin, "branch", "--format=%(refname:short)").trim())
    }

    @Test
    fun aMessageSentDuringTheJobReachesTheModel() {
        lateinit var running: VpsJobRegistry.Job
        reply(edit("\"hello\"", "\"hello world\""), before = { running.inbox.add(UserMessage("Please also keep the function public.")) })
        reply(call("finish", "summary" to "done"))

        val job = run(spec(evalOnly = true)) { running = it }

        assertEquals(job.trace(), "completed", job.status)
        assertTrue(messages(requests[1]).any { it.contains("Please also keep the function public.") })
    }

    private fun layersOf(job: VpsJobRegistry.Job): List<String> =
        job.payloads("harness_mode").first().getJSONArray("layers").let { l -> (0 until l.length()).map { l.getString(it) } }

    /** A request in Turkish shares no word with the code, so it is put into English first and then looked up. */
    @Test
    fun aRequestThatNamesNoPlaceComesWithTheFilesItIsAbout() {
        words = "Say goodbye differently: bye, farewell"
        reply(edit("\"bye\"", "\"goodbye\"", file = "Bye"), edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "Tamam."))
        val job = run(spec(prompt = "Vedalaşma metni yanlış, onu düzelt"))
        assertEquals(job.trace(), "completed", job.status)
        assertEquals(listOf("<message>\nVedalaşma metni yanlış, onu düzelt\n</message>"), wordQuestions.toList())
        val places = job.payloads("places").single()
        assertEquals("src/main/kotlin/demo/Bye.kt", places.getJSONArray("files").getString(0))
        val first = requests.first().getJSONArray("messages").toString()
        assertTrue(first, "- src/main/kotlin/demo/Bye.kt" in first.replace("\\/", "/"))
    }

    @Test
    fun aRequestThatNamesItsPlaceIsNotLookedUp() {
        reply(edit("\"hello\"", "\"hello world\""))
        reply(call("finish", "summary" to "Done."))
        val job = run(spec(prompt = "`hello()` yanlış, \"hello world\" dönmeli"))
        assertEquals(job.trace(), "completed", job.status)
        assertEquals(emptyList<String>(), wordQuestions.toList())
        assertEquals(0, job.payloads("places").size)
    }
}
