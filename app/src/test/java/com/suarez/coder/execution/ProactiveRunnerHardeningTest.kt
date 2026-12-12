package com.suarez.coder.execution

import com.suarez.coder.llm.AnthropicClient
import com.suarez.coder.llm.CallOptions
import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Proaktif kök-neden sağlamlaştırma (fix/proactive-landmine-hardening):
 * 1) SSE yeniden bağlanma: `DEFAULT_MAX_RECONNECTS >= 20` + yumuşak üstel geri çekilme (2s -> 4s -> 8s -> max 15s).
 * 2) 5G gecikmesi / soğuk Gradle: HEALTH 5 sn, JOB 360 sn.
 * 3) Anthropic thinking açıkken `temperature` / `top_p` asla gönderilmez (HTTP 400 önlemi).
 * 4) CancellationException korumaları ve SequentialOrchestrator hata bütçesi kablolama denetimi.
 */
class ProactiveRunnerHardeningTest {

    @Test
    fun defaultMaxReconnectsIsAtLeast20() {
        assertTrue(PersistentVpsRunnerClient.DEFAULT_MAX_RECONNECTS >= 20)
        assertEquals(20, PersistentVpsRunnerClient.DEFAULT_MAX_RECONNECTS)
    }

    @Test
    fun reconnectBackoffIsSoftExponentialCappedAt15s() {
        // Varsayılan taban 2 sn: 2s -> 4s -> 8s -> 15s (tavan) -> 15s ...
        assertEquals(2_000L, PersistentVpsRunnerClient.reconnectDelayMs(1))
        assertEquals(4_000L, PersistentVpsRunnerClient.reconnectDelayMs(2))
        assertEquals(8_000L, PersistentVpsRunnerClient.reconnectDelayMs(3))
        assertEquals(15_000L, PersistentVpsRunnerClient.reconnectDelayMs(4))
        assertEquals(15_000L, PersistentVpsRunnerClient.reconnectDelayMs(10))
        assertEquals(15_000L, PersistentVpsRunnerClient.reconnectDelayMs(20))
        assertEquals(15_000L, PersistentVpsRunnerClient.MAX_RECONNECT_BACKOFF_MS)
    }

    @Test
    fun customTestBackoffValuesArePreservedAndStillExponential() {
        // Testlerin verdiği özel küçük reconnectBackoffMs aynen taban olarak korunur.
        assertEquals(5L, PersistentVpsRunnerClient.reconnectDelayMs(1, baseMs = 5L))
        assertEquals(10L, PersistentVpsRunnerClient.reconnectDelayMs(2, baseMs = 5L))
        assertEquals(20L, PersistentVpsRunnerClient.reconnectDelayMs(3, baseMs = 5L))
        assertEquals(0L, PersistentVpsRunnerClient.reconnectDelayMs(1, baseMs = 0L))
        assertEquals(0L, PersistentVpsRunnerClient.reconnectDelayMs(3, baseMs = -1L))
        assertEquals(15_000L, PersistentVpsRunnerClient.reconnectDelayMs(1, baseMs = 60_000L))
        // Taşma güvenliği: çok büyük taban + yüksek deneme asla negatif/taşmış değer üretmez.
        assertEquals(15_000L, PersistentVpsRunnerClient.reconnectDelayMs(30, baseMs = Long.MAX_VALUE))
    }

    @Test
    fun healthAndJobTimeoutsRaisedFor5gAndColdGradle() {
        assertEquals(5_000L, HotSandboxBackend.HEALTH_TIMEOUT_MS)
        assertEquals(360_000L, HotSandboxBackend.JOB_TIMEOUT_MS)
    }

    @Test
    fun anthropicThinkingEnabledOmitsTemperatureAndTopP() {
        val client = AnthropicClient("k", model = "claude-sonnet-4-6")
        val body = client.buildRequestBody(
            system = "s",
            history = listOf(ChatMessage.User("merhaba")),
            tools = emptyList(),
            options = CallOptions(thinkingLevel = "high", temperature = 0.7, topP = 0.9, maxOutputTokens = 8192),
            stream = false,
        )
        assertTrue(body.has("thinking"))
        assertEquals("enabled", body.getJSONObject("thinking").getString("type"))
        assertFalse("thinking açıkken temperature gönderilmemeli (HTTP 400)", body.has("temperature"))
        assertFalse("thinking açıkken top_p gönderilmemeli (HTTP 400)", body.has("top_p"))
    }

