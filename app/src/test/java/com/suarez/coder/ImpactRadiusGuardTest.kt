package com.suarez.coder

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import com.suarez.coder.evolution.ImpactRadiusGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImpactRadiusGuardTest {

    private val target = "app/src/main/java/com/suarez/coder/Util.kt"
    private val caller = "app/src/main/java/com/suarez/coder/Use.kt"

    private fun beforeBody(): String = """
        package com.suarez.coder
        fun compute(a: Int): Int = a
    """.trimIndent()

    private fun guardWithCaller(callerText: String): ImpactRadiusGuard {
        val graph = RepoDependencyGraph()
        graph.update(target, "sha1", beforeBody())
        graph.update(caller, "sha2", callerText)
        return ImpactRadiusGuard(SymbolIndexer(graph), graph)
    }

    @Test
    fun signatureChangeWithoutDefaultAndStaleCallerBlocks() {
        val guard = guardWithCaller("""
            package com.suarez.coder
            fun use() { compute(1) }
        """.trimIndent())
        val after = """
            package com.suarez.coder
            fun compute(a: Int, b: String): Int = a
        """.trimIndent()
        val result = guard.check(listOf(Triple(target, beforeBody(), after)))
        assertTrue(result.blocked)
        assertTrue(result.message.contains("compute"))
        assertTrue(result.message.contains("varsayılan değer YOK"))
        assertTrue(result.message.contains("$caller:"))
    }

    @Test
    fun signatureChangeWithDefaultValuePasses() {
        val guard = guardWithCaller("""
            package com.suarez.coder
            fun use() { compute(1) }
        """.trimIndent())
        val after = """
            package com.suarez.coder
            fun compute(a: Int, b: String = "x"): Int = a
        """.trimIndent()
        val result = guard.check(listOf(Triple(target, beforeBody(), after)))
        assertFalse(result.blocked)
    }

    @Test
    fun noSignatureChangeIsNotBlocked() {
        val guard = guardWithCaller("""
            package com.suarez.coder
            fun use() { compute(1) }
        """.trimIndent())
        val after = beforeBody() + "\n// just a comment\n"
        val result = guard.check(listOf(Triple(target, beforeBody(), after)))
        assertFalse(result.blocked)
        assertTrue(result.message.contains("tespit edilmedi"))
    }

    @Test
    fun dataClassConstructorChangeIsDetected() {
        val before = """
            package com.suarez.coder
            data class Score(val value: Int)
        """.trimIndent()
        val after = """
            package com.suarez.coder
            data class Score(val value: Int, val rank: Int)
        """.trimIndent()
        val graph = RepoDependencyGraph()
        graph.update(target, "sha1", before)
        graph.update(caller, "sha2", "package com.suarez.coder\nfun use() { val s = Score(1) }")
        val result = ImpactRadiusGuard(SymbolIndexer(graph), graph).check(listOf(Triple(target, before, after)))
        assertTrue(result.changes.any { it.symbolName == "Score" && it.kind == "data class" })
        assertTrue(result.blocked)
    }
}
