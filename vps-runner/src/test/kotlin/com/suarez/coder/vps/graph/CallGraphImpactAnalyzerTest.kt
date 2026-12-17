package com.suarez.coder.vps.graph

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CallGraphImpactAnalyzerTest {
    
    @TempDir
    lateinit var tempDir: File
    
    @Test
    fun `test Kotlin 1-hop and 2-hop callers`() {
        // Create test files
        val fileA = File(tempDir, "A.kt")
        fileA.writeText("""
            class A {
                fun methodA() {}
            }
        """.trimIndent())
        
        val fileB = File(tempDir, "B.kt")
        fileB.writeText("""
            class B {
                fun methodB() {
                    val a = A()
                    a.methodA()
                }
            }
        """.trimIndent())
        
        val fileC = File(tempDir, "C.kt")
        fileC.writeText("""
            class C {
                fun methodC() {
                    val b = B()
                    b.methodB()
                }
            }
        """.trimIndent())
        
        val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
        
        assertEquals(listOf("A.kt"), report.changedFiles)
        assertTrue(report.directCallers.contains("B.kt"))
        assertTrue(report.transitiveDependents.contains("C.kt"))
        assertTrue(report.impactedSymbols.contains("A"))
        assertTrue(report.riskScore > 0)
        assertTrue(report.summaryMarkdown.contains("Impact Analysis"))
    }
    
    @Test
    fun `test Rust struct and fn cross-file impact`() {
        val fileA = File(tempDir, "lib.rs")
        fileA.writeText("""
            pub struct MyStruct {
                pub value: i32,
            }
            
            pub fn my_function() -> i32 {
                42
            }
        """.trimIndent())
        
        val fileB = File(tempDir, "main.rs")
        fileB.writeText("""
            use crate::lib::MyStruct;
            
            fn main() {
                let s = MyStruct { value: 10 };
                let result = my_function();
            }
        """.trimIndent())
        
        val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("lib.rs"), maxDepth = 2)
        
        assertEquals(listOf("lib.rs"), report.changedFiles)
        assertTrue(report.directCallers.contains("main.rs"))
        assertTrue(report.impactedSymbols.contains("MyStruct"))
        assertTrue(report.impactedSymbols.contains("my_function"))
    }
    
    @Test
    fun `test ignored build and target directories`() {
        val srcDir = File(tempDir, "src")
        srcDir.mkdirs()
        val buildDir = File(tempDir, "build")
        buildDir.mkdirs()
        val targetDir = File(tempDir, "target")
        targetDir.mkdirs()
        
        val srcFile = File(srcDir, "Main.kt")
        srcFile.writeText("class Main {}")
        
        val buildFile = File(buildDir, "Build.kt")
        buildFile.writeText("class Build {}")
        
        val targetFile = File(targetDir, "Target.kt")
        targetFile.writeText("class Target {}")
        
        val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("src/Main.kt"), maxDepth = 2)
        
        assertEquals(listOf("src/Main.kt"), report.changedFiles)
        assertTrue(report.impactedSymbols.contains("Main"))
        assertTrue(!report.impactedSymbols.contains("Build"))
        assertTrue(!report.impactedSymbols.contains("Target"))
    }
    
    @Test
    fun `test riskScore ordering`() {
        val fileA = File(tempDir, "A.kt")
        fileA.writeText("class A {}")
        
        val fileB = File(tempDir, "B.kt")
        fileB.writeText("class B { fun use() { A() } }")
        
        val fileC = File(tempDir, "C.kt")
        fileC.writeText("class C { fun use() { B() } }")
        
        val report1 = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 1)
        val report2 = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
        
        assertTrue(report2.riskScore >= report1.riskScore)
    }
    
    @Test
    fun `test markdown summary format`() {
        val fileA = File(tempDir, "A.kt")
        fileA.writeText("class A {}")
        
        val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
        
        assertTrue(report.summaryMarkdown.contains("## Impact Analysis"))
        assertTrue(report.summaryMarkdown.contains("**Changed files:**"))
        assertTrue(report.summaryMarkdown.contains("**Direct callers:**"))
        assertTrue(report.summaryMarkdown.contains("**Transitive dependents:**"))
        assertTrue(report.summaryMarkdown.contains("**Risk score:**"))
    }
}
