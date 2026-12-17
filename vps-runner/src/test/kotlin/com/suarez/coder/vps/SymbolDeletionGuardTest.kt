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
            
            fn main() {
                println!("Hello");
            }
        """.trimIndent()
        
        val newContent = """
            pub mod other_module;
            
            fn main() {
                println!("Hello");
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped pub mod league_report", result)
        assertTrue("Message should mention league_report", result!!.contains("league_report"))
        assertTrue("Message should mention Rust mod", result.contains("Rust mod"))
    }
    
    @Test
    fun `detects dropped mod without pub`() {
        val oldContent = """
            mod internal_module;
            mod other_module;
        """.trimIndent()
        
        val newContent = """
            mod other_module;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped mod internal_module", result)
        assertTrue("Message should mention internal_module", result!!.contains("internal_module"))
    }
    
    @Test
    fun `detects dropped TypeScript export function`() {
        val oldContent = """
            export function calculateTotal() {
                return 42;
            }
            
            export function otherFunction() {
                return 0;
            }
        """.trimIndent()
        
        val newContent = """
            export function otherFunction() {
                return 0;
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/utils.ts",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped export function", result)
        assertTrue("Message should mention calculateTotal", result!!.contains("calculateTotal"))
    }
    
    @Test
    fun `detects dropped TypeScript export default class`() {
        val oldContent = """
            export default class MyComponent {
                render() {}
            }
            
            export class OtherComponent {
                render() {}
            }
        """.trimIndent()
        
        val newContent = """
            export class OtherComponent {
                render() {}
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/components.tsx",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped export default class", result)
        assertTrue("Message should mention MyComponent", result!!.contains("MyComponent"))
    }
    
    @Test
    fun `detects dropped Kotlin top-level class`() {
        val oldContent = """
            package com.example
            
            class DataProcessor {
                fun process() {}
            }
            
            class OtherProcessor {
                fun process() {}
            }
        """.trimIndent()
        
        val newContent = """
            package com.example
            
            class OtherProcessor {
                fun process() {}
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/main/kotlin/com/example/Processor.kt",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped Kotlin class", result)
        assertTrue("Message should mention DataProcessor", result!!.contains("DataProcessor"))
    }
    
    @Test
    fun `detects dropped Kotlin object`() {
        val oldContent = """
            package com.example
            
            object Singleton {
                fun doSomething() {}
            }
            
            object OtherSingleton {
                fun doSomething() {}
            }
        """.trimIndent()
        
        val newContent = """
            package com.example
            
            object OtherSingleton {
                fun doSomething() {}
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/main/kotlin/com/example/Singleton.kt",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped Kotlin object", result)
        assertTrue("Message should mention Singleton", result!!.contains("Singleton"))
    }
    
    @Test
    fun `detects dropped Kotlin interface`() {
        val oldContent = """
            package com.example
            
            interface Repository {
                fun save()
            }
            
            interface OtherRepository {
                fun save()
            }
        """.trimIndent()
        
        val newContent = """
            package com.example
            
            interface OtherRepository {
                fun save()
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/main/kotlin/com/example/Repository.kt",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped Kotlin interface", result)
        assertTrue("Message should mention Repository", result!!.contains("Repository"))
    }
    
    @Test
    fun `skips test files`() {
        val oldContent = """
            class TestHelper {
                fun help() {}
            }
        """.trimIndent()
        
        val newContent = """
            // Empty test file
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/test/kotlin/com/example/TestHelper.kt",
            oldContent,
            newContent
        )
        
        assertNull("Should skip test files", result)
    }
    
    @Test
    fun `skips files ending with Test kt`() {
        val oldContent = """
            class MyTest {
                fun test() {}
            }
        """.trimIndent()
        
        val newContent = """
            // Empty
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/main/kotlin/com/example/MyTest.kt",
            oldContent,
            newContent
        )
        
        assertNull("Should skip files ending with Test.kt", result)
    }
    
    @Test
    fun `allows intentional symbol removal when other symbols remain`() {
        val oldContent = """
            pub mod module_a;
            pub mod module_b;
            pub mod module_c;
        """.trimIndent()
        
        val newContent = """
            pub mod module_a;
            pub mod module_c;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped module_b", result)
        assertTrue("Message should mention module_b", result!!.contains("module_b"))
    }
    
    @Test
    fun `returns null when no symbols removed`() {
        val oldContent = """
            pub mod module_a;
            pub mod module_b;
        """.trimIndent()
        
        val newContent = """
            pub mod module_a;
            pub mod module_b;
            pub mod module_c;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNull("Should not block when adding symbols", result)
    }
    
    @Test
    fun `returns null when old content is null`() {
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            null,
            "pub mod new_module;"
        )
        
        assertNull("Should not block new file creation", result)
    }
    
    @Test
    fun `returns null when new content is null`() {
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            "pub mod old_module;",
            null
        )
        
        assertNull("Should not block complete deletion (handled by other guards)", result)
    }
    
    @Test
    fun `handles multiple removed symbols`() {
        val oldContent = """
            pub mod module_a;
            pub mod module_b;
            pub mod module_c;
        """.trimIndent()
        
        val newContent = """
            pub mod module_c;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/lib.rs",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect multiple dropped modules", result)
        assertTrue("Message should mention module_a", result!!.contains("module_a"))
        assertTrue("Message should mention module_b", result.contains("module_b"))
    }
    
    @Test
    fun `detects TypeScript const export`() {
        val oldContent = """
            export const API_URL = "https://api.example.com";
            export const OTHER_URL = "https://other.example.com";
        """.trimIndent()
        
        val newContent = """
            export const OTHER_URL = "https://other.example.com";
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/config.ts",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped export const", result)
        assertTrue("Message should mention API_URL", result!!.contains("API_URL"))
    }
    
    @Test
    fun `detects TypeScript type export`() {
        val oldContent = """
            export type UserId = string;
            export type OtherId = number;
        """.trimIndent()
        
        val newContent = """
            export type OtherId = number;
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/types.ts",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped export type", result)
        assertTrue("Message should mention UserId", result!!.contains("UserId"))
    }
    
    @Test
    fun `detects TypeScript interface export`() {
        val oldContent = """
            export interface User {
                id: string;
            }
            
            export interface Other {
                id: string;
            }
        """.trimIndent()
        
        val newContent = """
            export interface Other {
                id: string;
            }
        """.trimIndent()
        
        val result = SymbolDeletionGuard.checkForAccidentalSymbolRemoval(
            "src/types.ts",
            oldContent,
            newContent
        )
        
        assertNotNull("Should detect dropped export interface", result)
        assertTrue("Message should mention User", result!!.contains("User"))
    }
}