package com.suarez.coder.vps

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsLocalToolsShellCleanTest {
    @Test
    fun runRawShellUsesNonLoginBashAndAvoidsProfileNoise() {
        val workdir = File(System.getProperty("java.io.tmpdir"))
        val tools = VpsLocalTools(workdir)
        val output = tools.runRawShell("printf 'clean_ok'", timeoutSec = 10)
        assertTrue("Expected exit=0 in output: $output", output.contains("exit=0"))
        assertTrue("Expected clean_ok in output: $output", output.contains("clean_ok"))
        assertFalse(
            "Output must not contain login-shell profile noise: $output",
            output.contains(".profile") || output.contains(".cargo/env"),
        )
    }
}
