package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class WorktreeShellAllowlistTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun tools(
        root: File,
        calls: AtomicInteger,
    ) = VpsLocalTools(
        root = root,
        shellRunner = { _, _, _ ->
            calls.incrementAndGet()
            VpsLocalTools.CommandResult(0, "ok")
        },
    )

    @Test
    fun devNullRedirectionsAndWorktreeVariablesAreAllowed() {
        val root = tmp.newFolder("safe-shell")
        val calls = AtomicInteger()
        val tools = tools(root, calls)
        val commands =
            listOf(
                "./gradlew test >/dev/null",
                "./gradlew test 2>/dev/null",
                "./gradlew test &>/dev/null",
                "printf ok > /dev/null",
                "printf '%s' \"$(pwd)\"",
                "printf ok > \"\$PWD/artifacts/result.txt\"",
                "cd \"$(pwd)\" && git status --short",
            )

        commands.forEach { command -> assertEquals(command, 0, tools.runShell(command).exitCode) }
        assertEquals(commands.size, calls.get())
    }

    @Test
    fun leadingEnvironmentAssignmentsMayPointAtTemporaryOrWorktreeHome() {
        val root = tmp.newFolder("env-shell")
        val calls = AtomicInteger()
        val tools = tools(root, calls)
        val commands =
            listOf(
                "HOME=/tmp/tessera-home git status --short",
                "HOME=\"\$PWD/.home\" ./gradlew test",
                "HOME=/tmp/tessera-home XDG_CACHE_HOME=/tmp/tessera-cache git diff --check",
            )

        commands.forEach { command -> assertEquals(command, 0, tools.runShell(command).exitCode) }
        assertEquals(commands.size, calls.get())
    }

    @Test
    fun dockerBindMountsAreAllowedOnlyWhenHostSideIsInsideWorktree() {
        val root = tmp.newFolder("docker-shell")
        val calls = AtomicInteger()
        val tools = tools(root, calls)
        val allowed =
            listOf(
                "docker run --rm -v \"$(pwd):/workspace\" image:test",
                "docker run --rm -v \"\$WORKTREE:/work\" image:test",
                "docker run --rm --volume \"\$PWD:/work\" image:test",
                "docker run --rm --volume=\"\$PWD/src:/src\" image:test",
                "docker run --rm -v ./:/workspace image:test",
                "docker run --rm -v ${root.absolutePath}:/workspace image:test",
            )
        allowed.forEach { command -> assertEquals(command, 0, tools.runShell(command).exitCode) }
        assertEquals(allowed.size, calls.get())

        val blocked =
            listOf(
                "docker run --rm -v /etc:/workspace image:test",
                "docker run --rm --volume /tmp:/work image:test",
                "docker run --rm -v ../outside:/work image:test",
                "docker run --rm -v ~/:/work image:test",
            )
        blocked.forEach { command ->
            val result = tools.runShell(command)
            assertEquals(command, 126, result.exitCode)
        }
        assertEquals(allowed.size, calls.get())
    }

    @Test
    fun existingHostEscapeAndGitProtectionsRemainIntact() {
        val root = tmp.newFolder("strict-shell")
        val outside = File(root.parentFile, "outside").apply { mkdirs() }
        val calls = AtomicInteger()
        val tools = tools(root, calls)
        val blocked =
            listOf(
                "printf bad > /tmp/pwned",
                "rm /dev/null",
                "cd /tmp && git status",
                "cat ${outside.absolutePath}/secret.txt",
                "git worktree add ${outside.absolutePath}/child feat/other",
                "HOME=/tmp/tessera-home git config --global user.name attacker",
            )

        blocked.forEach { command -> assertEquals(command, 126, tools.runShell(command).exitCode) }
        assertEquals(0, calls.get())
        assertNotNull(VpsLocalTools.shellBlockReason("git config --global user.name attacker"))
        // Seen in a job: `pkill -f gradle` also ends the builds of every other job on the machine.
        for (command in listOf("pkill -f gradle; sleep 2; ./gradlew test", "cd app && killall java", "./gradlew --stop", "/usr/bin/pkill java", "python3 -m pip install --break-system-packages torch 2>&1 | tail", "cd x && PIP_BREAK_SYSTEM_PACKAGES=1 /usr/bin/pip3 install -q a b")) {
            assertNotNull(command, VpsLocalTools.shellBlockReason(command))
        }
        for (command in listOf("kill 4711", "rg -n pkill scripts", "echo killall", "./gradlew test --tests '*StopTest'", "pip install --user --break-system-packages torch", "pip install --break-system-packages --target=\$TOOLBOX/x y", "\$TMPDIR/venv/bin/pip install torch")) {
            assertNull(command, VpsLocalTools.shellBlockReason(command))
        }
        assertNull(VpsLocalTools.shellBlockReason("git config --local user.name Tessera"))
    }
}
