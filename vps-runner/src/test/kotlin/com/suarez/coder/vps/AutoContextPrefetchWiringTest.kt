package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AutoContextPrefetchWiringTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun write(
        root: File,
        path: String,
        text: String,
    ) = File(root, path).also {
        it.parentFile.mkdirs()
        it.writeText(text)
    }

    @Test
    fun missingRootFallsBackSafely() {
        val missing = File(tmp.root, "does-not-exist")
        val result = AutoContextPrefetchWiring.prefetchForWorker(missing, "Düzenle: FooService.kt")
        assertEquals("", result.block)
        assertEquals(0, result.matchedFiles)
        assertTrue(result.telemetry.startsWith("auto_prefetch="))
    }

    @Test
    fun emptyPromptMeansNoMatch() {
        write(tmp.root, "src/FooService.kt", "package x\n\nclass FooService\n")
        val result = AutoContextPrefetchWiring.prefetchForWorker(tmp.root, "Sadece bir açıklama, dosya adı yok.")
        assertEquals("", result.block)
        assertEquals(0, result.matchedFiles)
        assertEquals("auto_prefetch=none", result.telemetry)
    }

    @Test
    fun matchingFileProducesBoundedBlockAndTelemetry() {
        write(tmp.root, "src/FooService.kt", "package x\n\nclass FooService {\n    fun run() = 1\n}\n")
        val result = AutoContextPrefetchWiring.prefetchForWorker(tmp.root, "FooService.kt içinde hatayı düzelt.")
        assertTrue(result.matchedFiles >= 1)
        assertTrue(result.block.isNotBlank())
        assertTrue(result.block.length <= AutoContextPrefetchWiring.MAX_CONTEXT_CHARS)
        assertTrue(result.telemetry.contains("files=${result.matchedFiles}"))
        assertTrue(result.telemetry.contains("chars=${result.block.length}"))
    }

    @Test
    fun blockNeverExceedsCeilingEvenWithLargeFiles() {
        val big =
            buildString {
                repeat(400) { append("    fun filler$it() = $it\n") }
            }
        write(tmp.root, "src/BigOne.kt", "package x\n\nclass BigOne {\n$big}\n")
        write(tmp.root, "src/BigTwo.kt", "package x\n\nclass BigTwo {\n$big}\n")
        val result =
            AutoContextPrefetchWiring.prefetchForWorker(
                tmp.root,
                "BigOne.kt ve BigTwo.kt dosyalarını incele.",
            )
        assertTrue(result.matchedFiles >= 1)
        assertTrue("blok 6.000 karakteri aşmamalı", result.block.length <= AutoContextPrefetchWiring.MAX_CONTEXT_CHARS)
        assertFalse(result.telemetry.contains("error"))
    }
}
