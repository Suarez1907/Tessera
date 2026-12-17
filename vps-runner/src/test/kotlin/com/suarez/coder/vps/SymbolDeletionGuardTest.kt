package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SymbolDeletionGuardTest {
    
    @Test
    fun `detects removed pub mod in small lib rs`() {
        val oldContent = """
            pub mod league_report;
            pub mod other_module;
            
            fn main() {}
        """.trimIndent()
        
        val newContent = """
            pub mod other_module;
            
            fn main() {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/lib.rs", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("pub mod league_report", result.removedSymbols[0].symbol)
        assertNotNull(result.message)
        assertTrue(result.message!!.contains("league_report"))
    }
    
    @Test
    fun `detects removed mod without pub`() {
        val oldContent = """
            mod internal;
            mod other;
        """.trimIndent()
        
        val newContent = """
            mod other;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/lib.rs", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("mod internal", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed TypeScript export function`() {
        val oldContent = """
            export function calculateTotal() {}
            export function helper() {}
        """.trimIndent()
        
        val newContent = """
            export function helper() {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/utils.ts", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("export function calculateTotal", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed TypeScript export default class`() {
        val oldContent = """
            export default class MyComponent {}
            export class Helper {}
        """.trimIndent()
        
        val newContent = """
            export class Helper {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/component.tsx", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("export default class MyComponent", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed Kotlin class`() {
        val oldContent = """
            class DataProcessor {}
            class Helper {}
        """.trimIndent()
        
        val newContent = """
            class Helper {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/Processor.kt", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("class DataProcessor", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed Kotlin object`() {
        val oldContent = """
            object Singleton {}
            object Other {}
        """.trimIndent()
        
        val newContent = """
            object Other {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/Singleton.kt", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("object Singleton", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed Kotlin interface`() {
        val oldContent = """
            interface Repository {}
            interface Service {}
        """.trimIndent()
        
        val newContent = """
            interface Service {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/Repository.kt", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("interface Repository", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `allows changes when no symbols removed`() {
        val oldContent = """
            pub mod league_report;
            fn main() {}
        """.trimIndent()
        
        val newContent = """
            pub mod league_report;
            fn main() { println!("updated"); }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/lib.rs", oldContent, newContent)
        
        assertFalse(result.blocked)
        assertTrue(result.removedSymbols.isEmpty())
    }
    
    @Test
    fun `skips test files`() {
        val oldContent = """
            pub mod league_report;
            fn test_something() {}
        """.trimIndent()
        
        val newContent = """
            fn test_something() {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/lib_test.rs", oldContent, newContent)
        
        assertFalse(result.blocked)
        assertTrue(result.removedSymbols.isEmpty())
    }
    
    @Test
    fun `skips Kotlin test files`() {
        val oldContent = """
            class DataProcessorTest {}
            class Helper {}
        """.trimIndent()
        
        val newContent = """
            class Helper {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/DataProcessorTest.kt", oldContent, newContent)
        
        assertFalse(result.blocked)
    }
    
    @Test
    fun `detects multiple removed symbols`() {
        val oldContent = """
            pub mod module_a;
            pub mod module_b;
            pub mod module_c;
        """.trimIndent()
        
        val newContent = """
            pub mod module_c;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/lib.rs", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(2, result.removedSymbols.size)
        assertTrue(result.removedSymbols.any { it.symbol == "pub mod module_a" })
        assertTrue(result.removedSymbols.any { it.symbol == "pub mod module_b" })
    }
    
    @Test
    fun `detects removed TypeScript const`() {
        val oldContent = """
            export const API_URL = "https://api.example.com";
            export const TIMEOUT = 5000;
        """.trimIndent()
        
        val newContent = """
            export const TIMEOUT = 5000;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/config.ts", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("export const API_URL", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed TypeScript type`() {
        val oldContent = """
            export type UserId = string;
            export type Timestamp = number;
        """.trimIndent()
        
        val newContent = """
            export type Timestamp = number;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/types.ts", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("export type UserId", result.removedSymbols[0].symbol)
    }
    
    @Test
    fun `detects removed TypeScript interface`() {
        val oldContent = """
            export interface User {}
            export interface Config {}
        """.trimIndent()
        
        val newContent = """
            export interface Config {}
        """.trimIndent()
        
        val result = SymbolDeletionGuard.check("src/types.ts", oldContent, newContent)
        
        assertTrue(result.blocked)
        assertEquals(1, result.removedSymbols.size)
        assertEquals("export interface User", result.removedSymbols[0].symbol)
    }
}