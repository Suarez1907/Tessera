package com.suarez.coder.bot

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Intent classification + automatic mode routing + LLM-assist fallback contract tests.
 * Determinism guarantee: identical inputs must produce identical decisions (no clock/random/network).
 */
class IntentRoutingTest {
    private val bot = UnifiedBot.create(primaryModel = "openrouter/test-primary")

    // --- IntentClassifier: capability classification ---

    @Test
    fun `coding intent is classified as Coding`() {
        val c = IntentClassifier.classify("Bu dosyadaki hatayı düzelt ve unit test yaz")
        assertEquals(BotCapability.Coding, c.best)
        assertFalse(c.readOnlyGuard)
    }

    @Test
    fun `research intent is classified as Research`() {
        val c = IntentClassifier.classify("Kotlin coroutines nedir, kısaca açıkla")
        assertEquals(BotCapability.Research, c.best)
    }

    @Test
    fun `security intent is classified as SecurityAudit`() {
        val c = IntentClassifier.classify("repoda güvenlik denetimi yap, zafiyet ara")
        assertEquals(BotCapability.SecurityAudit, c.best)
    }

    @Test
    fun `gardener intent is classified as Gardener`() {
        val c = IntentClassifier.classify("gardener çalıştır, teknik borç ve ölü kod temizliği")
        assertEquals(BotCapability.Gardener, c.best)
    }

    @Test
    fun `autopilot intent is classified as Autopilot`() {
        val c = IntentClassifier.classify("otopilot modunda gece boyu çalışsın")
        assertEquals(BotCapability.Autopilot, c.best)
    }

    @Test
    fun `pr release intent is classified as PrMergeRelease`() {
        val c = IntentClassifier.classify("hazır olunca PR aç ve yeni sürüm yayınla")
        assertEquals(BotCapability.PrMergeRelease, c.best)
    }

    @Test
    fun `english intents classify identically to turkish`() {
        assertEquals(BotCapability.Coding, IntentClassifier.classify("fix the crash and write unit test").best)
        assertEquals(BotCapability.Research, IntentClassifier.classify("explain how does the cache work").best)
        assertEquals(BotCapability.SecurityAudit, IntentClassifier.classify("run a security audit for vulnerabilities").best)
    }

    @Test
    fun `read-only guard forces Research and penalizes Coding`() {
        val c = IntentClassifier.classify("kod değiştirme, sadece incele ve analiz et")
        assertTrue(c.readOnlyGuard)
        assertEquals(BotCapability.Research, c.best)
    }

    @Test
    fun `no signal falls back to Research with low confidence`() {
        val c = IntentClassifier.classify("şu işi hallet")
        assertEquals(BotCapability.Research, c.best)
        assertTrue(c.confidence < IntentClassifier.LOW_CONFIDENCE)
    }

    @Test
    fun `classifier is deterministic`() {
        val text = "kapsamlı bir özellik implement et, paralel çalış"
        assertEquals(IntentClassifier.classify(text), IntentClassifier.classify(text))
    }

    // --- IntentRouter: automatic mode selection ---

    @Test
    fun `coding routes to Gear mode with default level`() =
        runBlocking {
            val d = IntentRouter().route("bu hatayı düzelt ve test yaz", bot)
            assertEquals(BotCapability.Coding, d.capability)
            assertTrue(d.mode is ExecutionMode.Gear)
            assertEquals(ExecutionMode.Gear.DEFAULT_GEAR, (d.mode as ExecutionMode.Gear).safeLevel)
            assertFalse(d.readOnly)
            assertFalse(d.allowAutoMerge)
        }

    @Test
    fun `swarm hint routes coding to ParallelSwarm`() =
        runBlocking {
            val d = IntentRouter().route("bu üç modülü paralel olarak kodla ve implement et", bot)
            assertEquals(BotCapability.Coding, d.capability)
            assertTrue(d.mode is ExecutionMode.ParallelSwarm)
        }

    @Test
    fun `critic hint routes coding to CriticReview`() =
        runBlocking {
            val d = IntentRouter().route("bu özelliği kodla sonra eleştirel gözden geçir", bot)
            assertEquals(BotCapability.Coding, d.capability)
            assertEquals(ExecutionMode.CriticReview, d.mode)
            assertTrue(d.criticRequired)
        }

    @Test
    fun `gear hints adjust gear level`() =
        runBlocking {
            val high = IntentRouter().route("kapsamlı uçtan uca bir özellik implement et", bot)
            assertEquals(4, high.gear)
            val low = IntentRouter().route("hızlı ve basit bir düzelt yap", bot)
            assertEquals(2, low.gear)
        }

