package com.suarez.coder.prompt

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Değişmez önek sözleşmesi: kanonik JSON, sıralı tool şemaları, append-only kuyruk ve
 * cached-token oranı raporlaması. KV-cache önekinin bayt bazında sabit kalmasını denetler.
 */
class ImmutablePrefixContractTest {
    @Test
    fun canonicalJsonSortsObjectKeysRecursivelyAndIsByteStable() {
        val a = JSONObject().put("z", 1).put("a", JSONObject().put("y", 2).put("b", 3))
        val b = JSONObject().put("a", JSONObject().put("b", 3).put("y", 2)).put("z", 1)
        assertEquals(CanonicalJson.write(a), CanonicalJson.write(b))
        assertEquals("""{"a":{"b":3,"y":2},"z":1}""", CanonicalJson.write(a))
        // Dizi sırası korunur (tool sırası çağıran tarafından sabitlenir).
        val arr = JSONArray().put("c").put("a").put("b")
        assertEquals("""["c","a","b"]""", CanonicalJson.write(arr))
    }

    @Test
    fun toolSchemasAreSortedByNameRegardlessOfInputOrder() {
        fun tool(name: String) =
            JSONObject()
                .put("type", "function")
                .put("function", JSONObject().put("name", name).put("description", "d"))
        val forward = listOf(tool("read_file"), tool("apply_patch"), tool("write_file"))
        val reverse = forward.reversed()
        assertEquals(CanonicalJson.writeSortedToolSchemas(forward), CanonicalJson.writeSortedToolSchemas(reverse))
        val canonical = CanonicalJson.writeSortedToolSchemas(forward)
        assertTrue(canonical.indexOf("apply_patch") < canonical.indexOf("read_file"))
        assertTrue(canonical.indexOf("read_file") < canonical.indexOf("write_file"))
    }

    @Test
    fun immutablePrefixShaIsStableAcrossTurnsAndChangesOnlyWhenContentChanges() {
        val tools = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", "read_file")))
        val t1 = ImmutablePrefix.of("STATIC", tools)
        val t5 = ImmutablePrefix.of("STATIC", tools)
        val t10 = ImmutablePrefix.of("STATIC", tools)
        assertEquals(t1.sha256, t5.sha256)
        assertEquals(t1.sha256, t10.sha256)
        assertEquals(t1.systemText, t10.systemText)
        val changed = ImmutablePrefix.of("STATIC2", tools)
        assertNotEquals(t1.sha256, changed.sha256)
    }

    @Test
    fun appendOnlyTailKeepsPrefixBytesIdenticalAcrossTenTurns() {
        val system = JSONObject().put("role", "system").put("content", "STATIC PREFIX")
        val firstUser = JSONObject().put("role", "user").put("content", "Görev: X")
        val tail = AppendOnlyTail.of(listOf(system, firstUser))
        val prefixSha = tail.prefixSha256
        assertEquals(2, tail.prefixCount)
        for (turn in 1..10) {
            tail += JSONObject().put("role", "assistant").put("content", "tur $turn")
            tail += JSONObject().put("role", "tool").put("tool_call_id", "c$turn").put("content", "out $turn")
            val report = tail.verify()
            assertTrue("tur $turn önek ihlali: ${report.violations}", report.ok)
            assertEquals(prefixSha, tail.prefixSha256)
            assertEquals("STATIC PREFIX", tail[0].getString("content"))
            assertEquals("Görev: X", tail[1].getString("content"))
        }
        assertEquals(22, tail.size)
    }

    @Test
    fun appendOnlyTailDetectsPrefixMutation() {
        val tail = AppendOnlyTail.of(listOf(JSONObject().put("role", "system").put("content", "A")))
        // Önek mesajını yerinde değiştirmeye çalışmak (kopya üzerinden) ihlal olarak yakalanır.
        val mutated = JSONObject().put("role", "system").put("content", "B")
        val report = PrefixInvariants.verify(listOf(JSONObject().put("role", "system").put("content", "A").toString()), listOf(mutated))
        assertFalse(report.ok)
        assertTrue(report.violations.any { it.contains("bayt değişimi") })
        assertTrue(tail.verify().ok)
    }

    @Test
    fun dynamicTurnTailMessageCarriesTurnNumberInTailOnly() {
        val msg = AppendOnlyTail.buildDynamicTurnTailMessage(5, "exit=1\nhata")
        assertEquals("user", msg.getString("role"))
        assertTrue(msg.getString("content").contains("tur #5"))
        assertTrue(msg.getString("content").contains("exit=1"))
    }

    @Test
    fun cacheRatioIsSafeForZeroNegativeAndOverflowInputs() {
        assertEquals(0.0, PrefixInvariants.cacheRatio(100, 0), 0.0)
        assertEquals(0.0, PrefixInvariants.cacheRatio(100, -5), 0.0)
        assertEquals(0.0, PrefixInvariants.cacheRatio(-10, 100), 0.0)
        assertEquals(0.5, PrefixInvariants.cacheRatio(50, 100), 1e-9)
        assertEquals(1.0, PrefixInvariants.cacheRatio(500, 100), 1e-9) // clamp
        assertEquals(0L, PrefixInvariants.cachePercent(100, 0))
        assertEquals(86L, PrefixInvariants.cachePercent(13_800, 16_000))
        assertFalse(PrefixInvariants.cacheRatio(1, 3).isNaN())
    }

    @Test
    fun jobStartSnapshotIsFrozenAndDeterministic() {
        val a = JobStartSnapshot.capture("STATIC", "INSTALLED_TOOLKIT_SUMMARY\ntools: a,b", "[NPU]")
        val b = JobStartSnapshot.capture("STATIC", "INSTALLED_TOOLKIT_SUMMARY\ntools: a,b", "[NPU]")
        assertEquals(a.sha256, b.sha256)
        assertEquals(a, b)
    }
}
