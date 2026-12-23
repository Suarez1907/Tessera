package com.suarez.coder

import com.suarez.coder.orchestrator.OrchestratorMode
import com.suarez.coder.session.SpecApprovalGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpecApprovalGateTest {
    @Test fun specGateSkipsSmallTasksAndKeepsArchitect() {
        assertFalse(SpecApprovalGate.needsApproval(true, "App.kt içindeki yazım hatasını düzelt", OrchestratorMode.OFF))
        assertFalse(SpecApprovalGate.needsApproval(false, "a.kt b.kt c.kt hepsini değiştir", OrchestratorMode.CONTRACT_DAG))
        assertTrue(SpecApprovalGate.needsApproval(true, "a.kt b.kt ve c.kt dosyalarını birlikte güncelle", OrchestratorMode.OFF))
        assertTrue(SpecApprovalGate.needsApproval(true, "x".repeat(200), OrchestratorMode.CONTRACT_DAG))
        val card = SpecApprovalGate.draft("ekranı üçe böl ve test ekle", "gemini/locked-architect")
        assertEquals("gemini/locked-architect", SpecApprovalGate.lock(card, "openai/other").architectModelId)
        val approved = SpecApprovalGate.approve(card, setOf(card.items.first().id), "kenar boşluğu kalsın")
        assertFalse(approved.items.first().checked)
        assertEquals("kenar boşluğu kalsın", approved.note)
        assertEquals("gemini/locked-architect", approved.architectModelId)
    }
}
