package com.suarez.coder.vps.harness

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

class PromptContractCheckerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun extract_findsBacktickPathsAndTestCommandsAndTestClasses() {
        val prompt =
            """
            Create `core/src/main/java/com/example/Foo.kt` and `core/src/test/java/com/example/FooTest.kt`.
            After your change, run `./gradlew :core:test --tests "com.example.FooTest"`.
            """.trimIndent()
        val contract = PromptContractChecker.extract(prompt)
        assertEquals(
            listOf("core/src/main/java/com/example/Foo.kt", "core/src/test/java/com/example/FooTest.kt"),
            contract.requiredPaths,
        )
        assertTrue(contract.requiredTestCommands.any { it.contains("./gradlew :core:test") })
        assertTrue(contract.requiredTestClasses.contains("FooTest"))
        assertTrue(contract.hasVerificationContract)
    }

    @Test
    fun evaluate_flagsMissingFileAndMissingPostEditTestRun() {
        val root = tempFolder.newFolder("repo")
        val contract =
            PromptContractChecker.extract(
                "Create `src/Foo.kt` and verify with `./gradlew :core:test` (FooTest).",
            )
        val eval1 =
            PromptContractChecker.evaluate(
                contract = contract,
                worktreeRoot = root,
                hasFileEdits = true,
                passedShellCommandsAfterLastEdit = emptyList(),
                lastShellFailed = false,
            )
        assertFalse(eval1.passed)
        assertEquals(2, eval1.gaps.size)

        // Create the file and record passing gradle test
        File(root, "src").mkdirs()
        File(root, "src/Foo.kt").writeText("class Foo")
        val eval2 =
            PromptContractChecker.evaluate(
                contract = contract,
                worktreeRoot = root,
                hasFileEdits = true,
                passedShellCommandsAfterLastEdit = listOf("./gradlew :core:test"),
                lastShellFailed = false,
            )
        assertTrue(eval2.passed)
        assertTrue(eval2.gaps.isEmpty())
    }

    @Test
    fun evaluate_rejectsWhenLastShellCommandFailedAfterEdit() {
        val root = tempFolder.newFolder("repo-fail")
        val contract = PromptContractChecker.extract("Fix the bug in existing code.")
        val eval =
            PromptContractChecker.evaluate(
                contract = contract,
                worktreeRoot = root,
                hasFileEdits = true,
                passedShellCommandsAfterLastEdit = emptyList(),
                lastShellFailed = true,
                lastShellFailureCommand = "./gradlew :core:test",
            )
        assertFalse(eval.passed)
        assertTrue(eval.gaps.single().contains("exited non-zero"))
    }

    @Test
    fun minimalCodingLoop_rejectsPrematureFinishUntilMissingFileCreatedAndTestPasses() =
        runBlocking {
            val root = tempFolder.newFolder("loop-contract")
            val tools =
                VpsLocalTools(
                    root = root,
                    shellRunner =
                        VpsLocalTools.ShellRunner { cmd, _, _ ->
                            VpsLocalTools.CommandResult(exitCode = 0, output = "BUILD SUCCESSFUL for $cmd")
                        },
                )
            val loop =
                MinimalCodingLoop(
                    worktreeRoot = root,
                    tools = tools,
                    maxTurns = 10,
                    enablePromptContractCheck = true,
                )
            var callCount = 0
            val contractEvents = mutableListOf<JSONObject>()
            val outcome =
                loop.run(
                    prompt = "Create `src/Hello.kt` and run `./gradlew :core:test` (HelloTest).",
                    emit = { type, data ->
                        if (type == "contract_check") contractEvents.add(data)
                    },
                ) { messages, _ ->
                    callCount++
                    when (callCount) {
                        1 ->
                            // Premature finish before creating file or running tests -> should be rejected!
                            MinimalCodingLoop.TurnResponse(
                                text = "",
                                rawMessage = JSONObject().put("role", "assistant"),
                                toolCalls =
                                    listOf(
                                        MinimalCodingLoop.ToolCall(
                                            id = "c1",
                                            name = "finish",
                                            args = JSONObject().put("summary", "premature"),
                                        ),
                                    ),
                            )
                        2 -> {
                            // Verify rejection message was appended as tool result
                            val lastToolMsg = messages.last()
                            assertEquals("tool", lastToolMsg.getString("role"))
                            assertTrue(lastToolMsg.getString("content").contains("FINISH REJECTED"))
                            // Create required file and run passing test
                            MinimalCodingLoop.TurnResponse(
                                text = "",
                                rawMessage = JSONObject().put("role", "assistant"),
                                toolCalls =
                                    listOf(
                                        MinimalCodingLoop.ToolCall(
                                            id = "c2",
                                            name = "write_file",
                                            args = JSONObject().put("path", "src/Hello.kt").put("content", "class Hello"),
                                        ),
                                        MinimalCodingLoop.ToolCall(
                                            id = "c3",
                                            name = "run_shell",
                                            args = JSONObject().put("command", "./gradlew :core:test"),
                                        ),
                                    ),
                            )
                        }
                        else ->
                            MinimalCodingLoop.TurnResponse(
                                text = "",
                                rawMessage = JSONObject().put("role", "assistant"),
                                toolCalls =
                                    listOf(
                                        MinimalCodingLoop.ToolCall(
                                            id = "c4",
                                            name = "finish",
                                            args = JSONObject().put("summary", "all green"),
                                        ),
                                    ),
                            )
                    }
                }
            assertEquals("completed", outcome.stopReason)
            assertEquals("all green", outcome.summary)
            assertEquals(1, contractEvents.size)
            assertEquals(3, callCount)
        }
}
