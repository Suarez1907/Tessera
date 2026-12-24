package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class VpsShellTmpDirTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun expectedTmpDir(root: File): String = File(root.canonicalFile, ".tessera/tmp").path

    @Test
    fun packagesThatAJobInstallsStayWithTheJobAndPythonFindsThem() {
        val root = tmp.newFolder("job-packages")
        val made = VpsLocalTools(root).runShell("d=\$(python3 -c 'import site; print(site.getusersitepackages())') && mkdir -p \"\$d\" && echo 'x = 7' > \"\$d/only_here.py\" && python3 -c 'import only_here; print(only_here.x, only_here.__file__)'")
        assertTrue(made.output, "7 ${expectedTmpDir(root)}/python/" in made.output)
    }

    @Test
    fun runShell_pointsTmpdirTempAndTmpAtWorktreeTmpDir() {
        val root = tmp.newFolder("job-tmpenv")
        val tools = VpsLocalTools(root)
        val expected = expectedTmpDir(root)

        val result = tools.runShell("printf '%s|%s|%s' \"\$TMPDIR\" \"\$TEMP\" \"\$TMP\"")

        assertEquals(0, result.exitCode)
        assertTrue(result.output, result.output.contains("$expected|$expected|$expected"))
        assertTrue(File(expected).isDirectory)
    }

    @Test
    fun runShell_mktempCreatesFilesInsideWorktreeTmpDir() {
        val root = tmp.newFolder("job-mktemp")
        val tools = VpsLocalTools(root)
        val expected = expectedTmpDir(root)

        val result = tools.runShell("f=\$(mktemp) && printf '%s' \"\$f\"")

        assertEquals(0, result.exitCode)
        assertTrue(result.output, result.output.contains("$expected/"))
    }

    @Test
    fun runShell_callerEnvironmentCannotRedirectTmpVariables() {
        val root = tmp.newFolder("job-tmpoverride")
        val tools = VpsLocalTools(root)
        tools.shellEnvironment = mapOf("TMPDIR" to "/var/evil", "TEMP" to "/var/evil", "TMP" to "/var/evil")
        val expected = expectedTmpDir(root)

        val result = tools.runShell("printf '%s' \"\$TMPDIR\"")

        assertEquals(0, result.exitCode)
        assertTrue(result.output, result.output.contains(expected))
        assertFalse(result.output, result.output.contains("/var/evil"))
    }

    @Test
    fun runShell_blocksSharedTmpPathsWithTmpdirHint() {
        val root = tmp.newFolder("job-tmpblock")
        val calls = AtomicInteger()
        val tools =
            VpsLocalTools(
                root = root,
                shellRunner = { _, _, _ ->
                    calls.incrementAndGet()
                    VpsLocalTools.CommandResult(0, "must not run")
                },
            )
        val blocked =
            listOf(
                "printf x > /tmp/out.txt",
                "ls /tmp",
                "mkdir -p /var/tmp/work",
            )

        blocked.forEach { command ->
            val result = tools.runShell(command)
            assertEquals(command, 126, result.exitCode)
            assertTrue(command, result.output.contains("ENGELLENDİ: Worktree dışındaki yola erişim yasak"))
            assertTrue(command, result.output.contains("\$TMPDIR"))
            assertTrue(command, result.output.contains(".tessera/tmp"))
        }
        assertEquals(0, calls.get())
    }

    @Test
    fun runShell_keepsOtherOutsideWorktreePathsWithoutTmpHint() {
        val root = tmp.newFolder("job-nohint")
        val tools = VpsLocalTools(root, shellRunner = { _, _, _ -> VpsLocalTools.CommandResult(0, "must not run") })

        val result = tools.runShell("printf bad > /opt/taktikx/pwned")

        assertEquals(126, result.exitCode)
        assertFalse(result.output, result.output.contains("\$TMPDIR"))
    }

    @Test
    fun runShell_allowsTmpdirAndWorktreeTmpReferences() {
        val root = tmp.newFolder("job-tmpallow")
        val calls = AtomicInteger()
        val tools =
            VpsLocalTools(
                root = root,
                shellRunner = { _, _, _ ->
                    calls.incrementAndGet()
                    VpsLocalTools.CommandResult(0, "ok")
                },
            )
        val allowed =
            listOf(
                "printf x > \"\$TMPDIR/out.txt\"",
                "printf x > \$TMPDIR/out.txt",
                "printf x > \${TMPDIR}/out.txt",
                "printf x > .tessera/tmp/out.txt",
            )

        allowed.forEach { command ->
            assertEquals(command, 0, tools.runShell(command).exitCode)
        }
        assertEquals(allowed.size, calls.get())
    }

    @Test
    fun worktreeTmpDirIsNeverStaged() {
        assertTrue(":(glob)**/.tessera/tmp/**" in VpsLocalTools.GIT_UNSTAGE_EXCLUDED_ARGS)
        assertTrue(VpsLocalTools.isExcludedToolOrCachePath(".tessera/tmp/out.txt"))
        assertTrue(PrHygiene.shouldExcludeFromStaging(".tessera/tmp/out.txt"))
        assertTrue(PrHygiene.shouldExcludeFromStaging("module/.tessera/tmp/out.txt"))
        assertFalse(PrHygiene.shouldExcludeFromStaging(".tessera/visual-proof/shot.png"))
        assertFalse(VpsLocalTools.isExcludedToolOrCachePath(".tessera/visual-proof/shot.png"))
    }
}
