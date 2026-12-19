package com.suarez.coder.vps

import com.suarez.coder.cost.FreeTierPoolRouter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P22a: AMD Token Lab profilleri Free Tier Modu'nda geçerli ücretsiz uç sayılmalı; ücretli sağlayıcılar
 * hiçbir zaman kullanılmamalı; ücretsiz uç kalmıyorsa iş (fail-closed) açık bir mesajla durmalı.
 */
class FreeTierEndpointResolverTest {
    private fun spec(extra: JSONObject.() -> Unit = {}): VpsJobSpec =
        VpsJobSpec.fromJson(
            JSONObject()
                .put("repo", "Suarez1907/Tessera")
                .put("baseBranch", "main")
                .put("newBranch", "feat/free-tier-amd")
                .put("prompt", "görev")
                .put("freeTierMode", true)
                .apply(extra),
            jobId = "job-p22a",
            envProvider = { null },
        )

    private fun pool(vararg entries: JSONObject): JSONArray = JSONArray().apply { entries.forEach { put(it) } }

    private fun amdEntry(
        id: String,
        provider: String = "AMD_TOKENLAB",
        model: String = "DeepSeek-V4.1-Flash",
        apiKey: String = "amd-secret",
        enabled: Boolean? = null,
    ): JSONObject =
        JSONObject()
            .put("id", id)
            .put("provider", provider)
            .put("model", model)
            .put("apiKey", apiKey)
            .apply { if (enabled != null) put("enabled", enabled) }

    private fun paidEntry(id: String = "paid") =
        JSONObject().put("id", id).put("provider", "AZURE_AI").put("model", "gpt-4").put("apiKey", "sk-paid")

    // ----------------------------------------------------------- explicit pool entries

    @Test
    fun amdTokenLabPoolEntryIsAcceptedAsFreeEndpoint() {
        val s = spec { put("freeTierPool", pool(amdEntry("amd-tokenlab"))) }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals(listOf("amd-tokenlab"), r.endpoints.map { it.id })
        assertEquals(FreeTierEndpointResolver.AMD_PROVIDER, r.endpoints[0].provider)
        assertEquals("https://api.tokenlab.amd.com/v1", r.endpoints[0].baseUrl)
        assertEquals(emptyList<String>(), r.droppedPaid)
    }

    @Test
    fun amdProfileNamesWithoutProviderAreRecognizedAsAmd() {
        // Profil adı (`amd-qwen4-35b`) provider alanında veya id'de olabilir; ikisi de AMD olarak tanınır.
        val byId =
            JSONObject()
                .put("id", "amd-qwen4-35b")
                .put("model", "Qwen4-35B")
                .put("apiKey", "amd-secret")
        val byProvider = amdEntry(id = "amd-gemma-4-31b", provider = "amd-gemma-4-31b", model = "Gemma-4-31B-IT")
        val s = spec { put("freeTierPool", pool(byId, byProvider)) }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals(listOf("amd-qwen4-35b", "amd-gemma-4-31b"), r.endpoints.map { it.id })
        assertTrue(r.endpoints.all { it.provider == FreeTierEndpointResolver.AMD_PROVIDER })
        assertTrue(r.endpoints.all { it.baseUrl == "https://api.tokenlab.amd.com/v1" })
    }

    @Test
    fun amdModelPrefixIsStrippedFromExplicitEntry() {
        val s = spec { put("freeTierPool", pool(amdEntry("a", model = "amd-tokenlab/Gemma-4-31B-IT"))) }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals("Gemma-4-31B-IT", r.endpoints.single().model)
    }

    @Test
    fun amdEntryWithoutModelNameIsSkippedWithReason() {
        val s = spec { put("freeTierPool", pool(amdEntry("amd-x", model = ""))) }
        val r = FreeTierEndpointResolver.resolve(s)
        assertTrue(r.endpoints.isEmpty())
        assertTrue(r.skipped.single().contains("model adı boş"))
    }

    @Test
    fun disabledAmdEntryIsSkippedNotRouted() {
        val s = spec { put("freeTierPool", pool(amdEntry("amd", enabled = false))) }
        val r = FreeTierEndpointResolver.resolve(s)
        assertTrue(r.endpoints.isEmpty())
        assertTrue(r.skipped.single().contains("devre dışı"))
    }

    // ----------------------------------------------------------- modelBindings / top-level model

