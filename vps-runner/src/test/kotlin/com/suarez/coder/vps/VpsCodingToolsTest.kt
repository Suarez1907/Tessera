package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpsCodingToolsTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun tools(env: (String) -> String? = { null }): VpsLocalTools =
        VpsLocalTools(tmp.newFolder("wt"), envProvider = env)

    @Test
    fun runShell_executesNormalDevCommandInsideWorktree() {
        val root = tmp.newFolder("shell-ok")
        val tools = VpsLocalTools(root)
        val result = tools.runShell("pwd && echo tessera-shell-ok")
        assertEquals(0, result.exitCode)
        assertTrue(result.output.contains("exit=0"))
        assertTrue(result.output.contains("duration_ms="))
        assertTrue(result.output.contains("tessera-shell-ok"))
        assertTrue(result.output.contains(root.canonicalPath))
    }

    @Test
    fun runShell_enforcesTimeout() {
        val tools = tools()
        val result = tools.runShell("sleep 5", timeoutSec = 1)
        assertEquals(124, result.exitCode)
        assertTrue(result.output.contains("ZAMAN AŞIMI"))
        assertTrue(result.output.contains("duration_ms="))
    }

    @Test
    fun runShell_redactsConfiguredSecretsAndBearerTokens() {
        val secret = "ghp_supersecretvalue123456"
        val tools = tools { key -> if (key == "GITHUB_TOKEN") secret else null }
        val result = tools.runShell("printf '%s %s' '$secret' 'Bearer abcdefghijklmnop'")
        assertEquals(0, result.exitCode)
        assertFalse(result.output.contains(secret))
        assertFalse(result.output.contains("abcdefghijklmnop"))
        assertTrue(result.output.contains("***REDACTED***"))
    }

    @Test
    fun runShell_rejectsOnlyCatastrophicCommands() {
        val tools = tools()
        val blocked = listOf(
            "rm -rf /",
            "rm -rf ~",
            "sudo apt update",
            "systemctl reboot",
            "shutdown -h now",
            "reboot",
            "mkfs.ext4 /dev/sda",
            "dd if=/dev/zero of=/dev/sda",
            "git push --force origin feat/x",
            "git push -f origin feat/x",
            "git push origin main",
            "cat /etc/shadow",
            "ls /root/.ssh",
        )
        for (cmd in blocked) {
            val result = tools.runShell(cmd)
            assertEquals("expected block for: $cmd", 126, result.exitCode)
            assertTrue(result.output.contains("ENGELLENDİ"))
        }
        val allowed = tools.runShell("echo ok && git status; git diff; git log -1 || true")
        assertNotEquals(126, allowed.exitCode)
        assertFalse(allowed.output.contains("ENGELLENDİ"))
    }

    @Test
    fun capCombinedOutput_keepsHeadAndTailWithin16000() {
        val text = "A".repeat(4_000) + "M".repeat(20_000) + "Z".repeat(12_000)
        val capped = VpsLocalTools.capCombinedOutput(text)
        assertTrue(capped.length <= 16_000)
        assertTrue(capped.startsWith("A"))
        assertTrue(capped.endsWith("Z"))
        assertTrue(capped.contains("omitted"))
    }

    @Test
    fun listFiles_skipsVcsAndBuildDirsAndHonorsGlob() {
        val root = tmp.newFolder("list")
        val tools = VpsLocalTools(root)
        fun file(path: String) = File(root, path)
        file("src").mkdirs()
        file("src/App.kt").writeText("class App\n")
        file("src/Note.md").writeText("note\n")
        file("build").mkdirs()
        file("build/out.kt").writeText("nope\n")
        file(".git").mkdirs()
        file(".git/config").writeText("git\n")
        file(".gradle").mkdirs()
        file(".gradle/cache").writeText("g\n")
        file("node_modules").mkdirs()
        file("node_modules/pkg.js").writeText("js\n")
        val all = tools.listFiles()
        assertTrue(all.contains("src/App.kt"))
        assertTrue(all.contains("src/Note.md"))
        assertFalse(all.contains("build/out.kt"))
        assertFalse(all.contains(".git/config"))
        assertFalse(all.contains("node_modules/pkg.js"))
        assertFalse(all.contains(".gradle/cache"))
        val kt = tools.listFiles(glob = "*.kt")
        assertTrue(kt.contains("App.kt") || kt.contains("src/App.kt"))
        assertFalse(kt.contains("Note.md"))
    }

    @Test
    fun listFiles_rootAliasesListRepoFilesInsteadOfDosyaYok() {
        val root = tmp.newFolder("list-root-aliases")
        val tools = VpsLocalTools(root)
        File(root, "README.md").writeText("hello\n")
        File(root, "src").mkdirs()
        File(root, "src/Main.kt").writeText("fun main() {}\n")
        for (alias in listOf(".", "./", "", "  ", "./.", ".\\")) {
            val out = tools.listFiles(alias)
            assertFalse("alias '$alias' must not report empty: $out", out.startsWith("Dosya yok"))
            assertTrue("alias '$alias' lists README.md: $out", out.contains("README.md"))
            assertTrue("alias '$alias' lists src/Main.kt: $out", out.contains("src/Main.kt"))
        }
        assertEquals("src/Main.kt", tools.listFiles("./src/"))
    }

    @Test
    fun listFiles_reportsNormalizedPathWhenNothingMatches() {
        val root = tmp.newFolder("list-empty")
        val tools = VpsLocalTools(root)
        File(root, "empty").mkdirs()
        assertEquals("Dosya yok: .", tools.listFiles("."))
        assertEquals("Dosya yok: empty", tools.listFiles("./empty/"))
    }

    @Test
    fun listFiles_stillRejectsAbsolutePaths() {
        val root = tmp.newFolder("list-absolute")
        val tools = VpsLocalTools(root)
        try {
            tools.listFiles("/")
            org.junit.Assert.fail("absolute path must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("Mutlak yol"))
        }
    }

    @Test
    fun patchFile_toleratesIndentDriftAndSaysSo() {
        val root = tmp.newFolder("patch-tolerant")
        val tools = VpsLocalTools(root)
        tools.writeFile("lib.rs", "mod a {\n    pub mod league_report;\n    pub mod odds;\n}\n")
        val out =
            tools.patchFile(
                "lib.rs",
                "pub mod league_report;\npub mod odds;\n",
                "pub mod league_report;\npub mod odds;\npub mod picks;\n",
            )
        assertTrue(out, out.startsWith("patch_file OK: lib.rs"))
        assertTrue(out, out.contains("toleranslı eşleşme"))
        assertEquals(
            "mod a {\n    pub mod league_report;\n    pub mod odds;\n    pub mod picks;\n}\n",
            File(root, "lib.rs").readText(),
        )
    }

    @Test
    fun applyPatch_toleratesCrlfAndKeepsOkPrefix() {
        val root = tmp.newFolder("patch-crlf")
        val tools = VpsLocalTools(root)
        File(root, "Win.kt").writeText("fun a() = 1\r\nfun b() = 2\r\n")
        val ok = tools.applyPatch("Win.kt", listOf(VpsLocalTools.PatchHunk("fun a() = 1\nfun b() = 2\n", "fun a() = 9\nfun b() = 2\n")))
        assertTrue(ok, ok.startsWith("apply_patch OK"))
        assertTrue(ok, ok.contains("hunk#0"))
        assertEquals("fun a() = 9\r\nfun b() = 2\r\n", File(root, "Win.kt").readText())
    }

    @Test
    fun applyPatch_appliesEveryHunkOrRollsBackOnMismatch() {
        val root = tmp.newFolder("patch")
        val tools = VpsLocalTools(root)
        tools.writeFile("Demo.kt", "fun a() = 1\nfun b() = 2\n")
        val ok = tools.applyPatch(
            "Demo.kt",
            listOf(
                VpsLocalTools.PatchHunk("fun a() = 1", "fun a() = 3"),
                VpsLocalTools.PatchHunk("fun b() = 2", "fun b() = 4"),
            ),
        )
        assertTrue(ok.contains("apply_patch OK"))
        val text = File(root, "Demo.kt").readText()
        assertTrue(text.contains("fun a() = 3"))
        assertTrue(text.contains("fun b() = 4"))

        val before = text
        val rolled = tools.applyPatch(
            "Demo.kt",
            listOf(
                VpsLocalTools.PatchHunk("fun a() = 3", "fun a() = 9"),
                VpsLocalTools.PatchHunk("fun missing() = 0", "fun missing() = 1"),
            ),
        )
        assertTrue(rolled.contains("ROLLBACK"))
        assertTrue(rolled.contains("Bağlam:") || rolled.contains("eşleşmedi"))
        assertEquals(before, File(root, "Demo.kt").readText())
    }

    @Test
    fun gitInspect_statusAndShowStatStayInsideWorktree() {
        val root = tmp.newFolder("git")
        val tools = VpsLocalTools(root)
        val init = tools.runShell("git init -q && git add -A && git status --porcelain=v1 -b || git status")
        assertNotEquals(126, init.exitCode)
        File(root, "Hello.kt").writeText("fun hello() = 1\n")
        val status = tools.gitInspect("status")
        assertTrue(status.contains("exit="))
        assertTrue(status.contains("Hello.kt"))
        val stat = tools.gitInspect("show_stat")
        assertTrue(stat.contains("action=show_stat"))
        val escaped = tools.gitInspect("diff", "../etc/passwd")
        assertTrue(escaped.contains("ENGELLENDİ"))
    }

    @Test
    fun runShellAndApplyPatch_armGradleLoopGuard_mismatchDoesNot() {
        val guard = VpsWheelJobRunner.GradleLoopGuard()
        guard.recordResult(VpsLocalTools.GradleResult(1, "FAILURE"))
        assertFalse(guard.shouldRun())
        var cleared = false
        VpsWheelJobRunner.notePotentialFileMutation(
            tool = "run_shell",
            output = "exit=0 duration_ms=3\nok",
            guard = guard,
            path = "",
            clearReads = { cleared = true },
            invalidatePath = {},
        )
        assertTrue(cleared)
        // A read-only shell command leaves the workspace unchanged, so the guard stays closed.
        assertFalse(guard.shouldRun())
        // A shell command that changed the workspace fingerprint re-arms it.
        assertTrue(guard.shouldRun("", "fingerprint-after-shell-edit"))

        guard.recordResult(VpsLocalTools.GradleResult(1, "FAILURE"))
        var invalidated = false
        VpsWheelJobRunner.notePotentialFileMutation(
            tool = "apply_patch",
            output = "apply_patch ROLLBACK hunk#0: old_block eşleşmedi",
            guard = guard,
            path = "Demo.kt",
            clearReads = {},
            invalidatePath = { invalidated = true },
        )
        assertFalse(invalidated)
        assertFalse(guard.shouldRun())

        VpsWheelJobRunner.notePotentialFileMutation(
            tool = "apply_patch",
            output = "apply_patch OK: Demo.kt (2 hunk)",
            guard = guard,
            path = "Demo.kt",
            clearReads = {},
            invalidatePath = { invalidated = true },
        )
        assertTrue(invalidated)
        assertTrue(guard.shouldRun())
    }
}
