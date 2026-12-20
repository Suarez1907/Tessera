package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchitectRepoContextTest {
    private fun numberedFile(count: Int, width: Int = 0): List<String> =
        (1..count).map { n -> "line $n" + if (width > 0) "a".repeat(width) else "" }

    @Test
    fun diffIsCappedAtTwelveThousandChars() {
        val out = ArchitectRepoContext.build(
            diff = "x".repeat(20_000),
            errorText = "",
            readFile = { null },
        )
        assertEquals(ArchitectRepoContext.MAX_DIFF_CHARS, out.count { it == 'x' })
        assertTrue(out.startsWith(ArchitectRepoContext.DIFF_HEADER))
    }

    @Test
    fun errorLocationGetsThirtyLineWindowAroundIt() {
        val lines = numberedFile(100)
        val out = ArchitectRepoContext.build(
            diff = "",
            errorText = "e: /w/Foo.kt:50:3 boom",
            readFile = { path -> if (path == "/w/Foo.kt") lines else null },
        )
        assertTrue(out.contains("--- /w/Foo.kt:50 (satır 35-64)"))
        assertTrue(out.contains(">   50 | line 50\n"))
        assertTrue(out.contains("    35 | line 35\n"))
        assertTrue(out.contains("    64 | line 64\n"))
        assertFalse(out.contains("| line 34\n"))
        assertFalse(out.contains("| line 65\n"))
    }

    @Test
    fun fileUriPrefixIsStrippedBeforeReading() {
        val requested = mutableListOf<String>()
        ArchitectRepoContext.build(
            diff = "",
            errorText = "e: file:///w/src/Foo.kt:5:1 boom",
            readFile = { path ->
                requested += path
                null
            },
        )
        assertEquals(listOf("/w/src/Foo.kt"), requested)
    }

    @Test
    fun linesThatAreNotFailuresDoNotAddSourceWindows() {
        val out = ArchitectRepoContext.build(
            diff = "",
            errorText = "warning noted at /w/Foo.kt:50 for later",
            readFile = { numberedFile(100) },
        )
        assertFalse(out.contains(ArchitectRepoContext.SOURCE_HEADER))
    }

    @Test
    fun unreadableFileIsSkipped() {
        val out = ArchitectRepoContext.build(
            diff = "",
            errorText = "e: /w/Missing.kt:5:1 boom",
            readFile = { null },
        )
        assertFalse(out.contains(ArchitectRepoContext.SOURCE_HEADER))
    }

    @Test
    fun sourceWindowsStayWithinTwelveThousandChars() {
        val lines = numberedFile(1_000, width = 200)
        val errors = (100..900 step 50).joinToString("\n") { "e: /w/Big.kt:$it:1 boom" }
        val out = ArchitectRepoContext.build(
            diff = "",
            errorText = errors,
            readFile = { path -> if (path == "/w/Big.kt") lines else null },
        )
        val source = out.substringAfter(ArchitectRepoContext.SOURCE_HEADER + "\n")
        assertTrue(source.length <= ArchitectRepoContext.MAX_SOURCE_CHARS)
        assertTrue(source.length > 10_000)
    }

    @Test
    fun sameFileIsReadOnce() {
        var reads = 0
        ArchitectRepoContext.build(
            diff = "",
            errorText = "e: /w/Foo.kt:10:1 a\ne: /w/Foo.kt:200:1 b",
            readFile = {
                reads++
                numberedFile(300)
            },
        )
        assertEquals(1, reads)
    }

    @Test
    fun testPathsAreTakenFromPromptWhenTheyAreTests() {
        val prompt = "Fix core/src/test/kotlin/x/FooTest.kt and touch app/src/main/Bar.kt; " +
            "also vps-runner/src/test/java/BazSpec.kt. Ignore src/main/Foo.kt"
        assertEquals(
            listOf("core/src/test/kotlin/x/FooTest.kt", "vps-runner/src/test/java/BazSpec.kt"),
            ArchitectRepoContext.testPathsFromPrompt(prompt),
        )
    }

    @Test
    fun buildListsTestPathsSection() {
        val out = ArchitectRepoContext.build(
            diff = "",
            errorText = "",
            readFile = { null },
            testPaths = listOf("core/src/test/kotlin/FooTest.kt"),
        )
        assertEquals(
            "${ArchitectRepoContext.TESTS_HEADER}\n- core/src/test/kotlin/FooTest.kt",
            out,
        )
    }

    @Test
    fun emptyInputsGiveEmptyContext() {
        assertEquals("", ArchitectRepoContext.build(diff = "  ", errorText = "", readFile = { null }))
    }
}
