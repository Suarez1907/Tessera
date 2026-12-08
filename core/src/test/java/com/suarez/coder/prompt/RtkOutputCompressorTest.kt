package com.suarez.coder.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RtkOutputCompressorTest {
    @Test
    fun stripsAnsiEscapesAndProgressOverwritesWhilePreservingErrors() {
        val raw =
            buildString {
                append("\u001B[32mDownloading https://repo.example/a.jar\u001B[0m\n")
                append("[==>       ] 20%\r[======>   ] 60%\r[==========] 100%\n")
                append("\u001B[31me: file:///app/Main.kt:18:5 Unresolved reference: missingFn\u001B[0m\n")
                append("FAILURE: Build failed with an exception.\n")
            }

        val res = RtkOutputCompressor.compress(raw, command = "./gradlew test", exitCode = 1)
        assertFalse("ANSI codes must be stripped: ${res.output}", res.output.contains("\u001B"))
        assertFalse("Downloading line must be removed: ${res.output}", res.output.contains("Downloading"))
        assertFalse("Progress bar must be collapsed: ${res.output}", res.output.contains("60%"))
        assertTrue(res.output.contains("e: file:///app/Main.kt:18:5 Unresolved reference: missingFn"))
        assertTrue(res.output.contains("FAILURE: Build failed with an exception."))
        assertTrue(res.bytesSaved > 0)
        assertTrue(res.estimatedTokensSaved > 0)
    }

    @Test
    fun collapsesGradleNoiseAndPassingTestsWhilePreservingCompilerAndStackTracesVerbatim() {
        val raw =
            buildString {
                appendLine("exit=1 duration_ms=4210")
                appendLine("Starting a Gradle Daemon, 1 incompatible Daemon could not be reused.")
                repeat(25) { idx ->
                    appendLine("> Task :module$idx:compileKotlin UP-TO-DATE")
                }
                repeat(10) { idx ->
                    appendLine("com.suarez.coder.PassTest > passCase$idx PASSED")
                }
                appendLine("> Task :app:compileDebugKotlin FAILED")
                appendLine("e: file:///app/src/Foo.kt:42:12 Type mismatch: inferred type is String but Int was expected")
                appendLine("com.suarez.coder.FailTest > failingCase FAILED")
                appendLine("java.lang.AssertionError: expected:<200> but was:<500>")
                for (frame in 1..15) {
                    appendLine("\tat com.suarez.coder.Frame.step$frame(Frame.kt:$frame)")
                }
                appendLine("Caused by: java.lang.IllegalStateException: boom")
                appendLine("\tat com.suarez.coder.RootCause.run(RootCause.kt:9)")
                appendLine("* What went wrong:")
                appendLine("Execution failed for task ':app:testDebugUnitTest'.")
            }

        val res = RtkOutputCompressor.compress(raw, command = "./gradlew testDebugUnitTest", exitCode = 1)
        assertEquals(RtkOutputCompressor.OutputProfile.GRADLE, res.profile)
        assertTrue(res.output.contains("exit=1 duration_ms=4210"))
        assertFalse(res.output.contains("UP-TO-DATE"))
        assertFalse(res.output.contains("Starting a Gradle Daemon"))
        assertFalse(res.output.contains("passCase5 PASSED"))
        assertTrue(res.output.contains("repetitive/up-to-date lines collapsed"))
        assertTrue(res.output.contains("> Task :app:compileDebugKotlin FAILED"))
        assertTrue(res.output.contains("e: file:///app/src/Foo.kt:42:12 Type mismatch"))
        assertTrue(res.output.contains("com.suarez.coder.FailTest > failingCase FAILED"))
        assertTrue(res.output.contains("java.lang.AssertionError: expected:<200> but was:<500>"))
        assertTrue(res.output.contains("at com.suarez.coder.Frame.step1(Frame.kt:1)"))
        assertTrue(res.output.contains("at com.suarez.coder.Frame.step8(Frame.kt:8)"))
        assertFalse(res.output.contains("at com.suarez.coder.Frame.step15(Frame.kt:15)"))
        assertTrue(res.output.contains("Caused by: java.lang.IllegalStateException: boom"))
        assertTrue(res.output.contains("at com.suarez.coder.RootCause.run(RootCause.kt:9)"))
        assertTrue(res.bytesSaved > 500)
        assertTrue(res.estimatedTokensSaved > 100)
    }

    @Test
    fun truncatesLongLinesCollapsesRepeatsHandlesHeadTailAndOnEmpty() {
        val longLine = "WARN_START_" + "x".repeat(900) + "_WARN_END"
        val repeatedAndHuge =
            buildString {
                appendLine("warning: deprecated API call")
                appendLine("warning: deprecated API call")
                appendLine("warning: deprecated API call")
                appendLine(longLine)
                for (i in 1..220) {
                    if (i == 110) {
                        appendLine("e: critical middle compiler error on line 110")
                    } else {
                        appendLine("ordinary log line #$i")
                    }
                }
            }
        val res =
            RtkOutputCompressor.compress(
                raw = repeatedAndHuge,
                command = "kotlinc Foo.kt",
                exitCode = 1,
                config = RtkOutputCompressor.Config(maxLineChars = 200, maxLines = 60, headLines = 15, tailLines = 25),
            )
        assertTrue(res.output.contains("repeated 2 more times"))
        assertTrue(res.output.contains("WARN_START_"))
        assertTrue(res.output.contains("_WARN_END"))
        assertFalse(res.output.contains("x".repeat(300)))
        assertTrue(res.output.contains("omitted by RTK compressor"))
        assertTrue("Critical error in middle must be pinned", res.output.contains("e: critical middle compiler error on line 110"))

        val emptyRes = RtkOutputCompressor.compress("\u001B[0m\n   \r", exitCode = 0)
        assertEquals("exit=0 (empty output)", emptyRes.output)
    }
}
