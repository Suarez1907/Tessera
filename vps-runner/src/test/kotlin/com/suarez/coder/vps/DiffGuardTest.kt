package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class DiffGuardTest {
    @Test
    fun rejects_empty_whitespace_and_placeholder_files() {
        assertTrue(DiffGuard.isJunkContent(""))
        assertTrue(DiffGuard.isJunkContent("   \n\t  "))
        assertTrue(DiffGuard.isJunkContent("..."))
        assertTrue(DiffGuard.isJunkContent("…"))
        assertTrue(DiffGuard.isJunkContent("TODO"))
        assertTrue(DiffGuard.isJunkContent("TBD"))
        assertTrue(DiffGuard.isJunkContent("placeholder"))
        assertTrue(DiffGuard.isJunkContent("// just a comment\n# still a comment"))
    }

    @Test
    fun accepts_short_valid_kotlin_like_Hello_kt() {
        assertFalse(DiffGuard.isJunkContent("fun hi() = 1"))
        assertFalse(DiffGuard.isJunkContent("val x = 1"))
        assertFalse(DiffGuard.isJunkContent("package p\n\nfun hi() = 1\n"))
    }

    @Test
    fun inspect_flags_only_junk_paths() {
        val root = Files.createTempDirectory("diffguard").toFile()
        try {
            root.resolve("Hello.kt").writeText("fun hi() = 1\n")
            root.resolve("empty.txt").writeText("")
            root.resolve("todo.txt").writeText("TODO")
            val verdict =
                DiffGuard.inspect(
                    root,
                    listOf("Hello.kt", "empty.txt", "todo.txt"),
                )
            assertTrue(verdict.blocked)
            assertTrue(verdict.junkPaths.contains("empty.txt"))
            assertTrue(verdict.junkPaths.contains("todo.txt"))
            assertFalse(verdict.junkPaths.contains("Hello.kt"))
        } finally {
            root.deleteRecursively()
        }
    }
}
