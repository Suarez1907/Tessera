package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OverflowJobContextTest {
    private val primary =
        VpsModelBinding("worker", "azure_ai", "DeepSeek-V4.1-Flash-1017", "https://x.services.ai.azure.com/openai/v1", "k1")
    private val grokA = VpsModelBinding("escalation", "xai", "grok-4-1-fast-reasoning", "https://api.x.ai/v1", "kA")
    private val azureA = VpsModelBinding("escalation", "azure_ai", "DeepSeek-V4.1-Flash", "https://x.services.ai.azure.com/openai/v1", "kA")
    private val azureB = VpsModelBinding("escalation", "azure_ai", "DeepSeek-V4.1-Flash", "https://x.services.ai.azure.com/openai/v1", "kB")
    private val env = mapOf(
        "TESSERA_BEDROCK_BASE_URL" to "https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1",
        "TESSERA_BEDROCK_API_KEY" to "bk",
    )

    /** Mirrors what callLlmMessages does with the context. */
    private suspend fun planFromContext(): List<VpsModelBinding> {
        val job = currentCoroutineContext()[OverflowJobContext]
        return BedrockOverflowPlanner.plan(
            primary = primary,
            configured = job?.bindings ?: emptyList(),
            env = { env[it] },
            budgetAllows = job?.budgetGate ?: { true },
        )
    }

    @Test
    fun noContext_meansNoBindingsAndNoGate() =
        runBlocking {
            assertNull(currentCoroutineContext()[OverflowJobContext])
            assertEquals(planFromContext(), BedrockOverflowPlanner.plan(primary, emptyList(), { env[it] }))
        }

    @Test
    fun concurrentJobs_doNotClobberBindingsOrBudgetGate() =
        runBlocking {
            val bothStarted = CompletableDeferred<Unit>()
            val aReady = CompletableDeferred<Unit>()
            val bReady = CompletableDeferred<Unit>()
            val gateCallsA = mutableListOf<String>()
            val gateCallsB = mutableListOf<String>()
            val ctxA = OverflowJobContext(listOf(primary, grokA, azureA)) { m -> synchronized(gateCallsA) { gateCallsA += m }; true }
            val ctxB = OverflowJobContext(listOf(primary, azureB)) { m -> synchronized(gateCallsB) { gateCallsB += m }; false }

            suspend fun job(
                ctx: OverflowJobContext,
                mine: CompletableDeferred<Unit>,
                other: CompletableDeferred<Unit>,
            ): List<VpsModelBinding> =
                withContext(Dispatchers.Default + ctx) {
                    // Both jobs are inside their context at the same time before planning.
                    mine.complete(Unit)
                    other.await()
                    bothStarted.complete(Unit)
                    planFromContext()
                }

            val (planA, planB) =
                listOf(
                    async { job(ctxA, aReady, bReady) },
                    async { job(ctxB, bReady, aReady) },
                ).awaitAll()

            // Job A: gate allows everything, so overflow candidates come from A's bindings only.
            val aKeys = planA.map { it.apiKey }.toSet()
            assertEquals(false, aKeys.contains("kB"))
            // Job B: gate rejects every model, so nothing is planned.
            assertEquals(emptyList<VpsModelBinding>(), planB)
            // Each gate only saw its own job's checks.
            assertEquals(true, synchronized(gateCallsA) { gateCallsA.isNotEmpty() })
            assertEquals(true, synchronized(gateCallsB) { gateCallsB.isNotEmpty() })
            assertEquals(true, planA.isNotEmpty())
        }
}
