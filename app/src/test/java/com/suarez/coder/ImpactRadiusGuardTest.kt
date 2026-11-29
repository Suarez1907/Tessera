package com.suarez.coder

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import com.suarez.coder.evolution.ImpactRadiusGuard
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ImpactRadiusGuardTest {

    private lateinit var graph: RepoDependencyGraph
    private lateinit var indexer: SymbolIndexer
    private lateinit var guard: ImpactRadiusGuard

    private val target = "app/src/main/java/com/suarez/coder/Foo.kt"
    private val caller = "app/src/main/java/com/suarez/coder/Bar.kt"

    private val before = """
        package com.suarez.coder
        class Foo {
            fun greet(name: String): String = "hi " + name
        }
    """.trimIndent()

    private val callerSrc = """
        package com.suarez.coder
        class Bar {
            fun use(f: Foo) = f.greet("x")
        }
    """.trimIndent()

    @Before
    fun setUp() {
        graph = RepoDependencyGraph()
        indexer = SymbolIndexer(graph)
        graph.update(target, "sha1", before)
        graph.update(caller, "sha2", callerSrc)
        guard = ImpactRadiusGuard(indexer, graph)
    }

    @Test
    fun signatureChangeWithoutDefault_blocksAndListsCallSites() {
        val after = before.replace("fun greet(name: String)", "fun greet(name: String, loud: Boolean)")
        val result = guard.check(listOf(Triple(target, before, after)))
        assertTrue(result.blocked)
        assertTrue(result.message.contains("greet"))
        assertTrue(result.callSiteSummary.contains(caller) || result.message.contains(caller))
    }

    @Test
    fun signatureChangeWithDefaultValue_isAllowed() {
        val after = before.replace("fun greet(name: String)", "fun greet(name: String, loud: Boolean = false)")
        val result = guard.check(listOf(Triple(target, before, after)))
        assertFalse(result.blocked)
    }

    @Test
    fun unchangedSignature_isAllowed() {
        val after = before.replace("\"hi \"", "\"hello \"")
        val result = guard.check(listOf(Triple(target, before, after)))
        assertFalse(result.blocked)
    }
}
