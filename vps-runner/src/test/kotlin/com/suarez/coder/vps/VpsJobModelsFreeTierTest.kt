package com.suarez.coder.vps

import com.suarez.coder.cost.FreePoolEndpoint
import com.suarez.coder.cost.FreeTierPoolRouter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Free Tier Modu sunucu-tel sözleşmesi: geriye uyumlu varsayılanlar, havuz ayrıştırma,
 * sır temizliği ve sert ücretsiz guard'ın `:core` yönlendiricisiyle uyumu.
 */
class VpsJobModelsFreeTierTest {
    private fun specJson(extra: JSONObject.() -> Unit = {}): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("newBranch", "feat/free-tier-proactive-pool-mode")
            .put("prompt", "görev")
            .apply(extra)

    @Test
    fun freeTierModeDefaultsOffForBackwardCompatibility() {
        val spec = VpsJobSpec.fromJson(specJson(), jobId = "job-1")
        assertFalse(spec.freeTierMode)
        assertTrue(spec.freeTierPool.isEmpty())
    }

    @Test
    fun freeTierModeAndPoolAreParsed() {
        val pool =
            org.json
                .JSONArray()
                .put(
                    JSONObject()
                        .put("id", "nim")
                        .put("provider", "NVIDIA_NIM")
                        .put("model", "meta-llama/llama-4-maverick")
                        .put("baseUrl", "https://integrate.api.nvidia.com/v1/")
                        .put("apiKey", "sk-nim")
                        .put("rpmLimit", 15)
                        .put("tpmLimit", 60000)
                        .put("priority", 1),
                ).put(
                    JSONObject()
                        .put("id", "or-free")
                        .put("provider", "OPENROUTER")
                        .put("model", "qwen/qwen3-coder:free")
                        .put("baseUrl", "https://openrouter.ai/api/v1")
                        .put("apiKey", "sk-or"),
                )
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("freeTierMode", true)
                    put("freeTierPool", pool)
                },
                jobId = "job-2",
            )
        assertTrue(spec.freeTierMode)
        assertEquals(2, spec.freeTierPool.size)
        val nim = spec.freeTierPool.first { it.id == "nim" }
        assertEquals("NVIDIA_NIM", nim.provider)
        assertEquals("https://integrate.api.nvidia.com/v1", nim.baseUrl)
        assertEquals(15, nim.rpmLimit)
    }

    @Test
    fun malformedPoolStringYieldsEmptyList() {
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("freeTierMode", true)
                    put("freeTierPool", "{bozuk")
                },
                jobId = "job-3",
            )
        assertTrue(spec.freeTierPool.isEmpty())
    }

    @Test
    fun wipeSecretsClearsPoolApiKeys() {
        val pool =
            org.json
                .JSONArray()
                .put(
                    JSONObject()
                        .put("id", "a")
                        .put("provider", "GEMINI")
                        .put("model", "gemini-2.5-flash")
                        .put("apiKey", "sk-a"),
                ).put(
                    JSONObject()
                        .put("id", "b")
                        .put("provider", "CUSTOM_FREE")
                        .put("model", "llama")
                        .put("apiKey", "sk-b"),
                )
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("freeTierMode", true)
                    put("freeTierPool", pool)
                    put("apiKey", "sk-top")
                    put("githubToken", "gh-top")
                },
                jobId = "job-4",
                envProvider = { null },
            )
        assertTrue(spec.freeTierPool.all { it.apiKey.isNotBlank() })
        spec.wipeSecrets()
        assertTrue(spec.freeTierPool.all { it.apiKey.isEmpty() })
        assertEquals("", spec.apiKey)
        assertEquals("", spec.githubToken)
    }

    @Test
    fun coreRouterHardExcludesPaidProvidersFromParsedPool() {
        val pool =
            org.json
                .JSONArray()
                .put(JSONObject().put("id", "paid").put("provider", "AZURE_AI").put("model", "gpt-4"))
                .put(JSONObject().put("id", "free").put("provider", "NVIDIA_NIM").put("model", "llama"))
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("freeTierMode", true)
                    put("freeTierPool", pool)
                },
                jobId = "job-5",
            )
        val router =
            FreeTierPoolRouter(
                spec.freeTierPool.map {
                    FreePoolEndpoint(
                        id = it.id,
                        label = it.label,
                        provider = it.provider,
                        model = it.model,
                        baseUrl = it.baseUrl,
                        apiKey = it.apiKey,
                        rpmLimit = it.rpmLimit,
                        tpmLimit = it.tpmLimit,
                        priority = it.priority,
                        enabled = it.enabled,
                    )
                },
            )
        assertEquals(listOf("free"), router.rotationOrder().map { it.id })
        assertEquals(listOf("paid"), router.rejectedEndpoints().map { it.id })
        assertEquals("free", router.select()!!.endpoint.id)
    }

    @Test
    fun amdTokenLabFreePoolAndBindingDefaultBaseUrlAreSupported() {
        val pool =
            org.json
                .JSONArray()
                .put(
                    JSONObject()
                        .put("id", "amd")
                        .put("provider", "AMD_TOKENLAB")
                        .put("model", "DeepSeek-V4.1-Flash")
                        .put("apiKey", "amd-secret"),
                )
        val bindings =
            JSONObject().put(
                "worker",
                JSONObject()
                    .put("provider", "amd_tokenlab")
                    .put("model", "Gemma-4-31B-IT")
                    .put("apiKey", "amd-secret"),
            )
        val spec =
            VpsJobSpec.fromJson(
                specJson {
                    put("freeTierMode", true)
                    put("freeTierPool", pool)
                    put("modelBindings", bindings)
                },
                jobId = "job-amd",
            )
        assertEquals(1, spec.freeTierPool.size)
        assertEquals("https://api.tokenlab.amd.com/v1", spec.freeTierPool[0].baseUrl)
        val worker = spec.bindings.first { it.role == "worker" }
        assertEquals("amd_tokenlab", worker.provider)
        assertEquals("https://api.tokenlab.amd.com/v1", worker.baseUrl)
        assertTrue(FreeTierPoolRouter.isAllowedInFreeTier(spec.freeTierPool[0].provider, spec.freeTierPool[0].model))
    }
}
