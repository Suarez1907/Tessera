package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ToolchainsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun toolsInTheHomeFolderComeAfterThoseOnThePath() {
        val home = tmp.newFolder("home")
        val cargo = File(home, ".cargo/bin").apply { mkdirs() }
        val deno = File(home, ".deno/bin").apply { mkdirs() }
        val rustup = File(home, ".rustup").apply { mkdirs() }

        val found = Toolchains.environment("/usr/bin:${deno.path}:/bin", home) { null }
        assertTrue(found.toString(), found.getValue("PATH").startsWith("/usr/bin:${deno.path}:/bin:${cargo.path}"))
        assertEquals(File(home, ".cargo").path, found["CARGO_HOME"])
        assertEquals(rustup.path, found["RUSTUP_HOME"])

        assertFalse("a folder of the machine's owner stays", "CARGO_HOME" in Toolchains.environment("/bin", home) { "/elsewhere" })
        assertEquals("no Rust here", setOf("PATH"), Toolchains.environment("/bin", tmp.newFolder("empty")) { null }.keys)
    }

    @Test
    fun theCommandsOfAJobFindThem() {
        val folder = tmp.newFolder("programs")
        val tools = VpsLocalTools(root = tmp.newFolder("wt").canonicalFile, envProvider = { if (it == "PATH") "${folder.path}:/usr/bin:/bin" else null })
        assertFalse(tools.hasTool("only-here"))
        val source = tmp.newFile("source.txt").apply { writeText("#!/bin/sh\necho found\n") }
        check(ProcessBuilder("sh", "-c", "cp '${source.path}' '${folder.path}/only-here' && chmod +x '${folder.path}/only-here'").start().waitFor() == 0)
        assertTrue(tools.hasTool("only-here"))
        assertTrue(tools.runRawShell("only-here").output.contains("found"))
        assertEquals("found", tools.runCommandInFull(listOf("env", "only-here")).output.trim())
    }
}
