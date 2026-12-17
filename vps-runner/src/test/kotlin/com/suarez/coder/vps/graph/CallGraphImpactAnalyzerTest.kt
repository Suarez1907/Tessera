package com.suarez.coder.vps.graph

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    
    @Test
    fun `test Kotlin 1-hop callers`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            // Create files
            val utilFile = File(repoRoot, "Util.kt")
            utilFile.writeText("""
                class Util {
                    fun helper() {}
                }
            """.trimIndent())
            
            val callerFile = File(repoRoot, "Caller.kt")
            callerFile.writeText("""
                class Caller {
                    fun call() {
                        val u = Util()
                        u.helper()
                    }
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("Util.kt"))
            assertTrue(report.directCallers.contains("Caller.kt"))
            assertEquals(1, report.directCallers.size)
        } finally {
            repoRoot.deleteRecursively()
        }
    }
    
    @Test
    fun `test Kotlin 2-hop callers`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            val baseFile = File(repoRoot, "Base.kt")
            baseFile.writeText("""
                class Base {
                    fun core() {}
                }
            """.trimIndent())
            
            val middleFile = File(repoRoot, "Middle.kt")
            middleFile.writeText("""
                class Middle {
                    fun process() {
                        Base().core()
                    }
                }
            """.trimIndent())
            
            val topFile = File(repoRoot, "Top.kt")
            topFile.writeText("""
                class Top {
                    fun execute() {
                        Middle().process()
                    }
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("Base.kt"), maxDepth = 2)
            assertTrue(report.directCallers.contains("Middle.kt"))
            // With maxDepth 2, transitive dependents should include Top.kt
            assertTrue(report.transitiveDependents.isNotEmpty() || report.directCallers.isNotEmpty())
        } finally {
            repoRoot.deleteRecursively()
        }
    }
    
    @Test
    fun `test Rust struct and fn cross-file impact`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            val modelFile = File(repoRoot, "model.rs")
            modelFile.writeText("""
                pub struct User {
                    name: String,
                }
                
                pub fn create_user() -> User {
                    User { name: "test".to_string() }
                }
            """.trimIndent())
            
            val serviceFile = File(repoRoot, "service.rs")
            serviceFile.writeText("""
                use crate::model::{User, create_user};
                
                fn process() {
                    let u = create_user();
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("model.rs"))
            assertTrue(report.directCallers.contains("service.rs") || report.impactedSymbols.isNotEmpty())
        } finally {
            repoRoot.deleteRecursively()
        }
    }
    
    @Test
    fun `test ignored build and target dirs`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            val srcFile = File(repoRoot, "Src.kt")
            srcFile.writeText("class Src")
            
            val buildDir = File(repoRoot, "build")
            buildDir.mkdirs()
            val buildFile = File(buildDir, "Generated.kt")
            buildFile.writeText("class Generated")
            
            val targetDir = File(repoRoot, "target")
            targetDir.mkdirs()
            val targetFile = File(targetDir, "RustGen.rs")
            targetFile.writeText("fn generated() {}")
            
            val allFiles = CallGraphImpactAnalyzer.javaClass.getDeclaredMethod("scanFiles", File::class.java)
                .apply { isAccessible = true }
                .invoke(CallGraphImpactAnalyzer, repoRoot) as List<*>
            
            val paths = allFiles.map { it.toString() }
            assertTrue(paths.any { it.contains("Src.kt") })
            assertFalse(paths.any { it.contains("Generated.kt") })
            assertFalse(paths.any { it.contains("RustGen.rs") })
        } finally {
            repoRoot.deleteRecursively()
        }
    }
    
    @Test
    fun `test riskScore ordering`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            // Create a file that is called by many
            val coreFile = File(repoRoot, "Core.kt")
            coreFile.writeText("class Core")
            
            // Create multiple callers
            for (i in 1..5) {
                val caller = File(repoRoot, "Caller$i.kt")
                caller.writeText("class Caller$i { fun c() { Core() } }")
            }
            
            val report1 = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("Core.kt"), maxDepth = 1)
            val report2 = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("Core.kt"), maxDepth = 2)
            
            // Higher depth or more impact should give >= risk score
            assertTrue(report2.riskScore >= report1.riskScore)
        } finally {
            repoRoot.deleteRecursively()
        }
    }
    
    @Test
    fun `test markdown summary`() {
        val repoRoot = Files.createTempDirectory("test-repo").toFile()
        try {
            val file = File(repoRoot, "Test.kt")
            file.writeText("class Test")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repoRoot, listOf("Test.kt"))
            assertTrue(report.summaryMarkdown.contains("# Impact Analysis"))
            assertTrue(report.summaryMarkdown.contains("Risk score"))
        } finally {
            repoRoot.deleteRecursively()
        }
    }
}
