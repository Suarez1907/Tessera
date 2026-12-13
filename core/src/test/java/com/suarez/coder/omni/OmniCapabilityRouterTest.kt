package com.suarez.coder.omni

import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.RoleRoutingMatrix
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.MessageJson
import com.suarez.coder.prompt.AppendOnlyTail
import com.suarez.coder.prompt.CanonicalJson
import com.suarez.coder.prompt.ImmutablePrefix
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OmniCapabilityRouterTest {

    @Test
    fun classifiesAllSixCapabilitiesDeterministically() {
        val ctx = OmniRoutingContext(
            activeRepo = "Suarez1907/Tessera",
            hasVpsConfigured = true,
            contextFiles = listOf("app/src/main/java/com/suarez/coder/ui/ChatScreen.kt"),
        )

        val research = OmniCapabilityRouter.route(
            "Son 30 günün Android AGSL literatürünü araştır, kod değişikliği yapma",
            ctx,
        )
        assertEquals(OmniCapability.RESEARCH_READ_ONLY, research.primaryCapability)
        assertTrue(research.readOnlyEnforced)
        assertEquals(OmniCapabilityRouter.RESEARCHER_BOT_ID, research.suggestedBotId)
        assertFalse(research.allowAutoMerge)

        val code = OmniCapabilityRouter.route(
            "ChatScreen.kt içindeki padding hatasını düzelt ve PR aç",
            ctx,
        )
        assertEquals(OmniCapability.CODE_BUILD_VPS, code.primaryCapability)
        assertFalse(code.readOnlyEnforced)
        assertEquals(OmniCapabilityRouter.KODCU_BOT_ID, code.suggestedBotId)
        assertFalse(code.allowAutoMerge)

        val uiVerify = OmniCapabilityRouter.route(
            "Playwright ile web UI ekranını doğrula ve screenshot al",
            ctx,
        )
        assertEquals(OmniCapability.UI_VERIFY_WEB, uiVerify.primaryCapability)
        assertEquals(OmniCapabilityRouter.TEST_QA_BOT_ID, uiVerify.suggestedBotId)
        assertFalse(uiVerify.allowAutoMerge)

        val review = OmniCapabilityRouter.route(
            "Bu pull request diff'ini güvenlik ve kırmızı çizgi açısından eleştirel incele",
            ctx,
        )
        assertEquals(OmniCapability.ADVERSARIAL_REVIEW, review.primaryCapability)
        assertTrue(review.readOnlyEnforced)
        assertFalse(review.allowAutoMerge)

        val council = OmniCapabilityRouter.route(
            "Konsey bu iki mimari yaklaşımı tartışıp karşılaştırsın",
            ctx,
        )
        assertEquals(OmniCapability.COUNCIL_DEBATE, council.primaryCapability)
        assertTrue(council.readOnlyEnforced)
        assertEquals(OmniCapabilityRouter.KONSEY_TARGET_ID, council.suggestedBotId)
        assertFalse(council.allowAutoMerge)

        val direct = OmniCapabilityRouter.route("Merhaba, nasılsın?", ctx)
        assertEquals(OmniCapability.DIRECT_CHAT, direct.primaryCapability)
        assertNull(direct.suggestedBotId)
        assertFalse(direct.allowAutoMerge)
    }

    @Test
    fun explicitUserOverridesAlwaysWinOverConflictingHeuristics() {
        val ctx = OmniRoutingContext(
            activeRepo = "Suarez1907/Tessera",
            hasVpsConfigured = true,
            knownBotHandles = mapOf("@ozelbot" to "bot-custom-1"),
        )

        val kodcuOverResearch = OmniCapabilityRouter.route(
            "@tessera @kodcu Son 30 günün Android dokümantasyonunu araştır, salt-okunur gibi görünse de kod yaz",
            ctx,
        )
        assertEquals(OmniCapability.CODE_BUILD_VPS, kodcuOverResearch.primaryCapability)
        assertEquals(OmniCapabilityRouter.KODCU_BOT_ID, kodcuOverResearch.suggestedBotId)
        assertEquals("@kodcu", kodcuOverResearch.explicitOverrideTag)
        assertEquals(1.0, kodcuOverResearch.confidence, 0.0001)

        val researcherOverCode = OmniCapabilityRouter.route(
            "@researcher MainActivity.kt dosyasını değiştir, commit at ve PR aç",
            ctx,
        )
        assertEquals(OmniCapability.RESEARCH_READ_ONLY, researcherOverCode.primaryCapability)
        assertTrue(researcherOverCode.readOnlyEnforced)
        assertEquals(OmniCapabilityRouter.RESEARCHER_BOT_ID, researcherOverCode.suggestedBotId)
        assertEquals("@researcher", researcherOverCode.explicitOverrideTag)
        assertEquals(1.0, researcherOverCode.confidence, 0.0001)

        val konseyOverride = OmniCapabilityRouter.route("@konsey butonu mavi yap ve PR aç", ctx)
        assertEquals(OmniCapability.COUNCIL_DEBATE, konseyOverride.primaryCapability)
        assertTrue(konseyOverride.readOnlyEnforced)
        assertEquals("@konsey", konseyOverride.explicitOverrideTag)

        val playwrightOverride = OmniCapabilityRouter.route("@playwright login ekranını kontrol et", ctx)
        assertEquals(OmniCapability.UI_VERIFY_WEB, playwrightOverride.primaryCapability)
        assertEquals("@playwright", playwrightOverride.explicitOverrideTag)

        val reviewOverride = OmniCapabilityRouter.route("@review Bu değişikliği denetle", ctx)
        assertEquals(OmniCapability.ADVERSARIAL_REVIEW, reviewOverride.primaryCapability)
        assertTrue(reviewOverride.readOnlyEnforced)
        assertEquals("@review", reviewOverride.explicitOverrideTag)

        val customBotOverride = OmniCapabilityRouter.route("@ozelbot yeni akış oluştur", ctx)
        assertEquals("bot-custom-1", customBotOverride.suggestedBotId)
        assertEquals("@ozelbot", customBotOverride.explicitOverrideTag)

        // Email address MUST NOT trigger an @kodcu override.
        val emailNotOverride = OmniCapabilityRouter.route(
            "dev@kodcu.com için literatür araştırması yap, değişiklik yapma",
            ctx,
        )
        assertEquals(OmniCapability.RESEARCH_READ_ONLY, emailNotOverride.primaryCapability)
        assertNull(emailNotOverride.explicitOverrideTag)
        assertFalse(OmniCapabilityRouter.hasOmniTrigger("user@tessera.io hakkında araştırma yap"))
        assertTrue(OmniCapabilityRouter.hasOmniTrigger("@tessera merhaba"))
    }

    @Test
    fun routingIsBitwiseDeterministicAcrossRepeatedInvocations() {
        val prompts = listOf(
            "@tessera ChatScreen.kt düzelt ve PR aç",
            "Son 30 günün Android Compose yeniliklerini araştır",
            "Playwright ile web UI ekranını doğrula",
            "Bu diff'i eleştirel incele ve risk analizi yap",
            "Çoklu model tartışması ile mimari karar üret",
            "Teşekkürler, tamam",
        )
        val ctx = OmniRoutingContext(activeRepo = "Suarez1907/Tessera", hasVpsConfigured = true)
        prompts.forEach { prompt ->
            val baseline = OmniCapabilityRouter.route(prompt, ctx)
            repeat(100) {
                assertEquals(baseline, OmniCapabilityRouter.route(prompt, ctx))
            }
        }
    }

    @Test
    fun readOnlyAndAutoMergeInvariantsAreStrictlyEnforced() {
        val matrix = RoleRoutingMatrix(
            mapOf(
                AgentRole.ARCHITECT to RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-4-6", locked = true),
                AgentRole.IMPLEMENTER to RoleEndpointBinding(Provider.QWEN, "qwen3-coder-plus", locked = true),
            ),
        )
        val ctx = OmniRoutingContext(
            activeRepo = "Suarez1907/Tessera",
            roleRoutingMatrix = matrix,
            lockedBotIds = setOf(OmniCapabilityRouter.KODCU_BOT_ID),
        )

        val research = OmniCapabilityRouter.route("Dokümantasyonu araştır", ctx)
        assertTrue(research.readOnlyEnforced)
        assertFalse(research.allowAutoMerge)

        val code = OmniCapabilityRouter.route("Yeni özellik ekle ve PR aç", ctx)
        assertTrue(code.lockedBindingPreserved)
        assertFalse(code.allowAutoMerge)
        // Matrix remains untouched.
        assertEquals("claude-opus-4-6", matrix.bindingFor(AgentRole.ARCHITECT)?.modelId)
        assertTrue(matrix.isLocked(AgentRole.ARCHITECT))
        assertTrue(matrix.isLocked(AgentRole.IMPLEMENTER))

        // Constructing illegal decision throws immediately.
        var threwReadOnly = false
        try {
            OmniRoutingDecision(
                primaryCapability = OmniCapability.RESEARCH_READ_ONLY,
                confidence = 0.9,
                reason = "illegal",
                suggestedBotId = OmniCapabilityRouter.RESEARCHER_BOT_ID,
                readOnlyEnforced = false,
                fallbackCapability = OmniCapability.DIRECT_CHAT,
            )
        } catch (_: IllegalArgumentException) {
            threwReadOnly = true
        }
        assertTrue(threwReadOnly)

        var threwAutoMerge = false
        try {
            OmniRoutingDecision(
                primaryCapability = OmniCapability.CODE_BUILD_VPS,
                confidence = 0.9,
                reason = "illegal",
                suggestedBotId = OmniCapabilityRouter.KODCU_BOT_ID,
                readOnlyEnforced = false,
                fallbackCapability = OmniCapability.DIRECT_CHAT,
                allowAutoMerge = true,
            )
        } catch (_: IllegalArgumentException) {
            threwAutoMerge = true
        }
        assertTrue(threwAutoMerge)
    }

    @Test
    fun omniRoutingMetadataIsAppendOnlyAndNeverInvalidatesKvCachePrefix() {
        val systemMsg = JSONObject().put("role", "system").put("content", "STATIC_IMMUTABLE_PREFIX")
        val firstUser = JSONObject().put("role", "user").put("content", "Başlangıç görevi")
        val tools = JSONArray().put(
            JSONObject().put("type", "function").put("function", JSONObject().put("name", "read_file")),
        )
        val prefix = ImmutablePrefix.of("STATIC_IMMUTABLE_PREFIX", tools)
        val tail = AppendOnlyTail.of(listOf(systemMsg, firstUser))
        val initialSha = tail.prefixSha256

        val prompts = listOf(
            "Son 30 günün Android yeniliklerini araştır",
            "ChatScreen.kt dosyasını güncelle ve PR aç",
            "Playwright ile web UI doğrula",
            "Diff'i eleştirel incele",
            "Konsey bu seçimi tartışsın",
            "Teşekkürler",
        )

        prompts.forEachIndexed { idx, prompt ->
            val decision = OmniCapabilityRouter.route(prompt)
            OmniRoutingMetadata.appendDecisionTurnToTail(tail, decision, idx + 1, prompt)
            val json = OmniRoutingMetadata.toCanonicalTurnMetadataJson(decision, idx + 1)
            assertEquals(json, OmniRoutingMetadata.toCanonicalTurnMetadataJson(decision, idx + 1))
            assertTrue(tail.verify().ok)
            assertEquals(initialSha, tail.prefixSha256)
            assertEquals("STATIC_IMMUTABLE_PREFIX", tail[0].getString("content"))
            assertEquals("Başlangıç görevi", tail[1].getString("content"))
        }
        assertEquals(prefix.sha256, ImmutablePrefix.of("STATIC_IMMUTABLE_PREFIX", tools).sha256)
        assertEquals(2 + prompts.size, tail.size)
    }

    @Test
    fun messageJsonRoundTripsOmniRouteInfoAndPreservesLegacyRouteFormat() {
        val decision = OmniCapabilityRouter.route("@kodcu ChatScreen.kt düzelt")
        val routeMsg = OmniRoutingMetadata.toRouteInfo(decision)
        val encoded = MessageJson.encode(routeMsg)
        val decoded = MessageJson.decode(encoded) as ChatMessage.RouteInfo

        assertEquals(routeMsg, decoded)
        val restored = OmniRoutingMetadata.fromRouteInfo(decoded)
        assertNotNull(restored)
        assertEquals(OmniCapability.CODE_BUILD_VPS, restored!!.primaryCapability)
        assertEquals(OmniCapabilityRouter.KODCU_BOT_ID, restored.suggestedBotId)
        assertEquals("@kodcu", restored.explicitOverrideTag)
        assertFalse(restored.allowAutoMerge)

        // Legacy RouteInfo without Omni fields still decodes cleanly.
        val legacyJson = JSONObject()
            .put("t", "route")
            .put("text", "Yerel Kural → Basit Düzenleme")
            .put("route", "SIMPLE_EDIT")
            .put("ov", true)
        val legacyDecoded = MessageJson.decode(legacyJson) as ChatMessage.RouteInfo
        assertNull(legacyDecoded.omniCapability)
        assertNull(OmniRoutingMetadata.fromRouteInfo(legacyDecoded))
        assertEquals(CanonicalJson.write(encoded), CanonicalJson.write(MessageJson.encode(decoded)))
    }

    @Test
    fun shortFollowUpContinuesAnOpenTask() {
        val open = OmniCapabilityRouter.route("durum ne", OmniRoutingContext(openTask = true))
        assertEquals(OmniCapability.CODE_BUILD_VPS, open.primaryCapability)
        val closed = OmniCapabilityRouter.route("durum ne", OmniRoutingContext(openTask = false))
        assertEquals(OmniCapability.DIRECT_CHAT, closed.primaryCapability)
    }
}
