package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-1: `allowAutoMerge` güvenli varsayılanı.
 *
 * Tüm job request/config modellerinde ve deserializasyon yollarında varsayılan `false`'tur;
 * oto-merge'ü yalnızca literal JSON boolean `true` etkinleştirebilir. String `"true"`, sayı `1`
 * gibi gevşek dönüşümler (org.json `optBoolean` coercion) asla `true` üretemez. `blockMain`
 * değişmez şekilde `true` kalır ve `effectiveAllowAutoMerge()` readOnly/evalOnly işlerde
 * daima `false`'tur.
 */
class VpsJobModelsTest {
    private val noEnv: (String) -> String? = { null }

    private fun baseBody(): JSONObject =
        JSONObject()
            .put("repo", "Suarez1907/coder")
            .put("baseBranch", "main")
            .put("newBranch", "feat/vps-models-test")
            .put("prompt", "test işi")

    private fun spec(json: JSONObject): VpsJobSpec = VpsJobSpec.fromJson(json, "job-models-test1", noEnv)

    @Test
    fun alanYoksa_allowAutoMerge_false() {
        val s = spec(baseBody())
        assertFalse("fromJson varsayılanı false olmalı", s.allowAutoMerge)
        assertFalse(s.effectiveAllowAutoMerge())
        assertTrue("blockMain değişmez true", s.blockMain)
    }

    @Test
    fun constructorVarsayilani_false() {
        val s = VpsJobSpec(repo = "o/r", baseBranch = "main", newBranch = "feat/x", prompt = "p")
        assertFalse(s.allowAutoMerge)
        assertFalse(s.effectiveAllowAutoMerge())
        assertTrue(s.blockMain)
    }

    @Test
    fun nullDeger_false_a_duser() {
        assertFalse(spec(baseBody().put("allowAutoMerge", JSONObject.NULL)).allowAutoMerge)
        assertFalse(
            spec(baseBody().put("redLines", JSONObject().put("allowAutoMerge", JSONObject.NULL))).allowAutoMerge,
        )
    }

    @Test
    fun gevsekStringVeSayiDonusumu_reddedilir() {
        val loose: List<Any> = listOf("true", "TRUE", "True", "yes", 1, 2, 1.5)
        for (value in loose) {
            assertFalse(
                "top-level allowAutoMerge=$value false kalmalı",
                spec(baseBody().put("allowAutoMerge", value)).allowAutoMerge,
            )
            assertFalse(
                "redLines.allowAutoMerge=$value false kalmalı",
                spec(baseBody().put("redLines", JSONObject().put("allowAutoMerge", value))).allowAutoMerge,
            )
        }
    }

    @Test
    fun yalnizcaLiteralBooleanTrue_optInEdebilir() {
        assertTrue(spec(baseBody().put("allowAutoMerge", true)).allowAutoMerge)
        assertTrue(spec(baseBody().put("redLines", JSONObject().put("allowAutoMerge", true))).allowAutoMerge)
        assertFalse(spec(baseBody().put("allowAutoMerge", false)).allowAutoMerge)
    }

    @Test
    fun effectiveAllowAutoMerge_readOnlyVeEvalOnly_islerde_false() {
        val s = spec(baseBody().put("allowAutoMerge", true))
        assertTrue(s.effectiveAllowAutoMerge())
        assertFalse(s.copy(readOnly = true).effectiveAllowAutoMerge())
        assertFalse(s.copy(evalOnly = true).effectiveAllowAutoMerge())
    }

    @Test
    fun literalTrue_bile_blockMain_degistiremez() {
        val s = spec(baseBody().put("allowAutoMerge", true).put("redLines", JSONObject().put("allowAutoMerge", true)))
        assertTrue(s.blockMain)
        assertTrue(s.copy(allowAutoMerge = true).blockMain)
    }

    @Test
    fun evalVerifyCommand_3000karakterKorunur_5000karakterIse4000eKadarKesilir() {
        val long = "a".repeat(3000) + "b".repeat(2000)
        val kept = spec(baseBody().put("evalVerifyCommand", long)).evalVerifyCommand
        assertEquals(4000, kept.length)
        assertEquals(long.take(4000), kept)
        assertEquals("a".repeat(3000), spec(baseBody().put("evalVerifyCommand", "a".repeat(3000))).evalVerifyCommand)
    }
}
