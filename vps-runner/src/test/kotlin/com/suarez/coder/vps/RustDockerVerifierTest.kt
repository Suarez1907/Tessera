package com.suarez.coder.vps

import com.suarez.coder.vps.rust.CommandOutcome
import com.suarez.coder.vps.rust.CommandRunner
import com.suarez.coder.vps.rust.RustDockerVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RustDockerVerifierTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun detectWorkspaceRootAndBackend() {
        val root = tmp.newFolder("repo")
        java.io.File(root, "Cargo.toml").writeText("[package]\nname=\"x\"\n")
        val v = RustDockerVerifier()
        assertTrue(v.isRustWorkspace(root))
        assertEquals(root, v.detectWorkspace(root))

        val repo2 = tmp.newFolder("repo2")
        java.io.File(repo2, "backend").mkdirs()
        java.io.File(repo2, "backend/Cargo.toml").writeText("[package]\n")
        assertTrue(v.isRustWorkspace(repo2))
        assertEquals(java.io.File(repo2, "backend"), v.detectWorkspace(repo2))
    }

    @Test
    fun dockerVerifyCommandsUseCorrectImageAndMount() {
        val v = RustDockerVerifier(image = "rust:1.92-slim-bookworm")
        val cmds = v.dockerVerifyCommands("/opt/workspaces/job-1")
        assertEquals(3, cmds.size)
        assertTrue(cmds[0].joinToString(" ").contains("cargo fmt --check"))
        assertTrue(cmds[1].joinToString(" ").contains("cargo clippy -- -D warnings"))
        assertTrue(cmds[2].joinToString(" ").contains("cargo test"))
        assertTrue(cmds[0].contains("-v"))
        assertTrue(cmds[0].contains("/opt/workspaces/job-1:/src"))
    }

    @Test
    fun fmtAndClippyStepsInstallTheirComponentBecauseSlimImageLacksThem() {
        val cmds = RustDockerVerifier(image = "rust:1.92-slim-bookworm").dockerVerifyCommands("/w")
        val fmt = cmds[0]
        val clippy = cmds[1]
        // image, then sh -c "<install>; exec <cargo>"
        assertEquals(listOf("sh", "-c"), fmt.subList(fmt.indexOf("rust:1.92-slim-bookworm") + 1, fmt.indexOf("rust:1.92-slim-bookworm") + 3))
        assertTrue(fmt.last().startsWith("rustup component add rustfmt"))
        assertTrue(fmt.last().endsWith("exec cargo fmt --check"))
        assertTrue(clippy.last().startsWith("rustup component add clippy"))
        assertTrue(clippy.last().endsWith("exec cargo clippy -- -D warnings"))
        // cargo test needs neither component and stays a plain command.
        assertEquals(listOf("cargo", "test"), cmds[2].takeLast(2))
    }

    @Test
    fun verifyRunsAllCommandsAndFailsOnFirstNonZero() {
        val root = tmp.newFolder("rust")
        java.io.File(root, "Cargo.toml").writeText("[package]\n")
        val calls = mutableListOf<List<String>>()
        val v = RustDockerVerifier(runner = CommandRunner { cmd, _ ->
            calls += cmd
            if (calls.size == 1) CommandOutcome(0, "fmt ok\n") else CommandOutcome(1, "clippy fail\n")
        })
        val res = v.verify(root)
        assertFalse(res.ok)
        assertEquals(1, res.exitCode)
        assertEquals(2, calls.size)
    }
}
