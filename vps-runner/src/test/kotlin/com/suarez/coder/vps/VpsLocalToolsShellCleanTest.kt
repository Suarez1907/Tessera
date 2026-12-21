package com.suarez.coder.vps

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VpsLocalToolsShellCleanTest {
    @Test
    fun runRawShellUsesNonLoginBashAndAvoidsProfileNoise() {
        val workdir = File(System.getProperty("java.io.tmpdir"))
        val tools = VpsLocalTools(workdir)
        val result = tools.runRawShell("printf 'clean_ok'", timeoutSec = 10)
        assertEquals(0, result.exitCode)
        assertEquals("clean_ok", result.output.trim())
        assertFalse(
            "Output must not contain login-shell profile noise: ${result.output}",
            result.output.contains(".profile") || result.output.contains(".cargo/env"),
        )
    }
}
