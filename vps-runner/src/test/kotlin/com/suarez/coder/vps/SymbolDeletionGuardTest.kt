package com.suarez.coder.vps

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolDeletionGuardTest {

    @Test
    fun `detects dropped pub mod league_report in small lib rs`() {
        val oldContent = """
            pub mod league_report;
            pub mod other_module;
            
            pub fn main() {}
        """.trimIndent()
        
        val newContent = """
            pub mod other_module;
            
            pub fn main() {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("lib.rs", oldContent, newContent)
        assertNotNull("Should detect removed pub mod league_report", result)
        assertTrue("Should mention league_report", result!!.contains("league_report"))
        assertTrue("Should mention Rust mod", result.contains("Rust mod"))
        assertTrue("Should suggest surgical edits", result.contains("surgical edits"))
    }

    @Test
    fun `detects dropped mod without pub`() {
        val oldContent = """
            mod internal_module;
            mod other;
        """.trimIndent()
        
        val newContent = """
            mod other;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("lib.rs", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("internal_module"))
    }

    @Test
    fun `detects dropped TypeScript export function`() {
        val oldContent = """
            export function calculateTotal() {}
            export class Calculator {}
            export const PI = 3.14;
        """.trimIndent()
        
        val newContent = """
            export class Calculator {}
            export const PI = 3.14;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("math.ts", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("calculateTotal"))
    }

    @Test
    fun `detects dropped TypeScript export default class`() {
        val oldContent = """
            export default class MainComponent {}
            export interface Props {}
        """.trimIndent()
        
        val newContent = """
            export interface Props {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("component.tsx", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("MainComponent"))
    }

    @Test
    fun `detects dropped Kotlin top-level class`() {
        val oldContent = """
            class DataProcessor {}
            object Singleton {}
            interface Processor {}
        """.trimIndent()
        
        val newContent = """
            object Singleton {}
            interface Processor {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("Processor.kt", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("DataProcessor"))
    }

    @Test
    fun `detects dropped Kotlin object`() {
        val oldContent = """
            class DataProcessor {}
            object Singleton {}
        """.trimIndent()
        
        val newContent = """
            class DataProcessor {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("Processor.kt", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("Singleton"))
    }

    @Test
    fun `skips test files`() {
        val oldContent = """
            class DataProcessor {}
            object Singleton {}
        """.trimIndent()
        
        val newContent = """
            class DataProcessor {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("src/test/ProcessorTest.kt", oldContent, newContent)
        assertNull("Should skip test files", result)
    }

    @Test
    fun `skips files ending with Test kt`() {
        val oldContent = """
            class DataProcessor {}
            object Singleton {}
        """.trimIndent()
        
        val newContent = """
            class DataProcessor {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("ProcessorTest.kt", oldContent, newContent)
        assertNull(result)
    }

    @Test
    fun `returns null when no symbols removed`() {
        val oldContent = """
            pub mod league_report;
            pub mod other_module;
        """.trimIndent()
        
        val newContent = """
            pub mod league_report;
            pub mod other_module;
            pub mod new_module;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("lib.rs", oldContent, newContent)
        assertNull(result)
    }

    @Test
    fun `returns null when old content is null`() {
        val newContent = "pub mod new_module;"
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("lib.rs", null, newContent)
        assertNull(result)
    }

    @Test
    fun `detects multiple removed symbols`() {
        val oldContent = """
            pub mod league_report;
            pub mod other_module;
            pub mod third_module;
        """.trimIndent()
        
        val newContent = """
            pub mod other_module;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("lib.rs", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("league_report"))
        assertTrue(result.contains("third_module"))
    }

    @Test
    fun `detects TypeScript type and interface exports`() {
        val oldContent = """
            export type UserId = string;
            export interface User {}
            export const MAX_USERS = 100;
        """.trimIndent()
        
        val newContent = """
            export const MAX_USERS = 100;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("types.ts", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("UserId"))
        assertTrue(result.contains("User"))
    }

    @Test
    fun `handles JavaScript files`() {
        val oldContent = """
            export function helper() {}
            export class Helper {}
        """.trimIndent()
        
        val newContent = """
            export class Helper {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("utils.js", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("helper"))
    }

    @Test
    fun `handles Kotlin interface removal`() {
        val oldContent = """
            interface Repository {}
            class RepositoryImpl {}
        """.trimIndent()
        
        val newContent = """
            class RepositoryImpl {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval("Repository.kt", oldContent, newContent)
        assertNotNull(result)
        assertTrue(result!!.contains("Repository"))
    }
}