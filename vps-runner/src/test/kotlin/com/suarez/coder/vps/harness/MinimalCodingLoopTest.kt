package com.suarez.coder.vps.harness

import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class MinimalCodingLoopTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun newLoop(
        root: File,
        readOnly: Boolean = false,
        maxTurns: Int = 10,
        compactTriggerTokens: Long = 120_000L,
    ): MinimalCodingLoop {
        val tools = VpsLocalTools(root = root)
        return MinimalCodingLoop(
            worktreeRoot = root,
            tools = tools,
            readOnly = readOnly,
            maxTurns = maxTurns,
            compactTriggerTokens = compactTriggerTokens,
        )
    }

    @Test
    fun isEnabled_respectsSpecHarnessFlagsAndEnv() {
        val base = VpsJobSpec(repo = "Suarez1907/coder", baseBranch = "main", newBranch = "feat/x", prompt = "hi")
        assertFalse(MinimalCodingLoop.isEnabled(base) { null })
        assertTrue(MinimalCodingLoop.isEnabled(base.copy(harness = "minimal")) { null })
        assertFalse(MinimalCodingLoop.isEnabled(base.copy(harness = "wheel")) { "minimal" })
        assertTrue(
            MinimalCodingLoop.isEnabled(base.copy(harnessFlags = mapOf("TESSERA_MINIMAL_HARNESS" to true))) { null },
        )
        assertTrue(MinimalCodingLoop.isEnabled(base) { key -> if (key == MinimalCodingLoop.ENV_MODE) "minimal" else null })
    }

    @Test
    fun readFile_neverEmitsOmittedDedupStubOnRepeatedReads() {
        val root = tmp.newFolder("wt-read")
        File(root, "Hello.kt").writeText("package demo\n\nfun greet() = \"hi\"\n")
        val loop = newLoop(root)

        val first = loop.executeTool("read_file", JSONObject().put("path", "Hello.kt"))
        val second = loop.executeTool("read_file", JSONObject().put("path", "Hello.kt"))

        assertEquals(first, second)
        assertTrue(first.contains("fun greet()"))
        assertFalse(second.contains("UNCHANGED"))
    }

    @Test
    fun editFile_replacesExactUniqueMatchAndRejectsAmbiguousOrMissing() {
        val root = tmp.newFolder("wt-edit")
        val file = File(root, "App.kt")
        file.writeText("val a = 1\nval b = 2\nval a = 1\n")
        val loop = newLoop(root)

        val dup = loop.executeTool(
            "edit_file",
            JSONObject().put("path", "App.kt").put("old_string", "val a = 1").put("new_string", "val a = 9"),
        )
        assertTrue(dup.startsWith("ERROR:"))
        assertTrue(dup.contains("matched 2 locations"))

        val ok = loop.executeTool(
            "edit_file",
            JSONObject().put("path", "App.kt").put("old_string", "val b = 2").put("new_string", "val b = 42"),
        )
        assertTrue(ok.startsWith("OK:"))
        assertTrue(file.readText().contains("val b = 42"))

        val missing = loop.executeTool(
            "edit_file",
            JSONObject().put("path", "App.kt").put("old_string", "nonexistent").put("new_string", "x"),
        )
        assertTrue(missing.startsWith("ERROR:"))
    }

    @Test
    fun writeFile_blocksPathTraversalOutsideWorktree() {
        val root = tmp.newFolder("wt-write")
        val loop = newLoop(root)

        val blocked = loop.executeTool(
            "write_file",
            JSONObject().put("path", "../escape.txt").put("content", "nope"),
        )
        assertTrue(blocked.startsWith("ERROR:"))
        assertFalse(File(root.parentFile, "escape.txt").exists())

        val ok = loop.executeTool(
            "write_file",
            JSONObject().put("path", "nested/dir/File.kt").put("content", "val x = 1\n"),
        )
        assertTrue(ok.startsWith("OK:"))
        assertTrue(File(root, "nested/dir/File.kt").exists())
    }

    @Test
    fun runShell_blocksWhatTheOtherLoopsBlock() {
        val loop = newLoop(tmp.newFolder("wt-shell-block"))
        val push = loop.executeTool("run_shell", JSONObject().put("command", "git push origin HEAD:main"))
        assertTrue(push, push.startsWith("exit=126\nBLOCKED:"))
        assertTrue(loop.executeTool("run_shell", JSONObject().put("command", "echo ok")).startsWith("exit=0"))
    }

    @Test
    fun capShellOutputPreservingTail_keepsFinalCompilerErrorLines() {
        val head = "HEADER_LINE\n" + "x".repeat(5_000)
        val tail = "\n" + "y".repeat(20_000) + "\nERROR_TAIL: Unresolved reference: foo"
        val capped = MinimalCodingLoop.capShellOutputPreservingTail(head + tail)

        assertTrue(capped.startsWith("HEADER_LINE"))
        assertTrue(capped.contains("ERROR_TAIL: Unresolved reference: foo"))
        assertTrue(capped.contains("chars omitted"))
    }

    @Test
    fun maybeCompactHistory_doesNotTriggerBelowHighWatermark() {
        val root = tmp.newFolder("wt-compact")
        val loop = newLoop(root, compactTriggerTokens = 120_000L)
        val msgs = mutableListOf(
            JSONObject().put("role", "system").put("content", "sys"),
            JSONObject().put("role", "user").put("content", "task"),
        )
        repeat(30) { i ->
            msgs.add(
                JSONObject()
                    .put("role", "tool")
                    .put("tool_call_id", "c$i")
                    .put("name", "read_file")
                    .put("content", "line ".repeat(200)),
            )
        }
        assertFalse(loop.maybeCompactHistory(msgs))
    }

    @Test
    fun run_executesMultiTurnReadEditFinishLoop() = runBlocking {
        val root = tmp.newFolder("wt-e2e")
        File(root, "Main.kt").writeText("fun answer() = 41\n")
        val loop = newLoop(root, maxTurns = 5)
        var callIndex = 0

        val outcome =
            loop.run(prompt = "Change answer() to 42") { messages, toolDefs ->
                assertEquals(6, toolDefs.length())
                callIndex++
                when (callIndex) {
                    1 ->
                        MinimalCodingLoop.TurnResponse(
                            text = "",
                            rawMessage =
                                JSONObject()
                                    .put("role", "assistant")
                                    .put("content", "")
                                    .put(
                                        "tool_calls",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "tc1")
                                                .put("type", "function")
                                                .put(
                                                    "function",
                                                    JSONObject()
                                                        .put("name", "read_file")
                                                        .put("arguments", JSONObject().put("path", "Main.kt").toString()),
                                                ),
                                        ),
                                    ),
                            toolCalls = listOf(MinimalCodingLoop.ToolCall("tc1", "read_file", JSONObject().put("path", "Main.kt"))),
                        )

                    2 -> {
                        // Verify the read_file output arrived verbatim in history
                        val lastMsg = messages.last()
                        assertEquals("tool", lastMsg.getString("role"))
                        assertTrue(lastMsg.getString("content").contains("fun answer() = 41"))
                        MinimalCodingLoop.TurnResponse(
                            text = "",
                            rawMessage =
                                JSONObject()
                                    .put("role", "assistant")
                                    .put("content", "")
                                    .put(
                                        "tool_calls",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "tc2")
                                                .put("type", "function")
                                                .put(
                                                    "function",
                                                    JSONObject()
                                                        .put("name", "edit_file")
                                                        .put(
                                                            "arguments",
                                                            JSONObject()
                                                                .put("path", "Main.kt")
                                                                .put("old_string", "fun answer() = 41")
                                                                .put("new_string", "fun answer() = 42")
                                                                .toString(),
                                                        ),
                                                ),
                                        ),
                                    ),
                            toolCalls =
                                listOf(
                                    MinimalCodingLoop.ToolCall(
                                        "tc2",
                                        "edit_file",
                                        JSONObject()
                                            .put("path", "Main.kt")
                                            .put("old_string", "fun answer() = 41")
                                            .put("new_string", "fun answer() = 42"),
                                    ),
                                ),
                        )
                    }

                    else ->
                        MinimalCodingLoop.TurnResponse(
                            text = "",
                            rawMessage =
                                JSONObject()
                                    .put("role", "assistant")
                                    .put("content", "")
                                    .put(
                                        "tool_calls",
                                        JSONArray().put(
                                            JSONObject()
                                                .put("id", "tc3")
                                                .put("type", "function")
                                                .put(
                                                    "function",
                                                    JSONObject()
                                                        .put("name", "finish")
                                                        .put("arguments", JSONObject().put("summary", "Updated answer() to 42.").toString()),
                                                ),
                                        ),
                                    ),
                            toolCalls = listOf(MinimalCodingLoop.ToolCall("tc3", "finish", JSONObject().put("summary", "Updated answer() to 42."))),
                        )
                }
            }

        assertEquals("completed", outcome.stopReason)
        assertEquals(3, outcome.turns)
        assertEquals(3, outcome.toolCalls)
        assertEquals("fun answer() = 42\n", File(root, "Main.kt").readText())
    }

    @Test
    fun run_recoversFromTransientEmptyResponseException() = runBlocking {
        val root = tmp.newFolder("wt-empty-retry")
        val loop = newLoop(root, maxTurns = 6)
        var calls = 0
        val events = mutableListOf<String>()

        val outcome =
            loop.run(
                prompt = "Say hello",
                emit = { type, _ -> events.add(type) },
            ) { _, _ ->
                calls++
                if (calls == 1) throw IOException("LLM boş yanıt (worker)")
                MinimalCodingLoop.TurnResponse(
                    text = "",
                    rawMessage = JSONObject().put("role", "assistant").put("content", ""),
                    toolCalls = listOf(MinimalCodingLoop.ToolCall("tc_fin", "finish", JSONObject().put("summary", "Done after retry."))),
                )
            }

        assertEquals("completed", outcome.stopReason)
        assertEquals(2, calls)
        assertEquals("Done after retry.", outcome.summary)
        assertTrue(events.contains("llm_retry"))
    }

    @Test
    fun run_nudgesOnceOnToollessTextThenAcceptsFinishTool() = runBlocking {
        val root = tmp.newFolder("wt-toolless-nudge")
        val loop = newLoop(root, maxTurns = 6)
        var calls = 0
        val events = mutableListOf<String>()

        val outcome =
            loop.run(
                prompt = "Check files",
                emit = { type, _ -> events.add(type) },
            ) { messages, _ ->
                calls++
                if (calls == 1) {
                    // Model accidentally writes plain-text JSON instead of structured toolUse
                    MinimalCodingLoop.TurnResponse(
                        text = """{"name": "run_shell", "arguments": {"command": "./gradlew test"}}""",
                        rawMessage = JSONObject().put("role", "assistant").put("content", "plain json"),
                        toolCalls = emptyList(),
                    )
                } else {
                    assertTrue(messages.last().optString("content").contains("finish"))
                    MinimalCodingLoop.TurnResponse(
                        text = "",
                        rawMessage = JSONObject().put("role", "assistant").put("content", ""),
                        toolCalls = listOf(MinimalCodingLoop.ToolCall("tc_done", "finish", JSONObject().put("summary", "Verified and done."))),
                    )
                }
            }

        assertEquals("completed", outcome.stopReason)
        assertEquals(2, calls)
        assertEquals("Verified and done.", outcome.summary)
        assertTrue(events.contains("llm_retry"))
    }

    @Test
    fun run_appendsReasoningAssistantTurnAndContinueOnEmptyResponse() = runBlocking {
        val root = tmp.newFolder("wt-empty-reasoning")
        val loop = newLoop(root, maxTurns = 6)
        var calls = 0

        val outcome =
            loop.run(prompt = "Think and finish") { messages, _ ->
                calls++
                if (calls == 1) {
                    val reasoningMsg =
                        JSONObject()
                            .put("role", "assistant")
                            .put("content", "")
                            .put(
                                "converse_reasoning_blocks",
                                JSONArray().put(JSONObject().put("reasoningText", JSONObject().put("text", "thinking..."))),
                            )
                    MinimalCodingLoop.TurnResponse(
                        text = "",
                        rawMessage = reasoningMsg,
                        toolCalls = emptyList(),
                        costUsd = 0.01,
                    )
                } else {
                    val prevAssistant = messages[messages.size - 2]
                    val lastUser = messages.last()
                    assertEquals("assistant", prevAssistant.optString("role"))
                    assertEquals(1, prevAssistant.optJSONArray("converse_reasoning_blocks")?.length())
                    assertEquals("user", lastUser.optString("role"))
                    assertEquals("Continue", lastUser.optString("content"))
                    MinimalCodingLoop.TurnResponse(
                        text = "",
                        rawMessage = JSONObject().put("role", "assistant").put("content", ""),
                        toolCalls = listOf(MinimalCodingLoop.ToolCall("tc_f", "finish", JSONObject().put("summary", "Finished after Continue."))),
                    )
                }
            }

        assertEquals("completed", outcome.stopReason)
        assertEquals(2, calls)
        assertEquals("Finished after Continue.", outcome.summary)
    }
}
