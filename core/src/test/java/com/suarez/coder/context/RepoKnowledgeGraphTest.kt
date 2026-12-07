package com.suarez.coder.context

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class RepoKnowledgeGraphTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun buildsNodesAndEdgesAndSkipsUnchangedFilesByGitHash() {
        val graph = RepoKnowledgeGraph()
        val authReadCount = AtomicInteger(0)
        val serviceReadCount = AtomicInteger(0)

        val authSrc =
            """
            package com.demo.auth

            class TokenValidator {
                fun validate(token: String): Boolean = token.isNotBlank()
            }
            """.trimIndent()
        val serviceSrc =
            """
            package com.demo.api

            import com.demo.auth.TokenValidator

            class SessionController {
                private val validator = TokenValidator()
                fun handleLogin(t: String): Boolean = validator.validate(t)
            }
            """.trimIndent()

        val firstStats =
            graph.refresh(
                listOf(
                    RepoKnowledgeGraph.FileInput("src/TokenValidator.kt", "hash-auth-1") {
                        authReadCount.incrementAndGet()
                        authSrc
                    },
                    RepoKnowledgeGraph.FileInput("src/SessionController.kt", "hash-ctrl-1") {
                        serviceReadCount.incrementAndGet()
                        serviceSrc
                    },
                ),
            )
        assertEquals(2, firstStats.indexedFiles)
        assertEquals(0, firstStats.skippedUnchangedFiles)
        assertEquals(1, authReadCount.get())
        assertEquals(1, serviceReadCount.get())

        // Verify file and symbol nodes + DEFINES/IMPORTS/REFERENCES edges
        assertNotNull(graph.node(RepoKnowledgeGraph.fileNodeId("src/TokenValidator.kt")))
        assertNotNull(graph.node(RepoKnowledgeGraph.symbolNodeId("src/TokenValidator.kt", "TokenValidator")))
        assertNotNull(graph.node(RepoKnowledgeGraph.symbolNodeId("src/TokenValidator.kt", "validate")))
        val controllerOut = graph.edgesFrom(RepoKnowledgeGraph.fileNodeId("src/SessionController.kt"))
        assertTrue(
            controllerOut.any {
                it.kind == RepoKnowledgeGraph.EdgeKind.IMPORTS &&
                    it.toId == RepoKnowledgeGraph.fileNodeId("src/TokenValidator.kt")
            },
        )
        assertTrue(
            controllerOut.any {
                it.kind == RepoKnowledgeGraph.EdgeKind.REFERENCES &&
                    it.toId == RepoKnowledgeGraph.symbolNodeId("src/TokenValidator.kt", "TokenValidator")
            },
        )

        // Second refresh with identical gitHash -> contentProvider is NOT invoked for unchanged files.
        val updatedServiceSrc = "$serviceSrc\nfun extraHelper() = Unit\n"
        val secondStats =
            graph.refresh(
                listOf(
                    RepoKnowledgeGraph.FileInput("src/TokenValidator.kt", "hash-auth-1") {
                        authReadCount.incrementAndGet()
                        error("Unchanged gitHash must skip reading content!")
                    },
                    RepoKnowledgeGraph.FileInput("src/SessionController.kt", "hash-ctrl-2") {
                        serviceReadCount.incrementAndGet()
                        updatedServiceSrc
                    },
                ),
            )
        assertEquals(1, secondStats.indexedFiles)
        assertEquals(1, secondStats.skippedUnchangedFiles)
        assertEquals(1, authReadCount.get())
        assertEquals(2, serviceReadCount.get())
    }

    @Test
    fun indexesWorktreeAndQueriesTopKNeighborhoodDeterministically() {
        val root = tmp.newFolder("graph-wt")
        File(root, "app/src/PaymentEngine.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package pay
                class PaymentEngine {
                    fun chargeOrder(id: String) = Unit
                }
                """.trimIndent(),
            )
        }
        File(root, "app/src/CheckoutFlow.kt").apply {
            parentFile.mkdirs()
            writeText(
                """
                package checkout
                import pay.PaymentEngine
                class CheckoutFlow {
                    private val engine = PaymentEngine()
                    fun submit() = engine.chargeOrder("1")
                }
                """.trimIndent(),
            )
        }
        File(root, "app/src/UnrelatedView.kt").apply {
            parentFile.mkdirs()
            writeText("package ui\nclass AboutBanner\n")
        }

        val graph = RepoKnowledgeGraph()
        val stats = graph.indexWorktree(root)
        assertEquals(3, stats.totalFiles)

        val hits = graph.queryNeighborhood("PaymentEngine chargeOrder", topK = 5, hops = 1)
        assertTrue("Expected PaymentEngine first: $hits", hits.first().path == "app/src/PaymentEngine.kt")
        assertTrue("Expected neighbor CheckoutFlow in top-K: $hits", hits.any { it.path == "app/src/CheckoutFlow.kt" })

        val compact = graph.renderCompactNeighborhood(hits)
        assertTrue(compact.contains("[REPO CODE GRAPH"))
        assertTrue(compact.contains("app/src/PaymentEngine.kt"))
        assertTrue(compact.contains("app/src/CheckoutFlow.kt"))
    }
}
