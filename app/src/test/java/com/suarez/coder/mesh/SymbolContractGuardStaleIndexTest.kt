package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer
import org.junit.Assert.assertEquals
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
    fun warnsInsteadOfBlockingMissingSymbolInKnownPackage() {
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
        assertFalse(report.blocked)
        assertTrue(report.warnings.any { "GhostHelper" in it })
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

    @Test
    fun objectAdaptiveRoutingAndAllKotlinSymbolKindsDoNotTriggerRollback() = kotlinx.coroutines.runBlocking {
        val (graph, indexer) = indexed()
        indexer.update(
            "app/src/main/java/com/suarez/coder/evolution/AdaptiveRouting.kt",
            "v1",
            "package com.suarez.coder.evolution\nobject AdaptiveRouting",
        )
        val guard = SymbolContractGuard(graph, indexer)
        val tx = AtomicPatchTransaction(symbolGuard = guard)

        val res = tx.execute(
            listOf(
                Triple(
                    "app/src/main/java/com/suarez/coder/evolution/NewContracts.kt",
                    null,
                    """
                    package com.suarez.coder.evolution
                    data object RoutingSingleton
                    interface RoutingPolicy
                    enum class RoutingTier { FAST, DEEP }
                    typealias RoutingKey = String
                    fun selectRoute() = Unit
                    fun RoutingPanel() = Unit
                    val DEFAULT_ROUTING_LABEL = "auto"
                    """.trimIndent(),
                ),
                Triple(
                    "app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt",
                    "package com.suarez.coder.ui\nclass ChatViewModel",
                    """
                    package com.suarez.coder.ui
                    import com.suarez.coder.evolution.AdaptiveRouting
                    import com.suarez.coder.evolution.RoutingSingleton
                    import com.suarez.coder.evolution.RoutingPolicy
                    import com.suarez.coder.evolution.RoutingTier
                    import com.suarez.coder.evolution.RoutingKey
                    import com.suarez.coder.evolution.RoutingPanel
                    import com.suarez.coder.evolution.DEFAULT_ROUTING_LABEL
                    class ChatViewModel
                    """.trimIndent(),
                ),
            ),
        )

        assertTrue(res.committed)
        assertFalse(res.rolledBack)
        assertTrue(res.warnings.isEmpty())
    }

    @Test
    fun preExistingImportsInModifiedFilesAreNeverFlaggedEvenWhenMissingFromIndex() = kotlinx.coroutines.runBlocking {
        val (graph, indexer) = indexed()
        // com.suarez.coder.evolution is known in the index, but AdaptiveRouting is NOT indexed yet
        indexer.update(
            "app/src/main/java/com/suarez/coder/evolution/OtherEvolution.kt",
            "v1",
            "package com.suarez.coder.evolution\nclass OtherEvolution",
        )
        val guard = SymbolContractGuard(graph, indexer)
        val tx = AtomicPatchTransaction(symbolGuard = guard)

        val beforeChatVm = """
            package com.suarez.coder.ui
            import com.suarez.coder.evolution.AdaptiveRouting
            class ChatViewModel {
                fun oldFn() = 1
            }
        """.trimIndent()
        val afterChatVm = """
            package com.suarez.coder.ui
            import com.suarez.coder.evolution.AdaptiveRouting
            class ChatViewModel {
                fun oldFn() = 2
            }
        """.trimIndent()

        val report = guard.check(listOf(Triple("app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt", beforeChatVm, afterChatVm)))
        assertFalse(report.blocked)
        assertTrue(report.violations.isEmpty())
        assertTrue(report.warnings.isEmpty())

        val txResult = tx.execute(listOf(Triple("app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt", beforeChatVm, afterChatVm)))
        assertTrue(txResult.committed)
        assertFalse(txResult.rolledBack)
        assertTrue(txResult.warnings.isEmpty())
    }

    @Test
    fun ambiguousOrUnindexedNewImportWarnsOnlyAndDefersRejectionToVpsFastCompile() = kotlinx.coroutines.runBlocking {
        val (graph, indexer) = indexed()
        val guard = SymbolContractGuard(graph, indexer)

        val changes = listOf(
            Triple(
                "app/src/main/java/com/suarez/coder/agent/Agent.kt",
                "package com.suarez.coder.agent\nclass Agent",
                "package com.suarez.coder.agent\nimport com.suarez.coder.valid.RealHelper\nimport com.suarez.coder.other.RealHelper\nimport com.suarez.coder.valid.UnindexedSymbol\nclass Agent",
            ),
        )

        val passingTx = AtomicPatchTransaction(
            symbolGuard = guard,
            fastCompile = { AtomicPatchTransaction.CompileCheck(ok = true) },
        )
        val passRes = passingTx.execute(changes)
        assertTrue(passRes.committed)
        assertFalse(passRes.rolledBack)
        assertTrue(passRes.warnings.any { "UnindexedSymbol" in it })
        assertTrue(passRes.warnings.any { "com.suarez.coder.other.RealHelper" in it })

        val failingTx = AtomicPatchTransaction(
            symbolGuard = guard,
            fastCompile = {
                AtomicPatchTransaction.CompileCheck(
                    ok = false,
                    rawLog = "e: file:///Agent.kt:3:32 Unresolved reference: UnindexedSymbol",
                )
            },
        )
        val failRes = failingTx.execute(changes)
        assertFalse(failRes.committed)
        assertEquals("VpsFastCompile", failRes.stage)
    }
}