    @Test
    fun `research routes to ReadOnly with readOnly enforced`() =
        runBlocking {
            val d = IntentRouter().route("dokümantasyon araştır ve özetle", bot)
            assertEquals(BotCapability.Research, d.capability)
            assertEquals(ExecutionMode.ReadOnly, d.mode)
            assertTrue(d.readOnly)
        }

    @Test
    fun `read-only guard makes coding request readOnly`() =
        runBlocking {
            val d = IntentRouter().route("read-only modda şu sınıfı incele, kod değiştirme", bot)
            assertTrue(d.readOnly)
            assertEquals(ExecutionMode.ReadOnly, d.mode)
        }

    @Test
    fun `security audit sets securityGate and readOnly`() =
        runBlocking {
            val d = IntentRouter().route("güvenlik taraması yap, sır sızıntısı var mı bak", bot)
            assertEquals(BotCapability.SecurityAudit, d.capability)
            assertTrue(d.securityGate)
            assertTrue(d.readOnly)
        }

    @Test
    fun `pr release sets securityGate and criticRequired but never autoMerge`() =
        runBlocking {
            val d = IntentRouter().route("PR aç ve release hazırla", bot)
            assertEquals(BotCapability.PrMergeRelease, d.capability)
            assertTrue(d.securityGate)
            assertTrue(d.criticRequired)
            assertFalse(d.allowAutoMerge)
        }

    @Test
    fun `gardener routes to GardenerRun and autopilot to AutopilotRun`() =
        runBlocking {
            assertEquals(ExecutionMode.GardenerRun, IntentRouter().route("bahçıvan çalıştır, repo bakımı", bot).mode)
            assertEquals(ExecutionMode.AutopilotRun, IntentRouter().route("otopilot planla ve çalıştır", bot).mode)
        }

    // --- User override ---

    @Test
    fun `forced capability override wins with USER_OVERRIDE source`() =
        runBlocking {
            val forced = bot.copy(overrides = RoutingOverrides(forcedCapability = BotCapability.Gardener))
            val d = IntentRouter().route("bu hatayı düzelt", forced)
            assertEquals(BotCapability.Gardener, d.capability)
            assertEquals(RoutingSource.USER_OVERRIDE, d.source)
            assertEquals(1.0, d.confidence, 1e-9)
        }

    @Test
    fun `forced gear override clamps and applies`() =
        runBlocking {
            val forced = bot.copy(overrides = RoutingOverrides(forcedGear = 99))
            val d = IntentRouter().route("bu hatayı düzelt ve test yaz", forced)
            assertEquals(ExecutionMode.Gear.MAX_GEAR, d.gear)
        }

    @Test
    fun `criticAlways forces criticRequired`() =
        runBlocking {
            val critic = bot.copy(overrides = RoutingOverrides(criticAlways = true))
            val d = IntentRouter().route("bu hatayı düzelt ve test yaz", critic)
            assertTrue(d.criticRequired)
        }

    @Test
    fun `defaultReadOnly bot never gets write mode`() =
        runBlocking {
            val safe = bot.copy(defaultReadOnly = true)
            val d = IntentRouter().route("bu hatayı düzelt ve test yaz", safe)
            assertTrue(d.readOnly)
            assertEquals(ExecutionMode.ReadOnly, d.mode)
        }

    // --- LLM assist ---

    private class FakeAssist(
        private val suggestion: IntentSuggestion?,
    ) : LlmIntentAssist {
        var calls = 0

        override suspend fun suggest(
            userText: String,
            deterministic: RoutingDecision,
        ): IntentSuggestion? {
            calls++
            return suggestion
        }
    }

    @Test
    fun `low confidence triggers LLM assist and better suggestion wins`() =
        runBlocking {
            val assist = FakeAssist(IntentSuggestion(BotCapability.Coding, null, 0.9, "llm_test"))
            val router = IntentRouter(llmAssist = assist)
            val d = router.route("şu işi hallet", bot)
            assertEquals(1, assist.calls)
            assertEquals(BotCapability.Coding, d.capability)
            assertEquals(RoutingSource.LLM_ASSIST, d.source)
            assertTrue(d.rationaleCode.startsWith("llm:"))
        }

    @Test
    fun `weaker LLM suggestion falls back to deterministic decision`() =
        runBlocking {
            val assist = FakeAssist(IntentSuggestion(BotCapability.Coding, null, 0.2, "weak"))
            val router = IntentRouter(llmAssist = assist)
            val d = router.route("şu işi hallet", bot)
            assertEquals(1, assist.calls)
            assertEquals(RoutingSource.DETERMINISTIC, d.source)
            assertEquals(BotCapability.Research, d.capability)
        }

