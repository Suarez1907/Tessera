package com.suarez.coder.vps.harness

import com.suarez.coder.vps.VpsJobSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HarnessFlagOverridesTest {
    private val noEnv: (String) -> String? = { null }

    private fun envOf(vararg pairs: Pair<String, String?>): (String) -> String? {
        val map = pairs.toMap()
        return { map[it] }
    }

    @Test
    fun `override wins over env and default`() {
        val o = HarnessFlagOverrides(mapOf("A_FLAG" to true))
        assertTrue(o.isEnabled("A_FLAG", envOf("A_FLAG" to "false"), defaultValue = false))
        assertTrue(o.isEnabled("A_FLAG", envOf(), defaultValue = false))
        val off = HarnessFlagOverrides(mapOf("B_FLAG" to false))
        assertFalse(off.isEnabled("B_FLAG", envOf("B_FLAG" to "true"), defaultValue = true))
    }

    @Test
    fun `override match is case-insensitive and trimmed`() {
        val o = HarnessFlagOverrides(mapOf("  my_flag " to true))
        assertTrue(o.isEnabled("MY_FLAG", envOf(), defaultValue = false))
        assertTrue(o.isEnabled("my_flag", envOf(), defaultValue = false))
    }

    @Test
    fun `wrap serves overrides as on or off and falls back to the base lookup`() {
        val base = envOf("A_FLAG" to "off", "B_FLAG" to "on", "C_FLAG" to "maybe")
        val wrapped = HarnessFlagOverrides(mapOf("A_FLAG" to true, "  b_flag " to false)).wrap(base)
        assertEquals("on", wrapped("A_FLAG"))
        assertEquals("off", wrapped("B_FLAG"))
        assertEquals("off", wrapped("b_flag"))
        // No override for C_FLAG: the base value comes back untouched.
        assertEquals("maybe", wrapped("C_FLAG"))
        assertEquals(null, wrapped("NOT_SET"))
        // The wrapped lookup keeps the normal isEnabled semantics for overridden keys.
        assertTrue(HarnessFlagOverrides(mapOf("A_FLAG" to true)).wrap(base).let { HarnessFlagOverrides.EMPTY.isEnabled("A_FLAG", it) })
        assertFalse(HarnessFlagOverrides(mapOf("B_FLAG" to false)).wrap(base).let { HarnessFlagOverrides.EMPTY.isEnabled("B_FLAG", it) })
        assertEquals(null, HarnessFlagOverrides.EMPTY.wrap(noEnv)("A_FLAG"))
    }

    @Test
    fun `env fallback parses true and false words`() {
        val o = HarnessFlagOverrides.EMPTY
        assertTrue(o.isEnabled("F", envOf("F" to "true")))
        assertTrue(o.isEnabled("F", envOf("F" to "1")))
        assertTrue(o.isEnabled("F", envOf("F" to "ON")))
        assertTrue(o.isEnabled("F", envOf("F" to " yes ")))
        assertFalse(o.isEnabled("F", envOf("F" to "false")))
        assertFalse(o.isEnabled("F", envOf("F" to "0")))
        assertFalse(o.isEnabled("F", envOf("F" to "Off")))
        assertFalse(o.isEnabled("F", envOf("F" to "NO")))
    }

    @Test
    fun `blank or unknown env falls back to default`() {
        val o = HarnessFlagOverrides.EMPTY
        assertTrue(o.isEnabled("F", envOf("F" to ""), defaultValue = true))
        assertTrue(o.isEnabled("F", envOf("F" to "maybe"), defaultValue = true))
        assertFalse(o.isEnabled("F", envOf("F" to null), defaultValue = false))
        assertFalse(o.isEnabled("F", envOf(), defaultValue = false))
    }

    @Test
    fun `fromJson accepts booleans and string words, ignores junk`() {
        val json =
            JSONObject()
                .put("a", true)
                .put("b", false)
                .put("c", "on")
                .put("d", "OFF")
                .put("e", 42)
                .put("f", "garbage")
                .put("  ", true)
        val o = HarnessFlagOverrides.fromJson(json)
        assertTrue(o.isEnabled("a", envOf()))
        assertFalse(o.isEnabled("b", envOf()))
        assertTrue(o.isEnabled("c", envOf()))
        assertFalse(o.isEnabled("d", envOf()))
        assertFalse(o.isEnabled("e", envOf(), defaultValue = false))
        assertFalse(o.isEnabled("f", envOf(), defaultValue = false))
    }

    @Test
    fun `fromJson is fail-open on null and junk`() {
        assertEquals(HarnessFlagOverrides.EMPTY.toJson().length(), HarnessFlagOverrides.fromJson(null).toJson().length())
        assertFalse(HarnessFlagOverrides.fromJson(null).isEnabled("X", envOf()))
        val junk = JSONObject().put("x", JSONObject().put("nested", true))
        assertFalse(HarnessFlagOverrides.fromJson(junk).isEnabled("x", envOf()))
    }

    @Test
    fun `toJson round-trips through fromJson`() {
        val original = HarnessFlagOverrides(mapOf("A" to true, "B" to false))
        val restored = HarnessFlagOverrides.fromJson(original.toJson())
        assertTrue(restored.isEnabled("A", envOf()))
        assertFalse(restored.isEnabled("B", envOf()))
        assertEquals(original.toJson().toString(), restored.toJson().toString())
    }

    @Test
    fun `VpsJobSpec round-trips harnessFlags and stays backward compatible`() {
        val spec =
            VpsJobSpec(
                repo = "o/r",
                baseBranch = "main",
                newBranch = "feat/x",
                prompt = "p",
                harnessFlags = mapOf("A_FLAG" to true, "B_FLAG" to false),
            )
        val json = spec.toJson()
        assertTrue(json.has("harnessFlags"))
        val restored = VpsJobSpec.fromJson(json, "job-p25b-test", noEnv)
        assertEquals(spec.harnessFlags, restored.harnessFlags)

        // Old payloads without the key keep the empty default.
        val legacy =
            VpsJobSpec(
                repo = "o/r",
                baseBranch = "main",
                newBranch = "feat/x",
                prompt = "p",
            )
        assertEquals(emptyMap<String, Boolean>(), legacy.harnessFlags)
        assertFalse(legacy.toJson().has("harnessFlags"))
    }
}
