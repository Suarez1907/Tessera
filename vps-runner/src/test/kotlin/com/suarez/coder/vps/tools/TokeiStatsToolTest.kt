package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TokeiStatsToolTest {
    private lateinit var root: File
    private lateinit var outside: File

    @Before fun setUp() {
        root = Files.createTempDirectory("tokei-ws").toFile()
        File(root, "src").mkdirs()
        outside = Files.createTempDirectory("tokei-outside").toFile()
    }

    @After fun tearDown() {
        root.deleteRecursively()
        outside.deleteRecursively()
    }

    /** Records every command and answers with [respond]. No real process starts. */
    private class FakeRunner(private val respond: (List<String>) -> ProcessOutput) : ProcessRunner {
        val calls = mutableListOf<List<String>>()

        override fun run(command: List<String>, timeoutMillis: Long, maxStdoutChars: Int): ProcessOutput {
            calls += command
            return respond(command)
        }
    }

    /** Default runner: tokei is not installed, so the built-in counter has to run. */
    private val missingTokei = FakeRunner { throw IOException("Cannot run program \"tokei\"") }

    private fun tool(
        flag: String? = "1",
        runner: ProcessRunner = missingTokei,
        maxLanguages: Int = TokeiStatsTool.DEFAULT_MAX_LANGUAGES,
    ) = TokeiStatsTool(
        workspaceRoot = root,
        processRunner = runner,
        envProvider = { if (it == TokeiStatsTool.FLAG) flag else null },
        maxLanguages = maxLanguages,
    )

    private fun write(relative: String, content: String) {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }

    @Test fun flagOff_returnsDisabledWithoutRunningAnything() {
        write("src/Main.kt", "fun main() {}\n")
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        for (f in listOf(null, "", "0", "false", "off")) {
            val s = tool(flag = f, runner = runner).stats()
            assertFalse(f.toString(), s.ok)
            assertEquals(f.toString(), TokeiStatsTool.ENGINE_NONE, s.engine)
            assertEquals(f.toString(), TokeiStatsTool.REASON_DISABLED, s.fallbackReason)
            assertTrue(s.languages.isEmpty())
            assertEquals(0, s.totalFiles)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun envProviderThrowing_failsOpenAsDisabled() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        val s =
            TokeiStatsTool(
                workspaceRoot = root,
                processRunner = runner,
                envProvider = { throw IllegalStateException("env unavailable") },
            ).stats()
        assertFalse(s.ok)
        assertEquals(TokeiStatsTool.REASON_DISABLED, s.fallbackReason)
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun pathTraversalRejected() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        for (p in listOf("..", "../x", "src/../../x", "src\\..\\..\\x")) {
            val s = tool(runner = runner).stats(p)
            assertFalse(p, s.ok)
            assertEquals(p, TokeiStatsTool.REASON_PATH_TRAVERSAL, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun absolutePathOutsideWorkspaceRejected() {
        write("src/Main.kt", "fun main() {}\n")
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        for (p in listOf(outside.absolutePath, "/etc")) {
            val s = tool(runner = runner).stats(p)
            assertFalse(p, s.ok)
            assertEquals(p, TokeiStatsTool.REASON_OUTSIDE_WORKSPACE, s.fallbackReason)
        }
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun symlinkPointingOutsideWorkspaceRejected() {
        Files.createSymbolicLink(File(root, "escape").toPath(), outside.toPath())
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        val s = tool(runner = runner).stats("escape")
        assertFalse(s.ok)
        assertEquals(TokeiStatsTool.REASON_OUTSIDE_WORKSPACE, s.fallbackReason)
        assertTrue(runner.calls.isEmpty())
    }

    @Test fun missingTargetReportsNotFound() {
        val s = tool().stats("does-not-exist")
        assertFalse(s.ok)
        assertEquals(TokeiStatsTool.REASON_NOT_FOUND, s.fallbackReason)
    }

    @Test fun tokeiJsonIsParsedSortedAndCapped() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        val s = tool(runner = runner, maxLanguages = 2).stats()

        assertEquals(listOf(listOf("tokei", "-o", "json", root.canonicalPath)), runner.calls)
        assertTrue(s.ok)
        assertEquals(TokeiStatsTool.ENGINE_TOKEI, s.engine)
        assertNull(s.fallbackReason)
        assertEquals(
            listOf(
                TokeiStatsTool.LanguageStat("Rust", files = 1, codeLines = 300, commentLines = 2, blankLines = 4),
                TokeiStatsTool.LanguageStat("Kotlin", files = 2, codeLines = 200, commentLines = 5, blankLines = 10),
            ),
            s.languages,
        )
        assertTrue(s.truncated)
    }

    @Test fun tokeiTotalsCoverEveryLanguageAndIgnoreTotalKey() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = TOKEI_REPORT) }
        val s = tool(runner = runner).stats()

        assertFalse(s.truncated)
        assertEquals(3, s.languages.size)
        // The Total entry in the report repeats the sums. Counting it would double these numbers.
        assertEquals(4, s.totalFiles)
        assertEquals(550, s.totalCodeLines)
        assertEquals(7, s.totalCommentLines)
        assertEquals(17, s.totalBlankLines)
        assertFalse(s.languages.any { it.language == "Total" })
    }

    @Test fun tokeiTiesAreSortedByLanguageName() {
        val tied = """{"Zig":{"code":5,"comments":0,"blanks":0,"reports":[{}]},"Ada":{"code":5,"comments":0,"blanks":0,"reports":[{}]}}"""
        val s = tool(runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = tied) }).stats()
        assertEquals(listOf("Ada", "Zig"), s.languages.map { it.language })
    }

    @Test fun tokeiNonZeroExitFallsBackToBuiltin() {
        write("src/Main.kt", "fun main() {}\n")
        val runner = FakeRunner { ProcessOutput(exitCode = 2, stdout = "") }
        val s = tool(runner = runner).stats()
        assertTrue(s.ok)
        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals("tokei_exit_2", s.fallbackReason)
        assertEquals(1, runner.calls.size)
    }

    @Test fun tokeiTimeoutFallsBackToBuiltin() {
        val runner = FakeRunner { ProcessOutput(exitCode = -1, stdout = "", timedOut = true) }
        val s = tool(runner = runner).stats()
        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals("tokei_timeout", s.fallbackReason)
    }

    @Test fun malformedTokeiOutputFallsBackToBuiltin() {
        val runner = FakeRunner { ProcessOutput(exitCode = 0, stdout = "[1,2,3]") }
        val s = tool(runner = runner).stats()
        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals(TokeiStatsTool.REASON_MALFORMED_JSON, s.fallbackReason)
    }

    @Test fun runnerThrowingUnexpectedExceptionFallsBackToBuiltin() {
        val runner = FakeRunner { throw IllegalStateException("boom") }
        val s = tool(runner = runner).stats()
        assertTrue(s.ok)
        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals(TokeiStatsTool.REASON_CLI_UNAVAILABLE, s.fallbackReason)
    }

    @Test fun builtinCountsSupportedExtensionsAndSkipsExcludedDirs() {
        write("src/Main.kt", "// header\n\nfun main() {\n    println(1)\n}\n")
        write("src/notes.txt", "ignored entirely\n")
        write("README.md", "# Title\n\nText\n")
        write("scripts/util.py", "# note\nx = 1\n\n")
        write("config/app.yaml", "# c\nkey: v\n")
        write("build/Generated.kt", "val x = 1\n")
        write("node_modules/pkg/index.js", "module.exports = 1\n")
        write("target/lib.rs", "fn main() {}\n")
        write(".git/hooks/pre.py", "print(1)\n")

        val s = tool().stats()

        assertTrue(s.ok)
        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals(TokeiStatsTool.REASON_CLI_UNAVAILABLE, s.fallbackReason)
        assertEquals(
            listOf(
                TokeiStatsTool.LanguageStat("Kotlin", files = 1, codeLines = 3, commentLines = 1, blankLines = 1),
                TokeiStatsTool.LanguageStat("Markdown", files = 1, codeLines = 2, commentLines = 0, blankLines = 1),
                TokeiStatsTool.LanguageStat("Python", files = 1, codeLines = 1, commentLines = 1, blankLines = 1),
                TokeiStatsTool.LanguageStat("YAML", files = 1, codeLines = 1, commentLines = 1, blankLines = 0),
            ),
            s.languages,
        )
        assertEquals(4, s.totalFiles)
        assertEquals(7, s.totalCodeLines)
        assertEquals(3, s.totalCommentLines)
        assertEquals(3, s.totalBlankLines)
        assertFalse(s.truncated)
    }

    @Test fun builtinCapsLanguagesAndReportsTruncation() {
        write("src/Main.kt", "fun main() {}\n")
        write("README.md", "# Title\n\nText\n")
        write("scripts/util.py", "x = 1\n")
        val s = tool(maxLanguages = 2).stats()
        // Markdown has 2 code lines. Kotlin and Python both have 1, so the name decides and Kotlin comes first.
        assertEquals(listOf("Markdown", "Kotlin"), s.languages.map { it.language })
        assertTrue(s.truncated)
        assertEquals(3, s.totalFiles)
    }

    @Test fun builtinDoesNotFollowSymlinksIntoOutsideFiles() {
        val secret = File(outside, "secret.kt")
        secret.writeText("val secret = 1\nval more = 2\n")
        write("src/Main.kt", "fun main() {}\n")
        Files.createSymbolicLink(File(root, "src/link.kt").toPath(), secret.toPath())

        val s = tool().stats()

        assertEquals(TokeiStatsTool.ENGINE_BUILTIN, s.engine)
        assertEquals(1, s.languages.single { it.language == "Kotlin" }.files)
        assertEquals(1, s.totalFiles)
    }

    @Test fun builtinScopesToTargetSubpath() {
        write("src/Main.kt", "fun main() {}\n")
        write("other/Lib.kt", "fun lib() {}\nfun more() {}\n")
        val s = tool().stats("src")
        assertEquals(1, s.totalFiles)
        assertEquals(1, s.totalCodeLines)
    }

    @Test fun builtinReadsUtf8WithoutCrashingOnBadBytes() {
        File(root, "src/Bad.md").writeBytes(byteArrayOf(0x41, 0xFF.toByte(), 0x0A, 0x42, 0x0A))
        val s = tool().stats()
        assertTrue(s.ok)
        assertEquals(2, s.languages.single { it.language == "Markdown" }.codeLines)
    }

    private companion object {
        /** Trimmed `tokei -o json` shape: per-language objects with `reports`, plus a `Total` entry that repeats the sums. */
        val TOKEI_REPORT = """
            {
              "Kotlin": {"blanks": 10, "code": 200, "comments": 5, "reports": [{"name": "a.kt"}, {"name": "b.kt"}]},
              "Rust": {"blanks": 4, "code": 300, "comments": 2, "reports": [{"name": "lib.rs"}]},
              "Markdown": {"blanks": 3, "code": 50, "comments": 0, "reports": [{"name": "README.md"}]},
              "Total": {"blanks": 17, "code": 550, "comments": 7, "reports": [{"name": "a.kt"}, {"name": "b.kt"}, {"name": "lib.rs"}, {"name": "README.md"}]}
            }
        """.trimIndent()
    }
}
