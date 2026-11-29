package com.suarez.coder

import com.suarez.coder.evolution.SandboxPreflightGate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SandboxPreflightGateTest {

    @Test
    fun runsWhenSandboxAndPreflightEnabledByDefault() {
        val gate = SandboxPreflightGate(executionBackend = "sandbox", runner = { "BUILD SUCCESSFUL" })
        assertTrue(gate.sandboxPreflightCompile)
        assertTrue(gate.shouldRun())
    }

    @Test
    fun doesNotRunOnGithubBackend() {
        val gate = SandboxPreflightGate(executionBackend = "github", runner = { "" })
        assertFalse(gate.shouldRun())
    }

    @Test
    fun passesWhenCompileSucceeds() = runBlocking {
        val gate = SandboxPreflightGate(executionBackend = "sandbox", runner = { "BUILD SUCCESSFUL" })
        val r = gate.check()
        assertTrue(r.ran)
        assertTrue(r.ok)
        assertEquals(SandboxPreflightGate.COMMAND, "./gradlew compileDebugUnitTestKotlin --daemon")
    }

    @Test
    fun failsAndReturnsErrorLineOnCompileError() = runBlocking {
        val gate = SandboxPreflightGate(
            executionBackend = "sandbox",
            runner = { "Starting build\ne: file: app/A.kt:3:1 Unresolved reference: foo\nFAILURE: Build failed" },
        )
        val r = gate.check()
        assertTrue(r.ran)
        assertFalse(r.ok)
        assertTrue(r.message.contains("Unresolved reference: foo"))
    }
}
