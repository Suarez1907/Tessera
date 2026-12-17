package com.suarez.coder.vps.graph

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    
    @Test
    fun `kotlin 1-hop and 2-hop callers`() {
        val tempDir = Files.createTempDirectory("impact-test").toFile()
        try {
            // Create Kotlin files
            val fileA = File(tempDir, "A.kt")
            fileA.writeText("""
                class ServiceA {
                    fun doWork() {}
                }
            """.trimIndent())
            
            val fileB = File(tempDir, "B.kt")
            fileB.writeText("""
                class ServiceB {
                    fun useA() {
                        val a = ServiceA()
                        a.doWork()
                    }
                }
            """.trimIndent())
            
            val fileC = File(tempDir, "C.kt")
            fileC.writeText("""
                class ServiceC {
                    fun useB() {
                        val b = ServiceB()
                        b.useA()
                    }
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
            
            assertTrue(report.directCallers.contains("B.kt"))
            assertTrue(report.transitiveDependents.contains("C.kt"))
            assertTrue(report.impactedSymbols.contains("ServiceA"))
            assertTrue(report.impactedSymbols.contains("doWork"))
            assertTrue(report.riskScore > 0)
            assertTrue(report.summaryMarkdown.contains("Impact Analysis"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `rust struct and fn cross-file impact`() {
        val tempDir = Files.createTempDirectory("impact-rust-test").toFile()
        try {
            val fileA = File(tempDir, "lib.rs")
            fileA.writeText("""
                pub struct Config {
                    pub value: i32,
                }
                
                pub fn process(c: Config) -> i32 {
                    c.value * 2
                }
            """.trimIndent())
            
            val fileB = File(tempDir, "main.rs")
            fileB.writeText("""
                use crate::lib::Config;
                
                fn main() {
                    let c = Config { value: 42 };
                    println!("{}", process(c));
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("lib.rs"), maxDepth = 2)
            
            assertTrue(report.directCallers.contains("main.rs"))
            assertTrue(report.impactedSymbols.contains("Config"))
            assertTrue(report.impactedSymbols.contains("process"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `ignored build and target dirs`() {
        val tempDir = Files.createTempDirectory("impact-ignore-test").toFile()
        try {
            val srcDir = File(tempDir, "src")
            srcDir.mkdirs()
            val buildDir = File(tempDir, "build")
            buildDir.mkdirs()
            val targetDir = File(tempDir, "target")
            targetDir.mkdirs()
            
            val fileA = File(srcDir, "A.kt")
            fileA.writeText("class A {}")
            
            val fileB = File(buildDir, "B.kt")
            fileB.writeText("class B { fun use() { A() } }")
            
            val fileC = File(targetDir, "C.kt")
            fileC.writeText("class C { fun use() { A() } }")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("src/A.kt"), maxDepth = 2)
            
            assertFalse(report.directCallers.contains("build/B.kt"))
            assertFalse(report.directCallers.contains("target/C.kt"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `riskScore ordering`() {
        val tempDir = Files.createTempDirectory("impact-risk-test").toFile()
        try {
            val fileA = File(tempDir, "A.kt")
            fileA.writeText("class A {}")
            
            val fileB = File(tempDir, "B.kt")
            fileB.writeText("class B { fun use() { A() } }")
            
            val fileC = File(tempDir, "C.kt")
            fileC.writeText("class C { fun use() { B() } }")
            
            val report1 = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 1)
            val report2 = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
            
            assertTrue(report2.riskScore >= report1.riskScore)
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `markdown summary format`() {
        val tempDir = Files.createTempDirectory("impact-md-test").toFile()
        try {
            val fileA = File(tempDir, "A.kt")
            fileA.writeText("class A {}")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
            
            assertTrue(report.summaryMarkdown.startsWith("## Impact Analysis"))
            assertTrue(report.summaryMarkdown.contains("Changed files"))
            assertTrue(report.summaryMarkdown.contains("Risk score"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
