package com.suarez.coder.vps.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OsWorktreeSandboxTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val rawCommand = listOf("bash", "-lc", "printf sandbox")

    @Test
    fun `environment flag accepts supported values case insensitively`() {
        for (value in listOf("1", "true", "TRUE", "yes", "YeS", " true ")) {
            assertTrue(value, OsWorktreeSandbox.isEnabledFromEnv(mapOf("TESSERA_OS_SANDBOX" to value)))
        }
    }

    @Test
    fun `environment flag defaults to false and rejects other values`() {
        assertFalse(OsWorktreeSandbox.isEnabledFromEnv(emptyMap()))
        for (value in listOf("", "0", "false", "no", "on", "enabled")) {
            assertFalse(value, OsWorktreeSandbox.isEnabledFromEnv(mapOf("TESSERA_OS_SANDBOX" to value)))
        }
    }

    @Test
    fun `backend detection prefers bwrap`() {
        val lookups = mutableListOf<String>()
        val backend =
            OsWorktreeSandbox.detectBackend { binary ->
                lookups += binary
                "/usr/bin/$binary"
            }

        assertEquals(SandboxBackend.BWRAP, backend)
        assertEquals(listOf("bwrap"), lookups)
    }

    @Test
    fun `backend detection falls back to unshare`() {
        val backend = OsWorktreeSandbox.detectBackend { binary -> if (binary == "unshare") "/usr/bin/unshare" else null }
        assertEquals(SandboxBackend.UNSHARE, backend)
    }

    @Test
    fun `backend detection uses process fallback when binaries are unavailable`() {
        assertEquals(SandboxBackend.PROCESS_FALLBACK, OsWorktreeSandbox.detectBackend { null })
    }

    @Test
    fun `disabled sandbox passes command through without backend lookup`() {
        val config = OsSandboxConfig(enabled = false, worktreeDir = temporaryFolder.root)
        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config) { error("lookup must not run") }

        assertEquals(SandboxBackend.PROCESS_FALLBACK, result.backend)
        assertEquals(rawCommand, result.command)
        assertEquals("sandbox_disabled", result.fallbackReason)
    }

    @Test
    fun `empty command passes through even when sandbox is enabled`() {
        val config = OsSandboxConfig(enabled = true, worktreeDir = temporaryFolder.root)
        val result = OsWorktreeSandbox.wrapCommand(emptyList(), config, SandboxBackend.BWRAP)

        assertEquals(SandboxedCommand(SandboxBackend.PROCESS_FALLBACK, emptyList(), "sandbox_disabled"), result)
    }

    @Test
    fun `bwrap assembles read only binds worktree caches and pid isolation`() {
        val worktree = temporaryFolder.newFolder("worktree")
        val gradleCache = temporaryFolder.newFolder("gradle")
        val cargoCache = temporaryFolder.newFolder("cargo")
        val missingCache = File(temporaryFolder.root, "missing")
        val config =
            OsSandboxConfig(
                enabled = true,
                worktreeDir = worktree,
                writableCacheDirs = listOf(gradleCache, missingCache, cargoCache),
            )

        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config, SandboxBackend.BWRAP)
        val worktreePath = worktree.canonicalPath

        assertEquals(SandboxBackend.BWRAP, result.backend)
        assertNull(result.fallbackReason)
        assertEquals(
            listOf(
                "bwrap",
                "--ro-bind",
                "/usr",
                "/usr",
                "--ro-bind-try",
                "/bin",
                "/bin",
                "--ro-bind-try",
                "/lib",
                "/lib",
                "--ro-bind-try",
                "/lib64",
                "/lib64",
                "--ro-bind-try",
                "/etc",
                "/etc",
                "--proc",
                "/proc",
                "--dev",
                "/dev",
                "--tmpfs",
                "/tmp",
                "--bind",
                worktreePath,
                worktreePath,
                "--bind",
                gradleCache.canonicalPath,
                gradleCache.canonicalPath,
                "--bind",
                cargoCache.canonicalPath,
                cargoCache.canonicalPath,
                "--chdir",
                worktreePath,
                "--die-with-parent",
                "--unshare-pid",
                "--",
            ) + rawCommand,
            result.command,
        )
        assertFalse(result.command.contains("--unshare-net"))
        assertFalse(result.command.contains(missingCache.path))
    }

    @Test
    fun `bwrap network and pid toggles can be disabled`() {
        val config =
            OsSandboxConfig(
                enabled = true,
                worktreeDir = temporaryFolder.root,
                allowNetwork = false,
                unsharePid = false,
            )

        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config, SandboxBackend.BWRAP)

        assertFalse(result.command.contains("--unshare-pid"))
        assertTrue(result.command.contains("--unshare-net"))
        assertEquals(rawCommand, result.command.takeLast(rawCommand.size))
        assertEquals("--", result.command[result.command.size - rawCommand.size - 1])
    }

    @Test
    fun `unshare assembles mount user pid and network namespaces`() {
        val config =
            OsSandboxConfig(
                enabled = true,
                worktreeDir = temporaryFolder.root,
                allowNetwork = false,
            )

        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config, SandboxBackend.UNSHARE)

        assertEquals(SandboxBackend.UNSHARE, result.backend)
        assertNull(result.fallbackReason)
        assertEquals(
            listOf("unshare", "--mount", "--map-root-user", "--pid", "--fork", "--net", "--") + rawCommand,
            result.command,
        )
    }

    @Test
    fun `unshare omits optional namespaces when network is allowed and pid is disabled`() {
        val config =
            OsSandboxConfig(
                enabled = true,
                worktreeDir = temporaryFolder.root,
                unsharePid = false,
            )

        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config, SandboxBackend.UNSHARE)

        assertEquals(listOf("unshare", "--mount", "--map-root-user", "--") + rawCommand, result.command)
    }

    @Test
    fun `process fallback preserves command and explains missing binary`() {
        val config = OsSandboxConfig(enabled = true, worktreeDir = temporaryFolder.root)
        val result = OsWorktreeSandbox.wrapCommand(rawCommand, config, SandboxBackend.PROCESS_FALLBACK)

        assertEquals(SandboxBackend.PROCESS_FALLBACK, result.backend)
        assertEquals(rawCommand, result.command)
        assertEquals("os_sandbox_binary_unavailable", result.fallbackReason)
    }

    @Test
    fun `wrap command detects backend when override is absent`() {
        val config = OsSandboxConfig(enabled = true, worktreeDir = temporaryFolder.root)
        val result =
            OsWorktreeSandbox.wrapCommand(rawCommand, config) { binary ->
                if (binary == "unshare") "/usr/bin/unshare" else null
            }

        assertEquals(SandboxBackend.UNSHARE, result.backend)
        assertEquals("unshare", result.command.first())
    }
}
