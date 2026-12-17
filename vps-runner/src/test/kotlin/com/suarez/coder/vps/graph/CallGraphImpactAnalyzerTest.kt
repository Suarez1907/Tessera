package com.suarez.coder.vps.graph

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    
    @Test
    fun `kotlin 1-hop and 2-hop callers`() {
        val tempDir = Files.createTempDirectory("callgraph-test").toFile()
        try {
            // Create Kotlin files
            val fileA = File(tempDir, "A.kt")
            fileA.writeText("""
                class A {
                    fun doSomething() {}
                }
            """.trimIndent())
            
            val fileB = File(tempDir, "B.kt")
            fileB.writeText("""
                import A
                class B {
                    fun useA() {
                        val a = A()
                        a.doSomething()
                    }
                }
            """.trimIndent())
            
            val fileC = File(tempDir, "C.kt")
            fileC.writeText("""
                import B
                class C {
                    fun useB() {
                        val b = B()
                        b.useA()
                    }
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
            
            assertTrue("B.kt should be direct caller", report.directCallers.contains("B.kt"))
            assertTrue("C.kt should be transitive dependent", report.transitiveDependents.contains("C.kt"))
            assertTrue("A should be impacted symbol", report.impactedSymbols.contains("A"))
            assertTrue("Risk score should be > 0", report.riskScore > 0)
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `rust struct and fn cross-file impact`() {
        val tempDir = Files.createTempDirectory("callgraph-rust-test").toFile()
        try {
            val fileA = File(tempDir, "lib.rs")
            fileA.writeText("""
                pub struct Config {
                    pub value: i32,
                }
                
                pub fn create_config() -> Config {
                    Config { value: 42 }
                }
            """.trimIndent())
            
            val fileB = File(tempDir, "main.rs")
            fileB.writeText("""
                use crate::Config;
                use crate::create_config;
                
                fn main() {
                    let cfg = create_config();
                    println!("{}", cfg.value);
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("lib.rs"), maxDepth = 2)
            
            assertTrue("main.rs should be direct caller", report.directCallers.contains("main.rs"))
            assertTrue("Config should be impacted", report.impactedSymbols.contains("Config"))
            assertTrue("create_config should be impacted", report.impactedSymbols.contains("create_config"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `ignored build and target dirs`() {
        val tempDir = Files.createTempDirectory("callgraph-ignore-test").toFile()
        try {
            val srcDir = File(tempDir, "src")
            srcDir.mkdirs()
            val buildDir = File(tempDir, "build")
            buildDir.mkdirs()
            val targetDir = File(tempDir, "target")
            targetDir.mkdirs()
            
            File(srcDir, "A.kt").writeText("class A {}")
            File(buildDir, "B.kt").writeText("class B {}")
            File(targetDir, "C.rs").writeText("struct C {}")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("src/A.kt"), maxDepth = 2)
            
            assertFalse("build/B.kt should be ignored", report.directCallers.contains("build/B.kt"))
            assertFalse("target/C.rs should be ignored", report.directCallers.contains("target/C.rs"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `riskScore ordering`() {
        val tempDir = Files.createTempDirectory("callgraph-risk-test").toFile()
        try {
            // Low impact: single file, no dependents
            File(tempDir, "Low.kt").writeText("class Low {}")
            val lowReport = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("Low.kt"), maxDepth = 2)
            
            // High impact: file with many dependents
            File(tempDir, "High.kt").writeText("class High {}")
            for (i in 1..5) {
                File(tempDir, "Dep$i.kt").writeText("import High\nclass Dep$i { val h = High() }")
            }
            val highReport = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("High.kt"), maxDepth = 2)
            
            assertTrue("High impact should have higher risk score", highReport.riskScore > lowReport.riskScore)
        } finally {
            tempDir.deleteRecursively()
        }
    }
    
    @Test
    fun `markdown summary`() {
        val tempDir = Files.createTempDirectory("callgraph-md-test").toFile()
        try {
            File(tempDir, "A.kt").writeText("class A {}")
            File(tempDir, "B.kt").writeText("import A\nclass B { val a = A() }")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(tempDir, listOf("A.kt"), maxDepth = 2)
            
            assertTrue("Summary should contain Impact Analysis", report.summaryMarkdown.contains("Impact Analysis"))
            assertTrue("Summary should contain risk score", report.summaryMarkdown.contains("Risk score"))
            assertTrue("Summary should contain direct callers", report.summaryMarkdown.contains("Direct callers"))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
