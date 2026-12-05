package com.suarez.coder.llm

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder

class BedrockModelCatalogTest {

    @Test
    fun parseFoundationModels_keepsTextModelsAndDropsLegacy() {
        val body = """
            {
              "modelSummaries": [
                {
                  "modelId": "amazon.nova-pro-v1:0",
                  "outputModalities": ["TEXT"],
                  "modelLifecycle": {"status": "ACTIVE"}
                },
                {
                  "modelId": "amazon.titan-tg1-large",
                  "outputModalities": ["TEXT"],
                  "modelLifecycle": {"status": "LEGACY"}
                },
                {
                  "modelId": "amazon.titan-image-generator-v1",
                  "outputModalities": ["IMAGE"],
                  "modelLifecycle": {"status": "ACTIVE"}
                },
                {
                  "modelId": " amazon.nova-2-lite-v1:0 ",
                  "outputModalities": ["TEXT", "IMAGE"],
                  "modelLifecycle": {"status": "ACTIVE"}
                },
                {
                  "modelId": "anthropic.claude-sonnet-4-6",
                  "outputModalities": ["TEXT"]
                },
                {
                  "modelId": "amazon.nova-pro-v1:0",
                  "outputModalities": ["TEXT"],
                  "modelLifecycle": {"status": "ACTIVE"}
                },
                {
                  "modelId": "   ",
                  "outputModalities": ["TEXT"],
                  "modelLifecycle": {"status": "ACTIVE"}
                }
              ]
            }
        """.trimIndent()

        val ids = BedrockModelCatalog.parseFoundationModels(body)

        assertEquals(
            listOf(
                "amazon.nova-pro-v1:0",
                "amazon.nova-2-lite-v1:0",
                "anthropic.claude-sonnet-4-6",
            ),
            ids,
        )
        assertFalse(ids.any { it.contains("titan") })
    }

    @Test
    fun parseInferenceProfilesPage_keepsActiveIdsIncludingErgo() {
        val body = """
            {
              "inferenceProfileSummaries": [
                {"inferenceProfileId": "global.amazon.ergo-1.0", "status": "ACTIVE", "type": "SYSTEM_DEFINED"},
                {"inferenceProfileId": " us.amazon.ergo-1.0 ", "status": "ACTIVE"},
                {"inferenceProfileId": "us.anthropic.claude-sonnet-4-6-v1:0", "status": "LEGACY"},
                {"inferenceProfileId": "eu.amazon.retired", "status": "INACTIVE"}
              ],
              "nextToken": "page-2"
            }
        """.trimIndent()

        val page = BedrockModelCatalog.parseInferenceProfilesPage(body)

        assertEquals(listOf("global.amazon.ergo-1.0", "us.amazon.ergo-1.0"), page.ids)
        assertEquals("page-2", page.nextToken)
        assertTrue(page.ids.contains("global.amazon.ergo-1.0"))
    }

    @Test
    fun parseInferenceProfilesPage_blankNextTokenIsAbsent() {
        val page = BedrockModelCatalog.parseInferenceProfilesPage(
            """{"inferenceProfileSummaries":[{"inferenceProfileId":"global.amazon.ergo-1.0","status":"ACTIVE"}],"nextToken":"  "}""",
        )
        assertEquals(listOf("global.amazon.ergo-1.0"), page.ids)
        assertNull(page.nextToken)
    }

    @Test
    fun inferenceProfiles_followNextTokenUpToFivePagesAndDedup() = runBlocking {
        var calls = 0
        val ids = BedrockModelCatalog.collectInferenceProfiles(
            controlPlaneBase = "https://bedrock.us-east-1.amazonaws.com",
            apiKey = "bearer-key",
            get = { url, key ->
                assertEquals("bearer-key", key)
                assertTrue(url.startsWith("https://bedrock.us-east-1.amazonaws.com/inference-profiles?"))
                calls += 1
                val token = nextTokenOf(url)
                val page = if (token.isEmpty()) 1 else token.removePrefix("p").toInt()
                """
                {
                  "inferenceProfileSummaries": [
                    {"inferenceProfileId": "model-$page", "status": "ACTIVE"},
                    {"inferenceProfileId": "global.amazon.ergo-1.0", "status": "ACTIVE"},
                    {"inferenceProfileId": "skipped-$page", "status": "FAILED"}
                  ],
                  "nextToken": "p${page + 1}"
                }
                """.trimIndent()
            },
        )

        assertEquals(BedrockModelCatalog.MAX_INFERENCE_PROFILE_PAGES, calls)
        assertEquals(
            listOf(
                "model-1",
                "global.amazon.ergo-1.0",
                "model-2",
                "model-3",
                "model-4",
                "model-5",
            ),
            ids,
        )
        assertEquals(1, ids.count { it == "global.amazon.ergo-1.0" })
    }

    @Test
    fun fetch_keepsTheOtherEndpointWhenOneFails() = runBlocking {
        val discovery = BedrockModelCatalog.fetch(
            region = "eu-central-1",
            apiKey = "k",
            controlPlaneBase = "https://bedrock.eu-central-1.amazonaws.com",
            get = { url, _ ->
                when {
                    url.endsWith("/foundation-models") -> throw java.io.IOException("foundation down")
                    url.contains("nextToken=") -> error("second page down")
                    else -> """
                        {
                          "inferenceProfileSummaries": [
                            {"inferenceProfileId": "global.amazon.ergo-1.0", "status": "ACTIVE"}
                          ],
                          "nextToken": "more"
                        }
                    """.trimIndent()
                }
            },
        )

        assertEquals(emptyList<String>(), discovery.foundationModelIds)
        assertEquals(listOf("global.amazon.ergo-1.0"), discovery.inferenceProfileIds)
    }

