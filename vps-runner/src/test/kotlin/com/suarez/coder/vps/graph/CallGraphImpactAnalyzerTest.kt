package com.suarez.coder.vps.graph

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    @Test
    fun `test Kotlin 1-hop callers`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            // Create files
            val lib = File(repo, "lib.kt")
            lib.writeText("""
                class UserService {
                    fun getUser() = "user"
                }
            """.trimIndent())
            
            val caller = File(repo, "caller.kt")
            caller.writeText("""
                class UserController {
                    fun handle() {
                        val svc = UserService()
                        svc.getUser()
                    }
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("lib.kt"))
            assertTrue(report.directCallers.contains("caller.kt"))
            assertTrue(report.riskScore >= 0)
            assertTrue(report.riskScore <= 100)
            assertTrue(report.summaryMarkdown.isNotEmpty())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test Kotlin 2-hop callers`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            val base = File(repo, "base.kt")
            base.writeText("""
                class Base {
                    fun compute() = 42
                }
            """.trimIndent())
            
            val middle = File(repo, "middle.kt")
            middle.writeText("""
                class Middle {
                    fun process() = Base().compute()
                }
            """.trimIndent())
            
            val top = File(repo, "top.kt")
            top.writeText("""
                class Top {
                    fun execute() = Middle().process()
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("base.kt"), maxDepth = 2)
            assertTrue(report.directCallers.contains("middle.kt"))
            assertTrue(report.transitiveDependents.contains("top.kt"))
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test Rust struct and fn cross-file impact`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            val model = File(repo, "model.rs")
            model.writeText("""
                pub struct User {
                    name: String,
                }
                pub fn create_user() -> User {
                    User { name: "test".to_string() }
                }
            """.trimIndent())
            
            val service = File(repo, "service.rs")
            service.writeText("""
                use crate::model::{User, create_user};
                fn process() {
                    let u = create_user();
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("model.rs"))
            assertTrue(report.directCallers.contains("service.rs"))
            assertTrue(report.impactedSymbols.isNotEmpty())
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test ignored build target dirs`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            val lib = File(repo, "lib.kt")
            lib.writeText("class Lib")
            
            val buildDir = File(repo, "build")
            buildDir.mkdirs()
            val buildFile = File(buildDir, "generated.kt")
            buildFile.writeText("class Generated { fun use() = Lib() }")
            
            val targetDir = File(repo, "target")
            targetDir.mkdirs()
            val targetFile = File(targetDir, "code.rs")
            targetFile.writeText("fn use_it() {}")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("lib.kt"))
            // Build files should be ignored
            assertFalse(report.directCallers.any { it.contains("build") })
            assertFalse(report.directCallers.any { it.contains("target") })
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test riskScore ordering`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            val core = File(repo, "core.kt")
            core.writeText("class Core { fun x() = 1 }")
            
            // Create many callers
            for (i in 1..10) {
                File(repo, "c$i.kt").writeText("class C$i { fun m() = Core().x() }")
            }
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("core.kt"))
            assertTrue(report.riskScore >= 0 && report.riskScore <= 100)
            assertEquals(10, report.directCallers.size)
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test markdown summary`() {
        val repo = Files.createTempDirectory("repo").toFile()
        try {
            val a = File(repo, "a.kt")
            a.writeText("class A")
            val b = File(repo, "b.kt")
            b.writeText("class B { val a = A() }")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("a.kt"))
            assertTrue(report.summaryMarkdown.contains("Impact Analysis"))
            assertTrue(report.summaryMarkdown.contains("Risk score"))
        } finally {
            repo.deleteRecursively()
        }
    }
}