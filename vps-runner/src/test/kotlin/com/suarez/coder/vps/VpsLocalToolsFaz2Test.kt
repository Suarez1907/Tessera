package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** Faz 2 (E1-E8) tool behaviour: /testbed strip, exit 126 hint, shell timeouts, fingerprint, rg, patch context. */
class VpsLocalToolsFaz2Test {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun stripsLeadingTestbedCdWhenRepoIsElsewhere() {
        assertEquals(
            "./gradlew test",
            VpsLocalTools.stripForeignTestbedPrefix("cd /testbed && ./gradlew test", "/tmp/wt-job"),
        )
        assertEquals("ls", VpsLocalTools.stripForeignTestbedPrefix("cd /testbed/app && ls", "/tmp/wt-job"))
        assertEquals("gradlew test", VpsLocalTools.stripForeignTestbedPrefix("/testbed/gradlew test", "/tmp/wt-job"))
    }

    @Test
    fun keepsTestbedCommandsWhenWorkspaceIsTestbed() {
        assertEquals(
            "cd /testbed && ./gradlew test",
            VpsLocalTools.stripForeignTestbedPrefix("cd /testbed && ./gradlew test", "/testbed"),
        )
        assertEquals(
            "cd /testbed && ls",
            VpsLocalTools.stripForeignTestbedPrefix("cd /testbed && ls", "/testbed/work"),
        )
    }

    @Test
    fun longBuildRunnersGetTenMinutesFastCommandsSixty() {
        listOf("./gradlew test", "gradle build", "cargo test", "pytest -q", "mvn verify", "go test ./...", "npm test", "npm run test", "pnpm test")
            .forEach { assertEquals(it, VpsLocalTools.MAX_SHELL_TIMEOUT_SEC, VpsLocalTools.effectiveShellTimeoutSec(it)) }
        listOf("ls -la", "cat build.gradle", "git status", "rg foo").forEach {
            assertEquals(it, VpsLocalTools.DEFAULT_SHELL_TIMEOUT_SEC, VpsLocalTools.effectiveShellTimeoutSec(it))
        }
    }

    @Test
    fun exitCode126HintIsActionable() {
        val hint = VpsLocalTools.shellExit126Hint("/tmp/wt-job")
        assertTrue(hint.contains("chmod +x"))
        assertTrue(hint.contains("/tmp/wt-job"))
    }

    @Test
    fun runShellStripsTestbedPrefixUsesDefaultTimeoutAndReports126() {
        val root = tmp.newFolder("repo")
        var seenCommand = ""
        var seenTimeout = -1
        val tools =
            VpsLocalTools(
                root,
                shellRunner = VpsLocalTools.ShellRunner { cmd, _, timeout ->
                    seenCommand = cmd
                    seenTimeout = timeout
                    VpsLocalTools.CommandResult(126, "bash: ./run.sh: Permission denied")
                },
            )
        val out = tools.runShell("cd /testbed && ./run.sh")
        assertEquals("./run.sh", seenCommand)
        assertEquals(VpsLocalTools.DEFAULT_SHELL_TIMEOUT_SEC, seenTimeout)
        assertTrue(out.output.contains("hint: exit 126"))
        assertTrue(out.output.contains("chmod +x"))
        assertTrue(out.output.contains("removed"))
    }

    @Test
    fun runShellUsesTenMinutesForGradleAndExplicitTimeoutWins() {
        val root = tmp.newFolder("repo2")
        val timeouts = mutableListOf<Int>()
        val tools =
            VpsLocalTools(
                root,
                shellRunner = VpsLocalTools.ShellRunner { _, _, timeout ->
                    timeouts += timeout
                    VpsLocalTools.CommandResult(0, "ok")
                },
            )
        tools.runShell("./gradlew test")
        tools.runShell("./gradlew test", timeoutSec = 90)
        assertEquals(listOf(VpsLocalTools.MAX_SHELL_TIMEOUT_SEC, 90), timeouts)
    }

    @Test
    fun shellFingerprintDetectsWorkspaceEditsOnlyWhenTheyHappen() {
        val root = tmp.newFolder("repo3")
        File(root, "a.txt").writeText("a")
        val gitStatus = VpsLocalTools.CommandResult(0, " M a.txt\u0000")
        var writeNext = false
        val tools =
            VpsLocalTools(
                root,
                commandRunner = VpsLocalTools.CommandRunner { _, _ -> gitStatus },
                shellRunner = VpsLocalTools.ShellRunner { _, dir, _ ->
                    if (writeNext) File(dir, "a.txt").writeText("abcd")
                    VpsLocalTools.CommandResult(0, "")
                },
            )
        tools.runShell("echo noop")
        assertFalse(tools.lastShellChangedWorkspace)
        writeNext = true
        tools.runShell("echo hi > a.txt")
        assertTrue(tools.lastShellChangedWorkspace)
    }

