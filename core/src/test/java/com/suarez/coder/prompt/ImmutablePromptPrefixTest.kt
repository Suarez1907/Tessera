package com.suarez.coder.prompt

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Değişmez Önek (Immutable Prefix) katmanı sözleşmesi:
 * kanonik sıralı tool şemaları, deterministik SHA-256, temiz cached-token oranı ve
 * append-only dinamik kuyruk.
 */
class ImmutablePromptPrefixTest {

    private fun tool(name: String, required: List<String>): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put("description", "$name aracı")
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put("properties", JSONObject().put("path", JSONObject().put("type", "string")))
                        .put("required", JSONArray(required)),
                ),
        )

    @Test
    fun toolSchemasAreSortedByNameAndCanonicalized() {
        val input = JSONArray()
            .put(tool("write_file", listOf("path", "content")))
            .put(tool("apply_patch", listOf("patches", "path")))
            .put(tool("read_file", listOf("path")))

        val sorted = ImmutablePromptPrefix.sortedToolSchemas(input)
        val names = (0 until sorted.length()).map {
            sorted.getJSONObject(it).getJSONObject("function").getString("name")
        }
        assertEquals(listOf("apply_patch", "read_file", "write_file"), names)

        // required listeleri alfabetik sıralanır.
        val applyRequired = sorted.getJSONObject(0).getJSONObject("function")
            .getJSONObject("parameters").getJSONArray("required")
        assertEquals(listOf("patches", "path"), (0 until applyRequired.length()).map { applyRequired.getString(it) })

        // Kanonikleştirme deterministiktir: anahtarlar farklı sırada ekilse bile aynı bayt içeriği
        // üretilir (org.json HashMap iterasyonu aynı anahtar kümesi için sabittir → KV-cache öneki
        // turlar arasında bayt-bayt özdeş kalır).
        val reordered = JSONObject()
            .put("function", JSONObject()
                .put("parameters", JSONObject()
                    .put("required", JSONArray(listOf("path", "patches")))
                    .put("properties", JSONObject().put("path", JSONObject().put("type", "string")))
                    .put("type", "object"))
                .put("description", "apply_patch aracı")
                .put("name", "apply_patch"))
            .put("type", "function")
        assertEquals(
            ImmutablePromptPrefix.canonicalize(tool("apply_patch", listOf("patches", "path"))).toString(),
            ImmutablePromptPrefix.canonicalize(reordered).toString(),
        )

        // Tekrar çağrı bayt-bayt aynı çıktıyı üretir (deterministik).
        assertEquals(sorted.toString(), ImmutablePromptPrefix.sortedToolSchemas(input).toString())
    }

    @Test
    fun captureIsByteIdenticalForSameInputsAndHashStable() {
        val tools = JSONArray().put(tool("read_file", listOf("path")))
        val a = ImmutablePromptPrefix.capture("STATIC_PREFIX\n", "INSTALLED_TOOLKIT_SUMMARY\ntools: git", "[NPU]", tools)
        val b = ImmutablePromptPrefix.capture("STATIC_PREFIX\n", "INSTALLED_TOOLKIT_SUMMARY\ntools: git", "[NPU]", tools)
        assertEquals(a.staticPrefix, b.staticPrefix)
        assertEquals(a.prefixSha256, b.prefixSha256)
        assertEquals(a.toolSchemas.toString(), b.toolSchemas.toString())
        assertTrue(a.staticPrefix.contains("INSTALLED_TOOLKIT_SUMMARY"))
        assertEquals(64, a.prefixSha256.length)

        // Toolkit drift'i önek parmak izini değiştirir (iş başında dondurulmazsa cache bust).
        val drifted = ImmutablePromptPrefix.capture("STATIC_PREFIX\n", "INSTALLED_TOOLKIT_SUMMARY\ntools: git,gh", "[NPU]", tools)
        assertNotEquals(a.prefixSha256, drifted.prefixSha256)
    }

    @Test
    fun captureDoesNotDuplicateToolkitAlreadyInStaticPrefix() {
        val tools = JSONArray()
        val withMarker = ImmutablePromptPrefix.capture(
            "STATIC\nINSTALLED_TOOLKIT_SUMMARY\ntools: git\n", "INSTALLED_TOOLKIT_SUMMARY\ntools: git", "", tools,
        )
        assertEquals(1, Regex("INSTALLED_TOOLKIT_SUMMARY").findAll(withMarker.staticPrefix).count())
    }

    @Test
    fun cachedTokenRatioIsCleanAndClamped() {
        assertEquals(0L, PromptCacheMetrics.cachedTokenRatioPct(0L, 0L))
        assertEquals(0L, PromptCacheMetrics.cachedTokenRatioPct(500L, 0L))
        assertEquals(0L, PromptCacheMetrics.cachedTokenRatioPct(500L, -10L))
        assertEquals(0L, PromptCacheMetrics.cachedTokenRatioPct(-5L, 100L))
        assertEquals(60L, PromptCacheMetrics.cachedTokenRatioPct(1200L, 2000L))
        assertEquals(100L, PromptCacheMetrics.cachedTokenRatioPct(5000L, 2000L))
        assertEquals(75L, PromptCacheMetrics.cachedTokenRatioPct(1500L, 2000L))
    }

    @Test
    fun tailAppenderOnlyAppendsAndNeverMutatesEarlierMessages() {
        val tail = PromptTailAppender.of("system", "user-1")
        val systemRef = tail[0]
        tail += "assistant-1"
        tail.append("tool-1")
        tail += "user-2"

        assertEquals(5, tail.size)
        assertEquals(listOf("system", "user-1", "assistant-1", "tool-1", "user-2"), tail.snapshot())
        // Sistem mesajı (indeks 0) ve önceki mesajlar yerinde değişmez (referans eşitliği).
        assertTrue(systemRef === tail[0])
        assertEquals("user-1", tail[1])

        // snapshot bağımsız kopyadır; sonradan ekleme onu değiştirmez.
        val snap = tail.snapshot()
        tail += "user-3"
        assertEquals(5, snap.size)
        assertEquals(6, tail.size)
    }
}
