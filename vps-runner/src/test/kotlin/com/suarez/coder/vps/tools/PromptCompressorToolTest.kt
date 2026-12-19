package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptCompressorToolTest {
    private val calls = mutableListOf<List<String>>()
    private val seenInputs = mutableListOf<String>()

    /** Controls what the fake CLI does. By default the CLI is not installed, so the built-in engine runs. */
    private var behavior: (List<String>) -> ProcessOutput = { throw IOException("Cannot run program") }

    private val fakeRunner =
        ProcessRunner { command, _, _ ->
            calls += command
            seenInputs += File(command.last()).readText(Charsets.UTF_8)
            behavior(command)
        }

    private fun tool(
        flag: String? = "1",
        executables: List<String> = listOf("prompt-compressor", "llmlingua"),
        runner: ProcessRunner = fakeRunner,
    ) = PromptCompressorTool(
        processRunner = runner,
        envProvider = { if (it == PromptCompressorTool.FLAG) flag else null },
        executables = executables,
    )

    @Test
    fun flagOffReturnsInputUnchangedAndNeverRunsCli() {
        val input = "\u001B[31mERROR\u001B[0m boom\nERROR boom"
        for (flag in listOf(null, "", "0", "false", "off")) {
            val r = tool(flag).compress(input)
            assertFalse(flag.toString(), r.ok)
            assertEquals(input, r.compressedText)
            assertEquals(input.length, r.originalChars)
            assertEquals(input.length, r.compressedChars)
            assertEquals(0.0, r.savingsPct, 0.0)
            assertEquals("none", r.engine)
            assertEquals("disabled", r.fallbackReason)
        }
        assertTrue(calls.isEmpty())
    }

    @Test
    fun truthyFlagValuesEnableTheTool() {
        for (flag in listOf("1", "true", "YES", " on ")) {
            val r = tool(flag).compress("a\na")
            assertTrue(flag, r.ok)
            assertEquals("a [x2]", r.compressedText)
        }
    }

    @Test
    fun ansiEscapesAreStripped() {
        val input = "\u001B[1;31mERROR\u001B[0m: disk \u001B[33mfull\u001B[0m\u001B]0;title\u0007 done"
        val r = tool().compress(input)
        assertTrue(r.ok)
        assertEquals("builtin_fallback", r.engine)
        assertEquals("ERROR: disk full done", r.compressedText)
        assertFalse(r.compressedText.contains('\u001B'))
    }

    @Test
    fun consecutiveIdenticalLinesCollapseWithCount() {
        val r = tool().compress("retry\nretry\nretry\nok\nretry")
        assertEquals("retry [x3]\nok\nretry", r.compressedText)
    }

    @Test
    fun blankLinesAreNotCollapsed() {
        val r = tool().compress("a\n\n\nb")
        assertEquals("a\n\n\nb", r.compressedText)
    }

    @Test
    fun longStackFrameRunsAreCut() {
        val frames = (1..6).map { "\tat com.example.Svc.step$it(Svc.kt:$it)" }
        val input = (listOf("java.lang.IllegalStateException: boom") + frames + "Caused by: root").joinToString("\n")
        val r = tool().compress(input)
        assertEquals(
            listOf(
                "java.lang.IllegalStateException: boom",
                "\tat com.example.Svc.step1(Svc.kt:1)",
                "\tat com.example.Svc.step2(Svc.kt:2)",
                "\tat com.example.Svc.step3(Svc.kt:3)",
                "    ... [3 more stack frames]",
                "Caused by: root",
            ).joinToString("\n"),
            r.compressedText,
        )
    }

    @Test
    fun middleTrimKeepsHeadTailAndMiddleErrorsWithinTarget() {
        val input =
            (0 until 2000).joinToString("\n") { i ->
                if (i == 1000) "ERROR: payment gateway timed out" else "info step $i processed ok"
            }
        val target = 4_000
        val r = tool().compress(input, target)
        assertTrue(r.ok)
        assertEquals("builtin_fallback", r.engine)
        assertTrue("was ${r.compressedChars}", r.compressedChars <= target)
        assertEquals(r.compressedText.length, r.compressedChars)
        assertTrue(r.compressedText.startsWith("info step 0 processed ok\n"))
        assertTrue(r.compressedText.endsWith("info step 1999 processed ok"))
        assertTrue(r.compressedText.contains("ERROR: payment gateway timed out"))
        assertTrue(r.compressedText.contains("lines omitted"))
        assertTrue(r.savingsPct > 80.0)
    }

    @Test
    fun outputNeverExceedsTargetForOversizedSingleLine() {
        val r = tool().compress("x".repeat(50_000), targetChars = 1_000)
        assertTrue(r.compressedChars <= 1_000)
        assertTrue(r.compressedText.startsWith("xxx"))
        assertTrue(r.compressedText.contains("chars cut"))
    }

    @Test
    fun savingsPctIsComputedFromLengths() {
        val input = "x\n".repeat(99) + "x"
        val r = tool().compress(input)
        assertEquals("x [x100]", r.compressedText)
        assertEquals(199, r.originalChars)
        assertEquals(8, r.compressedChars)
        assertEquals(96.0, r.savingsPct, 0.0001)
    }

    @Test
    fun emptyInputIsHandled() {
        val r = tool().compress("")
        assertTrue(r.ok)
        assertEquals("", r.compressedText)
        assertEquals(0, r.compressedChars)
        assertEquals(0.0, r.savingsPct, 0.0)
    }

    @Test
    fun externalCliOutputIsUsedWhenItAnswers() {
        val input = "a long input ".repeat(100)
        behavior = { ProcessOutput(exitCode = 0, stdout = "compressed summary\n") }
        val r = tool().compress(input, targetChars = 500)
        assertTrue(r.ok)
        assertEquals("prompt-compressor", r.engine)
        assertNull(r.fallbackReason)
        assertEquals("compressed summary", r.compressedText)
        assertEquals(listOf("prompt-compressor", "--target-chars", "500"), calls.single().dropLast(1))
        assertEquals(input, seenInputs.single())
        assertFalse("temp input must be deleted", File(calls.single().last()).exists())
    }

    @Test
    fun missingFirstCliFallsThroughToNextName() {
        behavior = { command ->
            if (command.first() == "prompt-compressor") throw IOException("not found")
            ProcessOutput(exitCode = 0, stdout = "via llmlingua")
        }
        val r = tool().compress("some text")
        assertEquals("llmlingua", r.engine)
        assertNull(r.fallbackReason)
        assertEquals("via llmlingua", r.compressedText)
        assertEquals(listOf("prompt-compressor", "llmlingua"), calls.map { it.first() })
    }

    @Test
    fun allCliNamesMissingFallsBackToBuiltin() {
        val r = tool().compress("ok\nok")
        assertTrue(r.ok)
        assertEquals("builtin_fallback", r.engine)
        assertEquals("cli_unavailable", r.fallbackReason)
        assertEquals("ok [x2]", r.compressedText)
        assertEquals(2, calls.size)
    }

    @Test
    fun nonZeroExitFallsBackWithoutTryingOtherNames() {
        behavior = { ProcessOutput(exitCode = 2, stdout = "partial") }
        val r = tool().compress("ok\nok")
        assertEquals("builtin_fallback", r.engine)
        assertEquals("cli_exit_2", r.fallbackReason)
        assertEquals("ok [x2]", r.compressedText)
        assertEquals(1, calls.size)
    }

    @Test
    fun timeoutFallsBackWithReason() {
        behavior = { ProcessOutput(exitCode = -1, stdout = "", timedOut = true) }
        val r = tool().compress("text")
        assertEquals("builtin_fallback", r.engine)
        assertEquals("cli_timeout", r.fallbackReason)
    }

    @Test
    fun emptyCliOutputFallsBackWithReason() {
        behavior = { ProcessOutput(exitCode = 0, stdout = "  \n") }
        val r = tool().compress("text")
        assertEquals("builtin_fallback", r.engine)
        assertEquals("cli_empty_output", r.fallbackReason)
    }

    @Test
    fun cliOutputOverTargetIsTrimmed() {
        behavior = { ProcessOutput(exitCode = 0, stdout = "line\n".repeat(2000)) }
        val r = tool().compress("x".repeat(10_000), targetChars = 300)
        assertEquals("prompt-compressor", r.engine)
        assertTrue(r.compressedChars <= 300)
    }

    @Test
    fun failOpenWhenEnvironmentThrows() {
        val r =
            PromptCompressorTool(
                processRunner = fakeRunner,
                envProvider = { throw IllegalStateException("env unavailable") },
            ).compress("text")
        assertFalse(r.ok)
        assertEquals("text", r.compressedText)
        assertEquals("disabled", r.fallbackReason)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun failOpenWhenRunnerThrowsUnexpectedException() {
        val throwing = ProcessRunner { _, _, _ -> throw IllegalStateException("boom") }
        val r = tool(runner = throwing).compress("ok\nok")
        assertTrue(r.ok)
        assertEquals("builtin_fallback", r.engine)
        assertEquals("cli_unavailable", r.fallbackReason)
        assertEquals("ok [x2]", r.compressedText)
    }
}
