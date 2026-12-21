package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HandoffLedgerOwnTest {
    @Test fun accumulatesBlacklistsAndRedacts() {
        val ledger = HandoffLedger("hedef", listOf("main'e push yok"))
        ledger.recordTouchedFile("b/B.kt", "ilk")
        ledger.recordTouchedFile("a/A.kt", "x")
        ledger.recordTouchedFile("b/B.kt", "son")
        ledger.recordVerifiedFact(":core:test exit=0")
        ledger.recordFailure("gradle", "e: A.kt:3 Unresolved reference: foo")
        ledger.blacklistFailedEdit("a/A.kt", "2 hata")
        val p = ledger.packet("düzelt sk-secretvalue123", sensitiveValues = listOf("sk-secretvalue123"))
        assertEquals(listOf("a/A.kt", "b/B.kt"), p.touchedFiles.map { it.path })
        assertEquals("son", p.touchedFiles[1].summary)
        assertTrue(p.lockedConstraints.any { it.contains("a/A.kt") && it.contains("DO NOT REPEAT") })
        assertEquals(1, p.openFailures.size)
        assertFalse(p.toJson().contains("sk-secretvalue123"))
        assertTrue(ledger.isBlacklisted("a/A.kt"))
        ledger.resolveFailures("gradle")
        assertTrue(ledger.packet("n").openFailures.isEmpty())
        assertEquals(ledger.packet("n").toJson(), ledger.packet("n").toJson())
    }
}
