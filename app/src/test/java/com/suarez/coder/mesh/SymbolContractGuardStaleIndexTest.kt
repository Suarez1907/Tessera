package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stale-index false rejects: a class added in the same patch, or an index that never saw the branch. */
class SymbolContractGuardStaleIndexTest {
    private fun indexed(): Pair<RepoDependencyGraph, SymbolIndexer> {
        val graph = RepoDependencyGraph()
        val indexer = SymbolIndexer(graph)
        indexer.update(
            "app/src/main/java/com/suarez/coder/valid/RealHelper.kt",
            "v1",
            "package com.suarez.coder.valid\nobject RealHelper",
        )
        return graph to indexer
    }

    @Test
    fun acceptsClassAddedInTheSamePatchAndIndexesItLive() {
        val (graph, indexer) = indexed()
        val guard = SymbolContractGuard(graph, indexer)
        val report = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/fresh/FreshHelper.kt",
                    null,
                    "package com.suarez.coder.fresh\nclass FreshHelper",
                ),
                Triple(
                    "app/src/main/java/com/suarez/coder/fresh/UseFresh.kt",
                    null,
                    "package com.suarez.coder.fresh\nimport com.suarez.coder.fresh.FreshHelper\nclass UseFresh",
                ),
            ),
        )
        assertFalse(report.blocked)
        assertTrue(indexer.searchSymbol("FreshHelper").contains("com.suarez.coder.fresh.FreshHelper"))
    }

    @Test
    fun emptyOrStaleIndexWarnsInsteadOfBlocking() {
        val graph = RepoDependencyGraph()
        val guard = SymbolContractGuard(graph, SymbolIndexer(graph))
        val report = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/demo/Use.kt",
                    null,
                    "package com.suarez.coder.demo\nimport com.suarez.coder.valid.GhostHelper\nclass Use",
                ),
            ),
        )
        assertFalse(report.blocked)
        assertTrue(report.warnings.isNotEmpty())
    }

    @Test
    fun unknownTargetPackageDefersToCompile() {
        val (graph, indexer) = indexed()
        val guard = SymbolContractGuard(graph, indexer)
        val report = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/demo/Use.kt",
                    null,
                    "package com.suarez.coder.demo\nimport com.suarez.coder.notindexed.Helper\nclass Use",
                ),
            ),
        )
        assertFalse(report.blocked)
        assertTrue(report.warnings.any { "notindexed" in it })
    }

    @Test
    fun stillBlocksMissingSymbolInKnownPackage() {
        val (graph, indexer) = indexed()
        val guard = SymbolContractGuard(graph, indexer)
        val report = guard.check(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/demo/Use.kt",
                    null,
                    "package com.suarez.coder.demo\nimport com.suarez.coder.valid.GhostHelper\nclass Use",
                ),
            ),
        )
        assertTrue(report.blocked)
    }
}