    @Test
    fun amdWorkerBindingAloneCreatesFreeEndpointWithoutPoolEntries() {
        // Pool boş: AMD profili yalnızca modelBindings ile geliyor. Eskiden bu durum 0 sn'de hata veriyordu.
        val s =
            spec {
                put(
                    "modelBindings",
                    JSONObject().put(
                        "worker",
                        JSONObject()
                            .put("provider", "amd_tokenlab")
                            .put("model", "Gemma-4-31B-IT")
                            .put("apiKey", "amd-secret"),
                    ),
                )
            }
        val r = FreeTierEndpointResolver.resolve(s)
        val ep = r.endpoints.single()
        assertEquals("amd-binding-worker", ep.id)
        assertEquals("Gemma-4-31B-IT", ep.model)
        assertEquals("amd-secret", ep.apiKey)
        assertEquals("https://api.tokenlab.amd.com/v1", ep.baseUrl)
    }

    @Test
    fun bindingWithAmdModelPrefixAndBlankProviderIsRecognized() {
        val s =
            spec {
                put(
                    "modelBindings",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "architect")
                            .put("model", "tokenlab/DeepSeek-V4.1-Flash")
                            .put("apiKey", "amd-secret"),
                    ),
                )
            }
        val ep = FreeTierEndpointResolver.resolve(s).endpoints.single()
        assertEquals("DeepSeek-V4.1-Flash", ep.model)
        assertEquals(FreeTierEndpointResolver.AMD_PROVIDER, ep.provider)
    }

    @Test
    fun amdBindingWithoutApiKeyIsSkippedAndNamedInMessage() {
        val s =
            spec {
                put(
                    "modelBindings",
                    JSONObject().put(
                        "worker",
                        JSONObject().put("provider", "amd_tokenlab").put("model", "Gemma-4-31B-IT").put("apiKey", ""),
                    ),
                )
            }
        val r = FreeTierEndpointResolver.resolve(s)
        assertTrue(r.endpoints.isEmpty())
        val msg = r.noEndpointMessage()
        assertTrue(msg.startsWith("Free Tier Modu: geçerli ücretsiz uç nokta yapılandırılmadı;"))
        assertTrue(msg.contains("API anahtarı yok"))
    }

    @Test
    fun topLevelAmdModelWithKeyBecomesFreeEndpoint() {
        val s =
            spec {
                put("model", "amd_tokenlab/DeepSeek-V4.1-Flash")
                put("apiKey", "amd-secret")
            }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals(listOf("amd-top-level"), r.endpoints.map { it.id })
        assertEquals("DeepSeek-V4.1-Flash", r.endpoints.single().model)
    }

    @Test
    fun duplicateAmdBindingsWithSameKeyAndModelAreDeduplicated() {
        val binding =
            JSONObject()
                .put("provider", "amd_tokenlab")
                .put("model", "Gemma-4-31B-IT")
                .put("apiKey", "amd-secret")
        val s =
            spec {
                put("freeTierPool", pool(amdEntry("amd-pool", model = "Gemma-4-31B-IT", apiKey = "amd-secret")))
                put("modelBindings", JSONObject().put("worker", binding).put("planner", binding))
            }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals(listOf("amd-pool"), r.endpoints.map { it.id })
    }

    // ----------------------------------------------------------- fail-open / fallback

    @Test
    fun paidProvidersAreDroppedButAmdStillRunsFailOpen() {
        // Havuzda ücretli + AMD: ücretli düşürülür (kullanılmaz), AMD ile iş başlar; eskiden tüm iş reddediliyordu.
        val s =
            spec {
                put("freeTierPool", pool(paidEntry("paid"), amdEntry("amd-tokenlab")))
            }
        val r = FreeTierEndpointResolver.resolve(s)
        assertEquals(listOf("AZURE_AI/gpt-4"), r.droppedPaid)
        assertEquals(listOf("amd-tokenlab"), r.endpoints.map { it.id })
        val selection = FreeTierPoolRouter(r.endpoints.map { it.toCore() }).selectOrThrow()
        assertEquals("amd-tokenlab", selection.endpoint.id)
        assertEquals("AMD_TOKENLAB", selection.endpoint.provider)
    }

    @Test
    fun paidBindingNeverBecomesFreeEndpoint() {
        val s =
            spec {
                put(
                    "modelBindings",
                    JSONObject().put(
                        "worker",
                        JSONObject().put("provider", "deepseek").put("model", "deepseek-chat").put("apiKey", "sk-paid"),
                    ),
                )
            }
        val r = FreeTierEndpointResolver.resolve(s)
        assertTrue(r.endpoints.isEmpty())
        assertTrue(r.droppedPaid.isEmpty())
    }

    @Test
    fun emptyPoolAndNoAmdStillFailsClosedWithClearMessage() {
        val r = FreeTierEndpointResolver.resolve(spec())
        assertTrue(r.endpoints.isEmpty())
        assertTrue(r.noEndpointMessage().contains("geçerli ücretsiz uç nokta yapılandırılmadı"))
    }

    @Test
    fun onlyPaidPoolReportsRejectedProviderInMessage() {
        val r = FreeTierEndpointResolver.resolve(spec { put("freeTierPool", pool(paidEntry())) })
        assertTrue(r.endpoints.isEmpty())
        assertTrue(r.noEndpointMessage().contains("Reddedilen ücretli sağlayıcılar: AZURE_AI/gpt-4"))
    }

    @Test
    fun freeTierPoolJsonNullFallsBackToFreePoolAlias() {
        val s =
            VpsJobSpec.fromJson(
                JSONObject()
                    .put("repo", "Suarez1907/Tessera")
                    .put("baseBranch", "main")
                    .put("newBranch", "feat/x")
                    .put("prompt", "görev")
                    .put("freeTierMode", true)
                    .put("freeTierPool", JSONObject.NULL)
                    .put("freePool", pool(amdEntry("amd-alias"))),
                jobId = "job-null",
                envProvider = { null },
            )
        assertEquals(listOf("amd-alias"), s.freeTierPool.map { it.id })
    }

    @Test
    fun singleObjectPoolIsAcceptedAsOneEndpoint() {
        val s = spec { put("freeTierPool", amdEntry("amd-single")) }
        assertEquals(listOf("amd-single"), s.freeTierPool.map { it.id })
    }

    // ----------------------------------------------------------- provider recognition

    @Test
    fun providerRecognitionMatchesOnlyAmdFamily() {
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("AMD_TOKENLAB", ""))
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("amd-tokenlab", ""))
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("tokenlab", ""))
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("amd", ""))
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("", "amd_tokenlab/X"))
        assertTrue(FreeTierEndpointResolver.isAmdTokenLab("", "", "amd-qwen4-35b"))
        assertFalse(FreeTierEndpointResolver.isAmdTokenLab("NVIDIA_NIM", "amd_tokenlab/X"))
        assertFalse(FreeTierEndpointResolver.isAmdTokenLab("DEEPSEEK", "DeepSeek-V4.1-Flash"))
        assertFalse(FreeTierEndpointResolver.isAmdTokenLab("", "gpt-4", ""))
        assertFalse(FreeTierEndpointResolver.isAmdTokenLab("", "", ""))
    }

    @Test
    fun stripAmdModelPrefixHandlesAllSpellings() {
        assertEquals("X", FreeTierEndpointResolver.stripAmdModelPrefix("amd_tokenlab/X"))
        assertEquals("X", FreeTierEndpointResolver.stripAmdModelPrefix("AMD-TOKENLAB/X"))
        assertEquals("X", FreeTierEndpointResolver.stripAmdModelPrefix("tokenlab/X"))
        assertEquals("gpt-4", FreeTierEndpointResolver.stripAmdModelPrefix("gpt-4"))
    }

    @Test
    fun noEndpointMessageOmitsDetailsWhenNothingWasDropped() {
        val msg = FreeTierEndpointResolver.Resolution(emptyList(), emptyList(), emptyList()).noEndpointMessage()
        assertFalse(msg.contains("Reddedilen"))
        assertFalse(msg.contains("Atlanan"))
    }

    /** Test-only mirror of the runner's wire-to-core conversion (the runner's own helper is internal). */
    private fun VpsFreePoolEndpoint.toCore() =
        com.suarez.coder.cost.FreePoolEndpoint(
            id = id,
            label = label.ifBlank { id },
            provider = provider,
            model = model,
            baseUrl = baseUrl,
            apiKey = apiKey,
            rpmLimit = rpmLimit,
            tpmLimit = tpmLimit,
            priority = priority,
            enabled = enabled,
        )
}
