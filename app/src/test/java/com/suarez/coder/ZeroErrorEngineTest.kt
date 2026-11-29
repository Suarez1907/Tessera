package com.suarez.coder

import com.suarez.coder.agent.ReadBeforeWriteGate
import com.suarez.coder.diff.FuzzyPatchRepairEngine
import com.suarez.coder.diff.SearchReplace
import com.suarez.coder.harness.AntiLoopCircuitBreaker
import com.suarez.coder.harness.SandboxPreflightCompileGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sıfır-hata küçük model motorunun 5 deterministik katmanı. Model çağrısı yok; hepsi \$0. */
class ZeroErrorEngineTest {

    // ---- Kademe 4: fuzzy yama onarımı ----

    @Test fun fuzzyRepairFindsRegionWhenIndentationDrifts() {
        val file = "fun a() {\n    println(1)\n}\n"
        val search = "fun a() {\nprintln(1)\n}"
        val r = FuzzyPatchRepairEngine.repair(file, search)
        assertNotNull(r)
        assertEquals(3, r!!.matched)
        assertTrue(r.search.contains("    println(1)"))
    }

    @Test fun fuzzyRepairRefusesAmbiguousOrWeakMatch() {
        val file = "a\nb\nc\nd\n"
        // İlk satır eşleşmiyor: onarım yok.
        assertNull(FuzzyPatchRepairEngine.repair(file, "x\ny"))
    }

    @Test fun repairedSearchAppliesThroughSearchReplace() {
        val file = "class A {\n    fun f() = 1\n}\n"
        val search = "class A {\nfun f() = 1\n}"
        val fixed = FuzzyPatchRepairEngine.repairAndApply(file, search, "class A {\n    fun f() = 2\n}\n")
        assertTrue(fixed is SearchReplace.Match.Ok)
        assertTrue((fixed as SearchReplace.Match.Ok).text.contains("fun f() = 2"))
    }

    // ---- Okunmamış dosya kapısı ----

    @Test fun unreadFileIsBlockedNewFileIsNot() {
        val gate = ReadBeforeWriteGate()
        val msg = gate.block("app/A.kt", exists = true)
        assertNotNull(msg)
        assertNull(gate.block("app/New.kt", exists = false))
        gate.markRead("app/A.kt")
        assertNull(gate.block("app/A.kt", exists = true))
        gate.reset()
        assertNotNull(gate.block("./app/A.kt", exists = true))
    }

    // ---- Anti-döngü kesicisi ----

    @Test fun sameCallRepeatedStopsTheRun() {
        val cb = AntiLoopCircuitBreaker(limit = 3)
        assertEquals(false, cb.observe("github_apply_diff", "{\"a\":1}").blocked)
        assertEquals(false, cb.observe("github_apply_diff", "{\"a\":1}").blocked)
        assertTrue(cb.observe("github_apply_diff", "{\"a\":1}").blocked)
        // Farklı çağrı sayacı sıfırlar.
        assertEquals(1, cb.observe("github_read_file", "{\"a\":1}").repeats)
        cb.reset()
        assertEquals(false, cb.observe("github_apply_diff", "{\"a\":1}").blocked)
    }

    // ---- Ön-derleme kapısı ----

    @Test fun preflightBlocksBrokenBracketsBeforeRemoteBuild() {
        val v = SandboxPreflightCompileGate.check(listOf(Triple("A.kt", "fun a() {}", "fun a() {")))
        assertTrue(v.blocked)
        assertNotNull(v.message())
        val ok = SandboxPreflightCompileGate.check(listOf(Triple("A.kt", "fun a() {}", "fun a() { println(1) }")))
        assertFalse(ok.blocked)
        assertEquals("", ok.message())
    }

    @Test fun preflightIgnoresDeletedFiles() {
        assertTrue(SandboxPreflightCompileGate.check(listOf(Triple("A.kt", "x", null))).findings.isEmpty())
    }
}