    @Test
    fun fetch_sendsBearerKeyAndReadsBothEndpoints() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"modelSummaries":[
                      {"modelId":"amazon.nova-2-lite-v1:0","outputModalities":["TEXT"],"modelLifecycle":{"status":"ACTIVE"}},
                      {"modelId":"old.legacy","outputModalities":["TEXT"],"modelLifecycle":{"status":"LEGACY"}}
                    ]}
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"inferenceProfileSummaries":[
                      {"inferenceProfileId":"global.amazon.ergo-1.0","status":"ACTIVE"}
                    ],"nextToken":"n2"}
                    """.trimIndent(),
                ),
            )
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """
                    {"inferenceProfileSummaries":[
                      {"inferenceProfileId":"global.amazon.ergo-1.0","status":"ACTIVE"},
                      {"inferenceProfileId":"us.amazon.ergo-1.0","status":"ACTIVE"}
                    ]}
                    """.trimIndent(),
                ),
            )

            val discovery = BedrockModelCatalog.fetch(
                region = "us-east-1",
                apiKey = "bedrock-bearer-key",
                controlPlaneBase = server.url("/").toString().trimEnd('/'),
            )

            val foundation = server.takeRequest()
            assertEquals("/foundation-models", foundation.path)
            assertEquals("GET", foundation.method)
            assertEquals("Bearer bedrock-bearer-key", foundation.getHeader("Authorization"))

            val page1 = server.takeRequest()
            assertTrue(page1.path!!.startsWith("/inference-profiles?"))
            assertFalse(page1.path!!.contains("nextToken"))
            assertEquals("Bearer bedrock-bearer-key", page1.getHeader("Authorization"))

            val page2 = server.takeRequest()
            assertTrue(page2.path!!.contains("nextToken=n2"))
            assertEquals("Bearer bedrock-bearer-key", page2.getHeader("Authorization"))

            assertEquals(listOf("amazon.nova-2-lite-v1:0"), discovery.foundationModelIds)
            assertEquals(listOf("global.amazon.ergo-1.0", "us.amazon.ergo-1.0"), discovery.inferenceProfileIds)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun merge_trimsAndDedupsMantleFoundationProfilesAndCurated() {
        val curated = ModelPresetRegistry.BEDROCK_CURATED_MODELS
        assertTrue(curated.contains("global.amazon.ergo-1.0"))
        assertTrue(curated.contains("us.amazon.ergo-1.0"))
        assertTrue(curated.contains("amazon.nova-2-lite-v1:0"))
        assertTrue(curated.contains("us.anthropic.claude-sonnet-4-6-v1:0"))
        assertTrue(curated.contains("us.anthropic.claude-opus-4-6-v1:0"))

        val merged = BedrockModelCatalog.merge(
            listOf(" mantle.model ", "", "global.amazon.ergo-1.0"),
            listOf("amazon.nova-2-lite-v1:0", "  mantle.model"),
            listOf("global.amazon.ergo-1.0", "us.amazon.ergo-1.0"),
            curated,
        )

        assertEquals("mantle.model", merged.first())
        assertEquals(1, merged.count { it == "global.amazon.ergo-1.0" })
        assertEquals(1, merged.count { it == "amazon.nova-2-lite-v1:0" })
        assertFalse(merged.any { it.isBlank() || it != it.trim() })
        assertTrue(merged.contains("us.anthropic.claude-opus-4-6-v1:0"))
    }

    @Test
    fun fetch_usesBedrockControlPlaneForTheResolvedRegion() = runBlocking {
        var foundationUrl = ""
        BedrockModelCatalog.fetch(
            region = "eu-west-1",
            apiKey = "k",
            get = { url, _ ->
                if (foundationUrl.isEmpty()) foundationUrl = url
                if (url.contains("/foundation-models")) """{"modelSummaries":[]}""" else """{"inferenceProfileSummaries":[]}"""
            },
        )
        assertEquals(
            "https://bedrock.eu-west-1.amazonaws.com/foundation-models",
            foundationUrl,
        )
    }

    @Test
    fun resolveRegion_readsMantleUrlAndDefaultsToUsEast1() {
        assertEquals("us-east-1", BedrockModelCatalog.resolveRegion(""))
        assertEquals("us-east-1", BedrockModelCatalog.resolveRegion("https://proxy.example.com/v1"))
        assertEquals(
            "eu-central-1",
            BedrockModelCatalog.resolveRegion("https://bedrock-mantle.eu-central-1.api.aws/v1"),
        )
        assertEquals(
            "ap-northeast-1",
            BedrockModelCatalog.resolveRegion("https://bedrock-runtime.ap-northeast-1.amazonaws.com/anthropic"),
        )
        assertEquals(
            "https://bedrock.us-east-1.amazonaws.com",
            BedrockModelCatalog.controlPlaneRoot("not a region"),
        )
        assertEquals(
            "https://bedrock.eu-west-1.amazonaws.com/foundation-models",
            BedrockModelCatalog.foundationModelsUrl(BedrockModelCatalog.controlPlaneRoot("EU-WEST-1")),
        )
    }

    private fun nextTokenOf(url: String): String {
        val raw = url.substringAfter("nextToken=", "")
        if (raw.isEmpty() || !url.contains("nextToken=")) return ""
        return URLDecoder.decode(raw.substringBefore("&"), Charsets.UTF_8.name())
    }
}