    @Test
    fun capCombinedOutputKeepsCompilerDiagnosticFromCutMiddle() {
        val diag = "e: file:///w/src/Foo.kt:3:4 Unresolved reference: zzzQux"
        val text = "a".repeat(20_000) + "\n" + diag + "\n" + "b".repeat(20_000) + "END"
        val capped = VpsLocalTools.capCombinedOutput(text)
        assertTrue(capped.length <= VpsLocalTools.OUTPUT_CAP)
        assertTrue(capped.contains(diag))
        assertTrue(capped.endsWith("END"))
    }

    @Test
    fun capCombinedOutputLeavesShortOutputUntouched() {
        assertEquals("short", VpsLocalTools.capCombinedOutput("short"))
    }

    @Test
    fun rgSearchFindsMatchesWithFileAndLine() {
        val root = tmp.newFolder("repo4")
        File(root, "src").mkdirs()
        File(root, "src/A.kt").writeText("val x = 1\nfun needle() = 2\n")
        val tools = VpsLocalTools(root)
        val result = tools.rgSearch("needle")
        assertTrue(result, result.contains("src/A.kt:2: fun needle() = 2"))
        assertEquals("Eşleşme bulunamadı: zzz_none", tools.rgSearch("zzz_none"))
    }

    @Test
    fun ripgrepPathReturnsSameHitsWhenAvailable() {
        assumeTrue("rg not on PATH", VpsLocalTools.RIPGREP_AVAILABLE)
        val root = tmp.newFolder("repo5")
        File(root, "lib").mkdirs()
        File(root, "lib/B.kt").writeText("one\nneedle here: x\n")
        val tools = VpsLocalTools(root)
        assertEquals("lib/B.kt:2: needle here: x", tools.rgSearchRipgrep("needle", root))
    }

    @Test
    fun ripgrepInvalidRegexFallsBackToNull() {
        assumeTrue("rg not on PATH", VpsLocalTools.RIPGREP_AVAILABLE)
        val root = tmp.newFolder("repo6")
        File(root, "C.kt").writeText("x(\n")
        val tools = VpsLocalTools(root)
        // "x(" is an invalid regex for rg: no hits and exit 2, so the caller uses the literal Kotlin fallback.
        assertEquals(null, tools.rgSearchRipgrep("x(", root))
        assertTrue(tools.rgSearch("x(").contains("C.kt:1: x("))
    }

    @Test
    fun patchFileMissWithNearbyLinesShowsRealContext() {
        val root = tmp.newFolder("repo7")
        File(root, "F.kt").writeText("fun foo() {\n    return 1\n}\n")
        val tools = VpsLocalTools(root)
        try {
            tools.patchFile("F.kt", "fun foo() {\n    return 2\n}", "fun foo() {\n    return 3\n}")
            fail("expected miss")
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            assertTrue(msg, msg.contains("bulunamadı"))
            assertTrue(msg, msg.contains("Dosyadaki en yakın bağlam"))
            assertTrue(msg, msg.contains("2:     return 1"))
        }
    }

    @Test
    fun nearbyContextIsEmptyWhenNoAnchorExists() {
        assertEquals("", VpsLocalTools(tmp.newFolder("nc")).nearbyContext("alpha\nbeta\n", "zzzzzz"))
    }

    @Test
    fun ripgrepUnderstandsAQuotedName() {
        org.junit.Assume.assumeTrue(VpsLocalTools.RIPGREP_AVAILABLE)
        val dir = kotlin.io.path.createTempDirectory("rg").toFile()
        try {
            java.io.File(dir, "a.py").writeText("price(1)\nx = a.b[0]\nx = aXb[0]\n")
            val tools = VpsLocalTools(root = dir)
            org.junit.Assert.assertEquals("a.py:1: price(1)", tools.rgSearchRipgrep("\\b${Regex.escape("price")}\\b", dir))
            org.junit.Assert.assertEquals("a.py:2: x = a.b[0]", tools.rgSearchRipgrep(Regex.escape("a.b[0]"), dir))
        } finally {
            dir.deleteRecursively()
        }
    }
}