    @Test
    fun anthropicThinkingRequestedButBudgetClampedStillOmitsTemperature() {
        val client = AnthropicClient("k", model = "claude-sonnet-4-6")
        // max_tokens 1024'e kısılınca thinking bütçesi 0 olur; istek yine de thinking istiyor -> sampling alanları atlanır.
        val body = client.buildRequestBody(
            system = "s",
            history = listOf(ChatMessage.User("merhaba")),
            tools = emptyList(),
            options = CallOptions(reasoningMaxTokens = 4096, temperature = 0.7, maxOutputTokens = 1024),
            stream = false,
        )
        assertFalse(body.has("temperature"))
        assertFalse(body.has("top_p"))
    }

    @Test
    fun anthropicWithoutThinkingKeepsTemperature() {
        val client = AnthropicClient("k", model = "claude-sonnet-4-6")
        val body = client.buildRequestBody(
            system = "s",
            history = listOf(ChatMessage.User("merhaba")),
            tools = emptyList(),
            options = CallOptions(temperature = 0.45, topP = 0.9, maxOutputTokens = 8192),
            stream = false,
        )
        assertFalse(body.has("thinking"))
        assertEquals(0.45, body.getDouble("temperature"), 1e-9)
        assertEquals(0.9, body.getDouble("top_p"), 1e-9)
    }

    @Test
    fun anthropicNonThinkingModelKeepsTemperatureEvenIfRequested() {
        val client = AnthropicClient("k", model = "claude-3-5-sonnet-20241022")
        val body = client.buildRequestBody(
            system = "s",
            history = listOf(ChatMessage.User("merhaba")),
            tools = emptyList(),
            options = CallOptions(thinkingLevel = "high", temperature = 0.2, maxOutputTokens = 8192),
            stream = false,
        )
        assertFalse(body.has("thinking"))
        assertEquals(0.2, body.getDouble("temperature"), 1e-9)
    }

    // ---- Kablolama denetimi: CancellationException korumaları + hata bütçesi ----

    private fun repoRoot(): File {
        var cur: File? = File(".").canonicalFile
        while (cur != null) {
            if (File(cur, "app/src/main/java/com/suarez/coder/agent/Agent.kt").exists()) return cur
            cur = cur.parentFile
        }
        error("Repo root bulunamadı: ${File(".").canonicalPath}")
    }

    @Test
    fun cancellationGuardsAreWiredInAllSixLandminePoints() {
        val root = repoRoot()
        val agentKt = (File(root, "app/src/main/java/com/suarez/coder/agent/Agent.kt").parentFile.listFiles { f -> f.name.startsWith("Agent") && f.name.endsWith(".kt") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() })
        val dagKt = File(root, "app/src/main/java/com/suarez/coder/orchestrator/ContractDagRunner.kt").readText()
        val chatVmKt = (java.io.File(File(root, "app/src/main/java/com/suarez/coder/ui/ChatViewModel.kt").path).parentFile.listFiles { f -> (f.name.startsWith("ChatViewModel") || f.name.endsWith("Controller.kt")) && f.name.endsWith(".kt") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() })
        val busKt = File(root, "core/src/main/java/com/suarez/coder/wheel/SemanticWheelBus.kt").readText()
        val mmuKt = File(root, "core/src/main/java/com/suarez/coder/wheel/NpuVirtualMemoryMmu.kt").readText()
        val editorKt = File(root, "app/src/main/java/com/suarez/coder/agent/ArchitectEditor.kt").readText()

        assertTrue("Agent.runPlanSteps CE koruması", agentKt.contains("if (e is CancellationException) {"))
        assertTrue("ContractDagRunner.run CE koruması", dagKt.contains("if (t is CancellationException) {"))
        assertTrue("ChatViewModel CE koruması", chatVmKt.contains("if (t is CancellationException) throw t"))
        assertTrue("SemanticWheelBus CE koruması", busKt.contains("if (t is CancellationException) throw t"))
        assertTrue("NpuVirtualMemoryMmu CE koruması", mmuKt.contains("catch (ce: kotlinx.coroutines.CancellationException)"))
        assertTrue("ArchitectEditor aday üretimi CE koruması", editorKt.contains("if (it is CancellationException) throw it"))
    }

    @Test
    fun sequentialOrchestratorKeeps4000CharsOfLastError() {
        val seqKt = File(repoRoot(), "app/src/main/java/com/suarez/coder/orchestrator/SequentialOrchestrator.kt").readText()
        assertTrue(seqKt.contains("lastError.take(4_000)"))
        assertFalse("1_500 sınırı çoklu derleme hatalarını kesiyordu", seqKt.contains("lastError.take(1_500)"))
    }
}
