package com.suarez.coder.vps.graph

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CallGraphImpactAnalyzerTest {
    
    @Test
    fun `test Kotlin 1-hop callers`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            // Create files
            val a = File(repo, "src/main/kotlin/A.kt")
            a.parentFile.mkdirs()
            a.writeText("""
                class A {
                    fun doSomething() {}
                }
            """.trimIndent())
            
            val b = File(repo, "src/main/kotlin/B.kt")
            b.writeText("""
                import A
                class B {
                    fun useA() {
                        val a = A()
                        a.doSomething()
                    }
                }
            """.trimIndent())
            
            val c = File(repo, "src/main/kotlin/C.kt")
            c.writeText("""
                class C {
                    fun unrelated() {}
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("src/main/kotlin/A.kt"))
            
            assertTrue(report.directCallers.contains("src/main/kotlin/B.kt"))
            assertFalse(report.directCallers.contains("src/main/kotlin/C.kt"))
            assertTrue(report.impactedSymbols.contains("A"))
            assertTrue(report.riskScore > 0)
            assertTrue(report.summaryMarkdown.contains("Impact Analysis"))
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test Kotlin 2-hop callers`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            val a = File(repo, "A.kt")
            a.writeText("class A { fun foo() {} }")
            val b = File(repo, "B.kt")
            b.writeText("import A\nclass B { fun bar() { A().foo() } }")
            val c = File(repo, "C.kt")
            c.writeText("import B\nclass C { fun baz() { B().bar() } }")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("A.kt"), maxDepth = 2)
            
            assertTrue(report.directCallers.contains("B.kt"))
            assertTrue(report.transitiveDependents.contains("C.kt"))
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test Rust struct and fn cross-file impact`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            val lib = File(repo, "src/lib.rs")
            lib.parentFile.mkdirs()
            lib.writeText("""
                pub struct MyStruct;
                pub fn my_fn() {}
            """.trimIndent())
            
            val main = File(repo, "src/main.rs")
            main.writeText("""
                use crate::lib::MyStruct;
                use crate::lib::my_fn;
                fn main() {
                    let s = MyStruct;
                    my_fn();
                }
            """.trimIndent())
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("src/lib.rs"))
            
            assertTrue(report.directCallers.contains("src/main.rs"))
            assertTrue(report.impactedSymbols.contains("MyStruct"))
            assertTrue(report.impactedSymbols.contains("my_fn"))
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test ignored build and target dirs`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            val a = File(repo, "A.kt")
            a.writeText("class A {}")
            val build = File(repo, "build/B.kt")
            build.parentFile.mkdirs()
            build.writeText("import A\nclass B { fun use() { A() } }")
            val target = File(repo, "target/C.rs")
            target.parentFile.mkdirs()
            target.writeText("use A;\nfn main() {}")
            
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("A.kt"))
            
            assertFalse(report.directCallers.contains("build/B.kt"))
            assertFalse(report.directCallers.contains("target/C.rs"))
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test riskScore ordering`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            val a = File(repo, "A.kt")
            a.writeText("class A {}")
            val b = File(repo, "B.kt")
            b.writeText("import A\nclass B { fun use() { A() } }")
            
            val report1 = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("A.kt"))
            val report2 = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("A.kt", "B.kt"))
            
            assertTrue(report2.riskScore >= report1.riskScore)
        } finally {
            repo.deleteRecursively()
        }
    }
    
    @Test
    fun `test markdown summary`() {
        val repo = Files.createTempDirectory("test_repo").toFile()
        try {
            val a = File(repo, "A.kt")
            a.writeText("class A {}")
            val report = CallGraphImpactAnalyzer.analyzeImpact(repo, listOf("A.kt"))
            assertTrue(report.summaryMarkdown.contains("# Impact Analysis"))
            assertTrue(report.summaryMarkdown.contains("Risk Score"))
        } finally {
            repo.deleteRecursively()
        }
    }
}