    @Test
    fun `high confidence skips LLM assist entirely`() =
        runBlocking {
            val assist = FakeAssist(IntentSuggestion(BotCapability.Autopilot, null, 1.0, "never"))
            val router = IntentRouter(llmAssist = assist)
            val d = router.route("bu dosyadaki hatayı düzelt ve test yaz", bot)
            assertEquals(0, assist.calls)
            assertEquals(RoutingSource.DETERMINISTIC, d.source)
            assertEquals(BotCapability.Coding, d.capability)
        }

    @Test
    fun `throwing LLM assist degrades to deterministic decision`() =
        runBlocking {
            val assist =
                object : LlmIntentAssist {
                    override suspend fun suggest(
                        userText: String,
                        deterministic: RoutingDecision,
                    ): IntentSuggestion? = throw IllegalStateException("network down")
                }
            val d = IntentRouter(llmAssist = assist).route("şu işi hallet", bot)
            assertEquals(RoutingSource.DETERMINISTIC, d.source)
        }

    @Test
    fun `noop assist never suggests`() =
        runBlocking {
            assertNull(NoopLlmIntentAssist.suggest("x", RoutingDecision(BotCapability.Coding, ExecutionMode.SinglePass)))
        }

    // --- LLM output schema validation ---

    @Test
    fun `schema parses valid suggestion`() {
        val s = LlmIntentSchema.parse("""{"capability":"CODING","mode":"gear_4","confidence":0.82,"rationaleCode":"llm"}""")
        assertNotNull(s)
        assertEquals(BotCapability.Coding, s!!.capability)
        assertEquals(ExecutionMode.Gear(4), s.modeHint)
        assertEquals(0.82, s.confidence, 1e-9)
    }

    @Test
    fun `schema rejects invalid outputs`() {
        assertNull(LlmIntentSchema.parse(null))
        assertNull(LlmIntentSchema.parse(""))
        assertNull(LlmIntentSchema.parse("not json"))
        assertNull(LlmIntentSchema.parse("""{"confidence":1.5,"capability":"CODING"}"""))
        assertNull(LlmIntentSchema.parse("""{"confidence":-0.1,"capability":"CODING"}"""))
        assertNull(LlmIntentSchema.parse("""{"capability":"UNKNOWN_CAP","confidence":0.9}"""))
        assertNull(LlmIntentSchema.parse("""{}"""))
    }

    @Test
    fun `schema sanitizes rationale code`() {
        val s = LlmIntentSchema.parse("""{"capability":"RESEARCH","confidence":0.7,"rationaleCode":"a b<c>"}""")
        assertNotNull(s)
        assertTrue(s!!.rationaleCode.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == ':' })
    }

    // --- RoutingDecision invariants ---

    @Test
    fun `decision gear is validated`() {
        var thrown = false
        try {
            RoutingDecision(BotCapability.Coding, ExecutionMode.SinglePass, gear = 9)
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue(thrown)
    }

    @Test
    fun `allowAutoMerge is always false on decisions`() {
        assertFalse(RoutingDecision(BotCapability.PrMergeRelease, ExecutionMode.SinglePass).allowAutoMerge)
    }

    @Test
    fun `sub models are disabled unless explicitly allowed`() =
        runBlocking {
            val d = IntentRouter().route("dokümanton araştır", bot)
            assertNull("allowSubModels=false iken subModelRole null olmalı", d.subModelRole)
            val allowed = bot.copy(overrides = RoutingOverrides(allowSubModels = true))
            val d2 = IntentRouter().route("dokümanton araştır", allowed)
            assertEquals(ModelRouter.ROLE_RESEARCH_FAST, d2.subModelRole)
        }

    @Test
    fun `routeDeterministic matches suspend route for confident input`() =
        runBlocking {
            val router = IntentRouter()
            val text = "bu hatayı düzelt ve test yaz"
            assertEquals(router.route(text, bot), router.routeDeterministic(text, bot))
        }

    @Test
    fun `execution mode code roundtrip`() {
        for (mode in listOf(
            ExecutionMode.ReadOnly,
            ExecutionMode.SinglePass,
            ExecutionMode.Gear(3),
            ExecutionMode.ParallelSwarm(4),
            ExecutionMode.CriticReview,
            ExecutionMode.GardenerRun,
            ExecutionMode.AutopilotRun,
        )) {
            assertEquals(mode.code, ExecutionMode.fromCodeOrNull(mode.code)?.code)
        }
        assertNull(ExecutionMode.fromCodeOrNull("bogus"))
    }
}
