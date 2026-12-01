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

    @Test
    fun indexesFunctionAndTypealiasDeclarationsFromBranchAndPatchLive() {
        val (graph, indexer) = indexed()
        val guard = SymbolContractGuard(graph, indexer)
        val branchFiles = mapOf(
            "app/src/main/java/com/suarez/coder/t1/UiParts.kt" to
                "package com.suarez.coder.t1\n@Composable fun FreshCard() {}\ntypealias FreshAlias = String",
        )
        val report = guard.check(
            changes = listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/t4/Screen.kt",
                    null,
                    "package com.suarez.coder.t4\nimport com.suarez.coder.t1.FreshCard\nimport com.suarez.coder.t1.FreshAlias\nclass Screen",
                ),
            ),
            extraSources = branchFiles,
        )
        assertFalse(report.blocked)
        assertTrue(indexer.searchSymbol("FreshCard").contains("com.suarez.coder.t1.FreshCard"))
        assertTrue(indexer.searchSymbol("FreshAlias").contains("com.suarez.coder.t1.FreshAlias"))
    }

    @Test
    fun atomicPatchTransactionWarnsInsteadOfBlockingOnStaleOrEmptyRootCause() = kotlinx.coroutines.runBlocking {
        val staleGraph = RepoDependencyGraph()
        val tx = AtomicPatchTransaction(
            symbolGuard = SymbolContractGuard(staleGraph, SymbolIndexer(staleGraph)),
        )
        val res = tx.execute(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/t4/Use.kt",
                    null,
                    "package com.suarez.coder.t4\nimport com.suarez.coder.unknown.Missing\nclass Use",
                ),
            ),
        )
        assertTrue(res.committed)
        assertFalse(res.rolledBack)
        assertTrue(res.warnings.isNotEmpty())

        // Violation with no line number produces empty root cause (konum=- test=-) -> degrades to warning, does not block
        val (knownGraph, knownIndexer) = indexed()
        val lspNoLineGuard = SymbolContractGuard(knownGraph, knownIndexer, lspVerify = { _, _ -> listOf("unanchored lsp hint") })
        val txNoLoc = AtomicPatchTransaction(symbolGuard = lspNoLineGuard)
        val resNoLoc = txNoLoc.execute(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/t4/Use.kt",
                    null,
                    "package com.suarez.coder.t4\nclass Use",
                ),
            ),
        )
        assertTrue(resNoLoc.committed)
        assertTrue(resNoLoc.warnings.any { it.contains("unanchored lsp hint") })
    }
}
