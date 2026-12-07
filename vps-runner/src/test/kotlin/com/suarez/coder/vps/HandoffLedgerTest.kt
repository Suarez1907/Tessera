package com.suarez.coder.vps

import com.suarez.coder.handoff.ModelHandoffPacket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** HandoffLedger birikimi, başarısız düzenleme kara listesi ve paket üretimi. */
class HandoffLedgerTest {
    private fun ledger() =
        HandoffLedger(
            goal = "Hello.kt düzelt",
            lockedConstraints = listOf("allowAutoMerge=false"),
        )

    @Test
    fun accumulatesTouchedFilesVerifiedFactsAndOpenFailures() {
        val l = ledger()
        l.recordTouch("Hello.kt", "write_file · tur #1")
        l.recordTouch("World.kt", "patch_file · tur #2")
        l.recordVerifiedFact("Gradle geçti · exit=0")
        l.recordOpenFailure("gradle", "e: Hello.kt:5: unresolved reference: world")
        val p = l.packet(nextAction = "devam")
        assertEquals(listOf("Hello.kt", "World.kt"), p.touchedFiles.map { it.path })
        assertTrue(p.verifiedFacts.contains("Gradle geçti · exit=0"))
        assertEquals(1, p.openFailures.size)
        assertEquals("gradle", p.openFailures[0].source)
    }

    @Test
    fun lastTouchSummaryWinsForSamePath() {
        val l = ledger()
        l.recordTouch("A.kt", "ilk")
        l.recordTouch("A.kt", "son")
        val p = l.packet("devam")
        assertEquals(1, p.touchedFiles.size)
        assertEquals("son", p.touchedFiles[0].summary)
    }

    @Test
    fun clearOpenFailuresRemovesOnlyMatchingSource() {
        val l = ledger()
        l.recordOpenFailure("gradle", "e: A.kt:1: hata")
        l.recordOpenFailure("critic", "[HIGH] A.kt: bulgu")
        l.clearOpenFailures("gradle")
        val p = l.packet("devam")
        assertEquals(1, p.openFailures.size)
        assertEquals("critic", p.openFailures[0].source)
    }

    @Test
    fun failedEditsAreBlacklistedAndSurfacedAsOpenFailures() {
        val l = ledger()
        l.recordFailedEdit("patch_file A.kt: old_block bulunamadı")
        assertTrue(l.isRepeatedFailedEdit("patch_file A.kt: old_block bulunamadı"))
        assertTrue(l.isRepeatedFailedEdit("tekrar deneme: patch_file A.kt: old_block bulunamadı"))
        assertFalse(l.isRepeatedFailedEdit("patch_file B.kt: bambaşka bir deneme"))
        val p = l.packet("devam")
        assertTrue(p.openFailures.any { it.source == "failed_edit" })
    }

    @Test
    fun packetRedactsSensitiveValuesAndHonorsCap() {
        val fakeToken = "ghp_" + "FakeLedgerToken1234567890"
        val l = HandoffLedger(goal = "token=$fakeToken ile bağlan")
        repeat(300) { l.recordTouch("dosya/$it.kt", "özet " + "x".repeat(400)) }
        val p = l.packet(nextAction = "devam", sensitiveValues = listOf(fakeToken))
        val json = p.toJson()
        assertFalse(json.contains(fakeToken))
        assertTrue(json.length <= ModelHandoffPacket.MAX_CHARS)
    }

    @Test
    fun packetIsDeterministicForSameState() {
        val l = ledger()
        l.recordTouch("B.kt", "b")
        l.recordTouch("A.kt", "a")
        l.recordOpenFailure("gradle", "e: A.kt:1: hata")
        assertEquals(l.packet("devam").toJson(), l.packet("devam").toJson())
    }
}
