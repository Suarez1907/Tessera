package com.suarez.coder.vps.graph

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CallGraphImpactAnalyzerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `test Kotlin 1-hop callers`() {
        val root = tmp.root
        val a = File(root, "A.kt")
        a.writeText("class A { fun foo() {} }")
        val b = File(root, "B.kt")
        b.writeText("class B { fun bar() { A().foo() } }")
        val c = File(root, "C.kt")
        c.writeText("class C { fun baz() { B().bar() } }")

        val report = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"), maxDepth = 2)
        assertTrue(report.directCallers.contains("B.kt"))
        assertTrue(report.transitiveDependents.contains("C.kt"))
        assertTrue(report.impactedSymbols.contains("A"))
        assertTrue(report.riskScore in 0..100)
        assertTrue(report.summaryMarkdown.contains("Call Graph Impact Analysis"))
    }

    @Test
    fun `test Kotlin 2-hop callers`() {
        val root = tmp.root
        val a = File(root, "A.kt")
        a.writeText("class A { fun foo() {} }")
        val b = File(root, "B.kt")
        b.writeText("class B { fun bar() { A().foo() } }")
        val c = File(root, "C.kt")
        c.writeText("class C { fun baz() { B().bar() } }")
        val d = File(root, "D.kt")
        d.writeText("class D { fun qux() { C().baz() } }")

        val report = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"), maxDepth = 2)
        assertTrue(report.directCallers.contains("B.kt"))
        assertTrue(report.transitiveDependents.contains("C.kt"))
        assertTrue(!report.transitiveDependents.contains("D.kt")) // depth 3 excluded
    }

    @Test
    fun `test Rust struct and fn cross-file impact`() {
        val root = tmp.root
        val a = File(root, "a.rs")
        a.writeText("pub struct Foo; pub fn bar() {}")
        val b = File(root, "b.rs")
        b.writeText("use crate::a::Foo; fn baz() { let _ = Foo; }")

        val report = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("a.rs"), maxDepth = 2)
        assertTrue(report.directCallers.contains("b.rs"))
        assertTrue(report.impactedSymbols.contains("Foo"))
        assertTrue(report.impactedSymbols.contains("bar"))
    }

    @Test
    fun `test ignored build and target dirs`() {
        val root = tmp.root
        val build = File(root, "build")
        build.mkdirs()
        val target = File(root, "target")
        target.mkdirs()
        val a = File(root, "A.kt")
        a.writeText("class A")
        val b = File(build, "B.kt")
        b.writeText("class B { fun x() { A() } }")
        val c = File(target, "C.kt")
        c.writeText("class C { fun y() { A() } }")

        val report = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"), maxDepth = 2)
        assertTrue(report.directCallers.isEmpty())
    }

    @Test
    fun `test riskScore ordering`() {
        val root = tmp.root
        val a = File(root, "A.kt")
        a.writeText("class A")
        val b = File(root, "B.kt")
        b.writeText("class B { fun x() { A() } }")
        val c = File(root, "C.kt")
        c.writeText("class C { fun y() { A() } }")

        val report1 = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"), maxDepth = 1)
        val report2 = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"), maxDepth = 2)
        assertTrue(report2.riskScore >= report1.riskScore)
    }

    @Test
    fun `test markdown summary`() {
        val root = tmp.root
        val a = File(root, "A.kt")
        a.writeText("class A")
        val report = CallGraphImpactAnalyzer.analyzeImpact(root, listOf("A.kt"))
        assertTrue(report.summaryMarkdown.contains("## Call Graph Impact Analysis"))
        assertTrue(report.summaryMarkdown.contains("Risk score"))
    }
}
