package com.suarez.coder.vps.rust

import com.suarez.coder.vps.VpsLocalTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CargoGateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val worktree by lazy { tmp.root.canonicalFile }
    private val commands = ArrayList<String>()
    private var unformatted = emptyList<String>()
    private var clippy = ""
    private var tests = VpsLocalTools.CommandResult(0, "")

    @Before
    fun workspace() {
        File(worktree, "backend").mkdirs()
        File(worktree, "backend/Cargo.toml").writeText("[package]\n")
    }

    private fun check(
        vararg changed: String,
        withTests: Boolean = false,
    ): VpsLocalTools.GradleResult {
        commands.clear()
        return CargoGate(worktree, File(worktree, "backend")) { command ->
            commands += command
            when {
                "--check" in command -> VpsLocalTools.CommandResult(1, unformatted.joinToString("\n") { "${worktree.path}/$it" })
                "clippy" in command -> VpsLocalTools.CommandResult(if ("error" in clippy) 101 else 0, clippy)
                "cargo test" in command -> tests
                else -> VpsLocalTools.CommandResult(0, "")
            }
        }.check(changed.toSet(), withTests)
    }

    @Test
    fun onlyFilesOfTheChangeAreFormatted() {
        unformatted = listOf("backend/src/a.rs")
        assertEquals(0, check("backend/src/a.rs", "backend/src/b.rs").exitCode)
        assertTrue("cargo fmt --manifest-path backend/Cargo.toml" in commands)

        unformatted = listOf("backend/src/a.rs", "backend/src/old.rs")
        assertEquals("a repository that is not kept in this format", 0, check("backend/src/a.rs").exitCode)
        assertFalse("cargo fmt --manifest-path backend/Cargo.toml" in commands)
    }

    @Test
    fun aWarningCountsInWhatChanged() {
        clippy = "src/a.rs:2:9: warning: unused variable: `x`\nwarning: `demo` (lib) generated 1 warning"
        val blocked = check("backend/src/a.rs")
        assertEquals(1, blocked.exitCode)
        assertTrue(blocked.output, blocked.output.endsWith("\nbackend/src/a.rs:2:9: warning: unused variable: `x`"))
        assertEquals("it was there before", 0, check("backend/src/b.rs").exitCode)

        clippy += "\nsrc/old.rs:7:1: warning: this function has too many arguments"
        assertEquals("nobody keeps this repository free of warnings", 0, check("backend/src/a.rs").exitCode)
    }

    @Test
    fun codeThatDoesNotCompileIsNotDelivered() {
        clippy = "tests/api.rs:4:5: error[E0425]: cannot find function `f` in this scope\nerror: could not compile `demo`"
        assertEquals("the change broke a file that uses it", 1, check("backend/src/a.rs").exitCode)
    }

    @Test
    fun withoutClippyNothingIsHeldBack() {
        clippy = "error: 'cargo-clippy' is not installed for the toolchain 'stable-x86_64-unknown-linux-gnu'"
        assertEquals(0, check("backend/src/a.rs").exitCode)
        assertFalse(commands.any { it.startsWith("cargo test") })

        tests = VpsLocalTools.CommandResult(101, "test a::tests::adds ... FAILED")
        val run = check("backend/src/a.rs", withTests = true)
        assertEquals(101 to tests.output, run.exitCode to run.output)
        assertEquals("cargo test -q --no-fail-fast --manifest-path backend/Cargo.toml", commands.last())
    }
}
