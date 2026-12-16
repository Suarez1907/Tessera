package com.suarez.coder.llm

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RoleTimeoutAndEmptyResponseTest {
    @Test
    fun plannerTimeoutEscalatesToNextTier() =
        runBlocking {
            val slow = FakeClient("slow", delayMs = 5_000)
            val fast = FakeClient("fast", text = "plan")
            val executor = PlannerExecutor(timeoutMs = 30, maxAttemptsPerProvider = 1)

            val response = executor.complete(listOf(slow, fast), "system", emptyList())

            assertEquals("plan", response.message.text)
            assertEquals(1, fast.calls)
        }

    @Test
    fun criticEmptyResponseEscalatesInsteadOfReturningEmpty() =
        runBlocking {
            val empty = FakeClient("empty", text = " ")
            val valid = FakeClient("valid", text = "PASS")
            val executor = CriticExecutor(timeoutMs = 1_000, maxAttemptsPerProvider = 1)

            val response = executor.complete(listOf(empty, valid), "system", emptyList())

            assertEquals("PASS", response.message.text)
            assertEquals(1, empty.calls)
            assertEquals(1, valid.calls)
        }

    @Test
    fun allEmptyResponsesFailBounded() =
        runBlocking {
            val executor = PlannerExecutor(timeoutMs = 1_000, maxAttemptsPerProvider = 2)
            try {
                executor.complete(listOf(FakeClient("empty", text = "")), "system", emptyList())
                fail("empty response must not be returned")
            } catch (e: EmptyLlmResponseException) {
                assertTrue(e.message.orEmpty().contains("empty", ignoreCase = true))
            }
        }

    private class FakeClient(
        override val model: String,
        private val text: String = "",
        private val delayMs: Long = 0,
    ) : LlmClient {
        var calls: Int = 0

        override suspend fun complete(
            system: String,
            history: List<ChatMessage>,
            tools: List<ToolSpec>,
            options: CallOptions,
        ): LlmResponse {
            calls++
            if (delayMs > 0) delay(delayMs)
            return LlmResponse(ChatMessage.Assistant(text), Usage())
        }

        override suspend fun listModels(): List<String> = listOf(model)
    }
}
