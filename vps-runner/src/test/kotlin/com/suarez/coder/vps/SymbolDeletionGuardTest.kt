package com.suarez.coder.vps

import org.junit.Assert.*
import org.junit.Test

class SymbolDeletionGuardTest {
    
    @Test
    fun `catches dropped pub mod league_report in small lib rs`() {
        val oldContent = """
            pub mod api;
            pub mod league_report;
            pub mod models;
        """.trimIndent()
        
        val newContent = """
            pub mod api;
            pub mod models;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("league_report"))
        assertTrue(result.contains("pub mod"))
        assertTrue(result.contains("Rust"))
    }
    
    @Test
    fun `allows legitimate modification without dropping symbols`() {
        val oldContent = """
            pub mod api;
            pub mod league_report;
            pub mod models;
        """.trimIndent()
        
        val newContent = """
            pub mod api;
            pub mod league_report;
            pub mod models;
            pub mod utils;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNull(result)
    }
    
    @Test
    fun `detects dropped mod in rust`() {
        val oldContent = """
            mod internal;
            pub mod api;
        """.trimIndent()
        
        val newContent = """
            pub mod api;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("internal"))
        assertTrue(result.contains("mod"))
    }
    
    @Test
    fun `detects dropped typescript export function`() {
        val oldContent = """
            export function processData() {}
            export class DataProcessor {}
        """.trimIndent()
        
        val newContent = """
            export class DataProcessor {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/utils.ts",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("processData"))
        assertTrue(result.contains("function"))
    }
    
    @Test
    fun `detects dropped typescript export default class`() {
        val oldContent = """
            export default class Main {}
            export const VERSION = "1.0.0";
        """.trimIndent()
        
        val newContent = """
            export const VERSION = "1.0.0";
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "Main.tsx",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("Main"))
    }
    
    @Test
    fun `detects dropped kotlin top level class`() {
        val oldContent = """
            class DataProcessor {
                fun process() {}
            }
            object Config
        """.trimIndent()
        
        val newContent = """
            object Config
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/DataProcessor.kt",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("DataProcessor"))
        assertTrue(result.contains("class"))
    }
    
    @Test
    fun `detects dropped kotlin interface`() {
        val oldContent = """
            interface Repository
            class RepoImpl : Repository
        """.trimIndent()
        
        val newContent = """
            class RepoImpl : Repository
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "Repository.kt",
            oldContent,
            newContent
        )
        
        assertNotNull(result)
        assertTrue(result!!.contains("Repository"))
        assertTrue(result.contains("interface"))
    }
    
    @Test
    fun `skips test files`() {
        val oldContent = """
            pub mod league_report;
            pub mod api;
        """.trimIndent()
        
        val newContent = """
            pub mod api;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/test/kotlin/LeagueReportTest.kt",
            oldContent,
            newContent
        )
        
        assertNull(result)
    }
    
    @Test
    fun `skips test directories`() {
        val oldContent = """
            export class Processor {}
        """.trimIndent()
        
        val newContent = """
            // removed
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/test/Processor.spec.ts",
            oldContent,
            newContent
        )
        
        assertNull(result)
    }
}
