package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolDeletionGuardTest {
    @Test
    fun `catches dropped pub mod league_report in small lib rs`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            pub mod league_report;
            pub mod standings;
        """.trimIndent()
        val newContent = """
            pub mod standings;
        """.trimIndent()

        val result = guard.check("src/lib.rs", oldContent, newContent)
        assertTrue(result.shouldBlock)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("rust", result.removedSymbols[0].language)
        assertEquals("mod", result.removedSymbols[0].kind)
        assertEquals("league_report", result.removedSymbols[0].name)
        assertNotNull(result.blockMessage)
        assertTrue(result.blockMessage!!.contains("league_report"))
    }

    @Test
    fun `does not block when symbols preserved`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            pub mod league_report;
            pub mod standings;
        """.trimIndent()
        val newContent = oldContent

        val result = guard.check("src/lib.rs", oldContent, newContent)
        assertFalse(result.shouldBlock)
    }

    @Test
    fun `detects rust mod without pub`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            mod internal;
            pub mod api;
        """.trimIndent()
        val newContent = """
            pub mod api;
        """.trimIndent()

        val result = guard.check("src/lib.rs", oldContent, newContent)
        assertTrue(result.shouldBlock)
        assertEquals("internal", result.removedSymbols[0].name)
    }

    @Test
    fun `detects typescript export function`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            export function helper() {}
            export class Manager {}
        """.trimIndent()
        val newContent = """
            export class Manager {}
        """.trimIndent()

        val result = guard.check("src/utils.ts", oldContent, newContent)
        assertTrue(result.shouldBlock)
        assertEquals("tsjs", result.removedSymbols[0].language)
        assertEquals("function", result.removedSymbols[0].kind)
        assertEquals("helper", result.removedSymbols[0].name)
    }

    @Test
    fun `detects typescript export default class`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            export default class App {}
        """.trimIndent()
        val newContent = """
            // removed
        """.trimIndent()

        val result = guard.check("src/App.ts", oldContent, newContent)
        assertTrue(result.shouldBlock)
        assertEquals("class", result.removedSymbols[0].kind)
        assertEquals("App", result.removedSymbols[0].name)
    }

    @Test
    fun `detects kotlin top level class`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            class DataProcessor
            object Config
        """.trimIndent()
        val newContent = """
            object Config
        """.trimIndent()

        val result = guard.check("src/DataProcessor.kt", oldContent, newContent)
        assertTrue(result.shouldBlock)
        assertEquals("kotlin", result.removedSymbols[0].language)
        assertEquals("class", result.removedSymbols[0].kind)
        assertEquals("DataProcessor", result.removedSymbols[0].name)
    }

    @Test
    fun `skips test files`() {
        val guard = SymbolDeletionGuard()
        val oldContent = """
            pub mod league_report;
        """.trimIndent()
        val newContent = """
            // removed
        """.trimIndent()

        val result = guard.check("src/lib_test.rs", oldContent, newContent)
        assertFalse(result.shouldBlock)
    }
}
