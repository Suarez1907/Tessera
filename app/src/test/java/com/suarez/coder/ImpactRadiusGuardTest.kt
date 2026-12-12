package com.suarez.coder

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import com.suarez.coder.evolution.ImpactRadiusGuard
import org.junit.Assert.assertEquals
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

    @Test
    fun updatedCallerSameCommit_isNotReportedStale() {
        // Caller bumps the call to the new required arity in the same commit, but
        // the line also carries an unrelated formatting change (trimmed context vs
        // full-line set) — the stale-symbol guard must still see it as updated.
        val afterTarget = before.replace(
            "fun greet(name: String)",
            "fun greet(name: String, loud: Boolean)",
        )
        val afterCaller = callerSrc.replace("f.greet(\"x\")", "f.greet(\"x\", true)")
            .replace("fun use(f: Foo) = f.greet", "fun use(f: Foo)=f.greet")
        assertTrue(callerSrc.contains("f.greet(\"x\")"))
        assertTrue(afterCaller.contains("f.greet(\"x\", true)"))
        val result = guard.check(
            listOf(
                Triple(target, before, afterTarget),
                Triple(caller, callerSrc, afterCaller),
            ),
        )
        assertFalse(
            "updated caller must not stay stale: ${result.message}",
            result.callSiteSummary.contains(caller),
        )
        assertFalse(result.blocked)
    }

    @Test
    fun sameShaDifferentText_reparsesInsteadOfServingStaleSymbols() {
        // A blob SHA that repeats with different text (partial index, ref switch,
        // truncated tree) must not pin the old symbols forever.
        val g = RepoDependencyGraph()
        g.update("lib.kt", "sha-1", "package demo\nfun add(a: Int, b: Int): Int = a + b\n")
        assertEquals(2, g.symbol("lib.kt", "add")!!.requiredParams)
        val replaced = "package demo\nfun multiply(a: Int, b: Int, c: Int): Int = a * b * c\n"
        assertTrue(g.update("lib.kt", "sha-1", replaced))
        assertTrue(g.symbol("lib.kt", "add") == null)
        assertEquals(3, g.symbol("lib.kt", "multiply")!!.requiredParams)
        // Identical re-delivery stays a cheap no-op.
        assertFalse(g.update("lib.kt", "sha-1", replaced))
    }

    @Test
    fun symbolIndexer_staysInSyncWithGraphWhenWrittenDirectly() {
        // Production refresh paths call dependencyGraph.update(...) directly;
        // searchSymbol() reads the indexer's own text cache and must not lag it.
        val g = RepoDependencyGraph()
        val idx = SymbolIndexer(g)
        val text = "package demo\nclass FreshIcon\n"
        g.update("Fresh.kt", "s1", text)
        assertEquals(listOf("demo.FreshIcon"), idx.searchSymbol("FreshIcon"))
        assertEquals(listOf("demo.FreshIcon"), SymbolIndexer(g).searchSymbol("FreshIcon"))
    }
}
