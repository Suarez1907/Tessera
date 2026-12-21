package com.suarez.coder.vps

import com.suarez.coder.handoff.HandoffRedactor
import com.suarez.coder.handoff.HandoffRenderer
import com.suarez.coder.handoff.ModelHandoffPacket
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffLedgerTest {

    @Test
    fun accumulatesStateAcrossTurnsDeterministically() {
        val ledger = HandoffLedger("Add fun world()", listOf("never push to main"))
        ledger.recordTouchedFile("src/B.kt", "patch_file (tur 1)")
        ledger.recordTouchedFile("src/A.kt", "write_file (tur 1)")
        ledger.recordVerifiedFact("Hello.kt compiles")
        ledger.recordFailure("gradle", "e: Hello.kt:5: unresolved reference: world")
        val p = ledger.packet("Define world()")
        assertEquals(listOf("src/A.kt", "src/B.kt"), p.touchedFiles.map { it.path })
        assertEquals("never push to main", p.lockedConstraints.first())
        assertEquals("e: Hello.kt:5: unresolved reference: world", p.openFailures.single().exactLine)
        assertEquals(p.toJson(), ledger.packet("Define world()").toJson())
        assertEquals(p, ModelHandoffPacket.fromJson(p.toJson()))

        ledger.clearFailures("gradle")
        assertTrue(ledger.packet("x").openFailures.isEmpty())
    }

    @Test
    fun failedEditsAreBlacklistedOnlyAfterFailedVerification() {
        val ledger = HandoffLedger("goal")
        ledger.recordEditAttempt("patch_file", "Hello.kt", "new_block=a|old_block=b|path=Hello.kt")
        assertFalse(ledger.isBlacklistedEdit("patch_file", "new_block=a|old_block=b|path=Hello.kt"))
        assertEquals(1, ledger.blacklistPendingEdits().size)
        assertTrue(ledger.isBlacklistedEdit("patch_file", "new_block=a|old_block=b|path=Hello.kt"))
        assertFalse(ledger.isBlacklistedEdit("patch_file", "new_block=c|old_block=b|path=Hello.kt"))
        assertTrue(ledger.packet("n").lockedConstraints.any { it.startsWith("DO NOT REPEAT failed edit: patch_file Hello.kt") })

        ledger.recordEditAttempt("write_file", "Ok.kt", "content=x|path=Ok.kt")
        ledger.acceptPendingEdits()
        assertTrue(ledger.blacklistPendingEdits().isEmpty())
        assertFalse(ledger.isBlacklistedEdit("write_file", "content=x|path=Ok.kt"))
    }

    @Test
    fun packetAndEventAreRedactedAndCapped() {
        val ledger = HandoffLedger("deploy with token ghp_" + "Z9".repeat(18))
        repeat(500) { ledger.recordVerifiedFact("fact $it " + "q".repeat(80)) }
        ledger.recordFailure("ci", "auth failed for secret-value-42")
        val p = ledger.packet("next", sensitiveValues = listOf("secret-value-42"))
        val json = p.toJson()
        assertTrue(json.length <= ModelHandoffPacket.MAX_CHARS)
        assertTrue(p.renderSummary().length <= ModelHandoffPacket.MAX_CHARS)
        assertFalse(json.contains("ghp_") || json.contains("secret-value-42"))
        assertTrue(json.contains(HandoffRedactor.MASK))
        val evt = HandoffLedger.eventPayload("PLANNER", "WORKER", p)
        assertEquals("PLANNER", evt.getString("from"))
        assertEquals(JSONObject(json).toString(), evt.getJSONObject("packet").toString())
        assertTrue(evt.getString("message").isNotBlank())
        assertFalse(evt.toString().contains("secret-value-42"))
        assertTrue(p.renderSummary().startsWith(HandoffRenderer.HEADER))
        assertEquals("next", JSONObject(json).getString("nextAction"))
    }
}
