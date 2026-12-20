package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoContextPrefetcherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun write(
        rel: String,
        content: String,
    ): File {
        val file = File(tmp.root, rel)
        file.parentFile.mkdirs()
        file.writeText(content)
        return file
    }

    private fun writeBytes(
        rel: String,
        bytes: ByteArray,
    ): File {
        val file = File(tmp.root, rel)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    // ------------------------------------------------------------- explicit paths

    @Test
    fun `resolves explicit relative path under repo root`() {
        write("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt", "class Foo\n")
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "Please inspect vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt and fix it.",
            )
        assertEquals(1, result.files.size)
        val file = result.files.first()
        assertEquals("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt", file.relativePath)
        assertEquals("kt", file.language)
        assertEquals(PrefetchReason.EXPLICIT_PATH, file.reason)
        assertTrue(file.snippet.contains("class Foo"))
        assertTrue(result.renderedBlock.startsWith("<auto_prefetched_context>"))
        assertTrue(result.renderedBlock.trim().endsWith("</auto_prefetched_context>"))
        assertEquals(result.renderedBlock.length, result.totalChars)
    }

    @Test
    fun `resolves rust path with slash separators`() {
        write("backend/src/main.rs", "fn main() {}\n")
        val result = AutoContextPrefetcher.prefetch(tmp.root, "See backend/src/main.rs for entrypoint.")
        assertEquals(1, result.files.size)
        assertEquals("backend/src/main.rs", result.files.first().relativePath)
        assertEquals("rs", result.files.first().language)
    }

    @Test
    fun `rejects path traversal outside repo root`() {
        write("inside.kt", "class Inside\n")
        val outside = File(tmp.root.parentFile, "outside-secret.kt")
        outside.writeText("class Outside\n")
        try {
            val result = AutoContextPrefetcher.prefetch(tmp.root, "Read ../outside-secret.kt now")
            assertTrue(result.files.isEmpty())
            assertFalse(result.renderedBlock.contains("Outside"))
        } finally {
            outside.delete()
        }
    }

    @Test
    fun `skips git build target and node_modules directories`() {
        write(".git/config.kt", "class GitConfig\n")
        write("build/generated.kt", "class Generated\n")
        write("target/out.kt", "class Out\n")
        write("node_modules/pkg/index.kt", "class Pkg\n")
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "Check .git/config.kt build/generated.kt target/out.kt node_modules/pkg/index.kt",
            )
        assertTrue(result.files.isEmpty())
    }

    @Test
    fun `skips sensitive and binary files`() {
        write(".env", "SECRET=1\n")
        write("certs/server.pem", "-----BEGIN-----\n")
        write("app/keystore.keystore", "binary-ish\n")
        writeBytes("assets/logo.kt", byteArrayOf(0x00, 0x01, 0x02, 0x1E))
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "Look at .env certs/server.pem app/keystore.keystore assets/logo.kt",
            )
        assertTrue(result.files.isEmpty())
    }

    @Test
    fun `skips missing explicit paths`() {
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Open does/not/exist.kt please")
        assertTrue(result.files.isEmpty())
        assertEquals("", result.renderedBlock)
        assertEquals(0, result.totalChars)
    }

    // ------------------------------------------------------------- symbol matching

    @Test
    fun `resolves symbol to matching source file name`() {
        write("vps-runner/src/main/kotlin/com/suarez/coder/vps/ToolLatencySummary.kt", "data class ToolLatencySummary(val p99: Long)\n")
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Tune ToolLatencySummary reporting")
        assertEquals(1, result.files.size)
        val file = result.files.first()
        assertEquals(PrefetchReason.SYMBOL_MATCH, file.reason)
        assertEquals("vps-runner/src/main/kotlin/com/suarez/coder/vps/ToolLatencySummary.kt", file.relativePath)
        assertTrue(file.snippet.contains("ToolLatencySummary"))
    }

    @Test
    fun `resolves symbol via definition scan when file name differs`() {
        write("src/PreCriticStaticGuard.kt", "class PreCriticStaticGuard {\n    fun check() = Unit\n}\n")
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Harden PreCriticStaticGuard rules")
        assertEquals(1, result.files.size)
        assertEquals("src/PreCriticStaticGuard.kt", result.files.first().relativePath)
    }

    @Test
    fun `explicit path wins over symbol match for same file`() {
        write("src/Alpha.kt", "class Alpha\n")
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Fix src/Alpha.kt because Alpha is broken")
        assertEquals(1, result.files.size)
        assertEquals(PrefetchReason.EXPLICIT_PATH, result.files.first().reason)
    }

    @Test
    fun `explicit file and named functions use bounded definition windows with original line numbers`() {
        val lines = (1..300).map {
            when (it) {
                120 -> "fun firstAction() = Unit"
                240 -> "fun secondAction() = Unit"
                else -> "line $it"
            }
        }
        write("src/Actions.kt", lines.joinToString("\n"))
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Fix src/Actions.kt `firstAction()` and secondAction()")
        val file = result.files.single()
        assertEquals(81, file.includedLines)
        assertTrue(file.snippet.contains("120| fun firstAction()"))
        assertTrue(file.snippet.contains("240| fun secondAction()"))
        assertTrue(file.snippet.contains("119| line 119"))
        assertTrue(file.snippet.contains("241| line 241"))
        assertFalse(file.snippet.contains("  1| line 1\n"))
        assertTrue(file.truncated)
    }

    @Test
    fun `symbol window is clamped near file boundary and honors line cap`() {
        write("src/Other.kt", (1..100).joinToString("\n") { if (it == 98) "class EndMarker" else "line $it" })
        val file = AutoContextPrefetcher.prefetch(
            tmp.root, "Inspect EndMarker", PrefetchConfig(maxLinesPerFile = 10),
        ).files.single()
        assertEquals(10, file.includedLines)
        assertTrue(file.snippet.contains("98| class EndMarker"))
        assertTrue(file.snippet.contains("100| line 100"))
        assertFalse(file.snippet.contains("1| line 1\n"))
    }

    @Test
    fun `bare camel case resolves the definition rather than a namesake file`() {
        write("src/loadWidget.kt", "// unrelated")
        write("src/Actions.kt", (1..180).joinToString("\n") { if (it == 120) "fun loadWidget() = Unit" else "line $it" })
        val file = AutoContextPrefetcher.prefetch(tmp.root, "Fix loadWidget").files.single()
        assertEquals("src/Actions.kt", file.relativePath)
        assertTrue(file.snippet.contains("120| fun loadWidget()"))
        assertFalse(file.snippet.contains("  1| line 1\n"))
    }

    @Test
    fun `character budget retains a definition even with long surrounding lines`() {
        write("src/Large.kt", (1..200).joinToString("\n") { if (it == 100) "class Large" else "x".repeat(200) })
        val result = AutoContextPrefetcher.prefetch(tmp.root, "Large", PrefetchConfig(maxTotalChars = 600))
        assertTrue(result.totalChars <= 600)
        assertTrue(result.renderedBlock.contains("100| class Large"))
        assertTrue(result.files.single().includedLines < 81)
    }

    @Test
    fun `ignores stop words and non pascal case tokens`() {
        val result = AutoContextPrefetcher.prefetch(tmp.root, "TODO FIXME The Given JSON API fooBar baz")
        assertTrue(result.files.isEmpty())
    }

    // ------------------------------------------------------------- budget bounds

    @Test
    fun `bounds number of files by maxFiles`() {
        for (i in 1..8) write("src/Thing$i.kt", "class Thing$i\n")
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "src/Thing1.kt src/Thing2.kt src/Thing3.kt src/Thing4.kt src/Thing5.kt src/Thing6.kt src/Thing7.kt src/Thing8.kt",
                PrefetchConfig(maxFiles = 3),
            )
        assertEquals(3, result.files.size)
    }

    @Test
    fun `bounds lines per file and marks truncation`() {
        val content = (1..200).joinToString("\n") { "line $it" }
        write("src/Big.kt", content)
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "src/Big.kt",
                PrefetchConfig(maxFiles = 5, maxTotalChars = 6000, maxLinesPerFile = 10),
            )
        assertEquals(1, result.files.size)
        val file = result.files.first()
        assertTrue(file.truncated)
        assertEquals(200, file.totalLines)
        assertEquals(10, file.includedLines)
        assertTrue(file.snippet.contains("1| line 1"))
        assertTrue(file.snippet.contains("10| line 10"))
        assertFalse(file.snippet.contains("line 11"))
        assertTrue(result.renderedBlock.contains("truncated"))
    }

    @Test
    fun `bounds total chars by maxTotalChars`() {
        for (i in 1..6) {
            write("src/Chunk$i.kt", (1..60).joinToString("\n") { "chunk $i line $it with padding" })
        }
        val result =
            AutoContextPrefetcher.prefetch(
                tmp.root,
                "src/Chunk1.kt src/Chunk2.kt src/Chunk3.kt src/Chunk4.kt src/Chunk5.kt src/Chunk6.kt",
                PrefetchConfig(maxFiles = 5, maxTotalChars = 1500, maxLinesPerFile = 80),
            )
        assertTrue(result.files.isNotEmpty())
        assertTrue(result.files.size < 6)
        assertTrue(result.totalChars <= 1500)
        assertTrue(result.renderedBlock.length <= result.totalChars)
    }

    @Test
    fun `line numbers are present in snippet`() {
        write("src/Numbered.kt", "first\nsecond\nthird\n")
        val result = AutoContextPrefetcher.prefetch(tmp.root, "src/Numbered.kt")
        val snippet = result.files.first().snippet
        assertTrue(snippet.contains("1| first"))
        assertTrue(snippet.contains("2| second"))
        assertTrue(snippet.contains("3| third"))
    }

    @Test
    fun `handles empty prompt and missing repo root`() {
        val empty = AutoContextPrefetcher.prefetch(tmp.root, "")
        assertTrue(empty.files.isEmpty())
        assertEquals("", empty.renderedBlock)

        val missing = AutoContextPrefetcher.prefetch(File(tmp.root, "nope"), "src/Alpha.kt")
        assertTrue(missing.files.isEmpty())
    }

    @Test
    fun `extraction helpers find paths and symbols`() {
        val paths =
            AutoContextPrefetcher.extractExplicitPaths(
                "Edit vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt and backend/src/main.rs plus notes.md",
            )
        assertEquals(listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt", "backend/src/main.rs"), paths)

        val symbols = AutoContextPrefetcher.extractSymbols("Refactor PreCriticStaticGuard and ToolLatencySummary today")
        assertEquals(listOf("PreCriticStaticGuard", "ToolLatencySummary"), symbols)
    }
}
