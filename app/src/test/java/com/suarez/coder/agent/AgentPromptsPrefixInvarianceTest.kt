package com.suarez.coder.agent

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AgentPrompts değişmez önek sözleşmesi: sistem öneki Turn 1 / Turn 5 / Turn 10 arasında bayt
 * bazında aynıdır; içinde zaman damgası, tur sayacı veya sırasız toolkit listesi bulunmaz.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentPromptsPrefixInvarianceTest {
    private fun settings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        return Settings(ctx).apply {
            defaultRepo = "Suarez1907/Tessera"
            defaultBranch = "main"
            customInstructions = ""
            architectMode = false
            provider = Provider.OPENROUTER
            openrouterModel = "google/gemma-3-27b-it:free"
            freeOnlyMode = true
            sandboxUrl = ""
        }
    }

    @Test
    fun agentSystemPrefixIsByteIdenticalAcrossTurn1Turn5Turn10() {
        val prompts = AgentPrompts(Agent(settings()))
        val snapshots = (1..10).map { prompts.agentSystem() }
        val turn1 = snapshots[0]
        assertEquals("Turn 5 öneki Turn 1 ile bayt bazında aynı olmalı", turn1, snapshots[4])
        assertEquals("Turn 10 öneki Turn 1 ile bayt bazında aynı olmalı", turn1, snapshots[9])
        assertTrue(snapshots.all { it == turn1 })
        // Önek içinde dinamik token yok: tarih, tur/attempt sayacı, elapsed.
        assertFalse(Regex("\\b20\\d\\d-\\d\\d-\\d\\d\\b").containsMatchIn(turn1))
        assertFalse(Regex("(?i)\\b(turn|attempt|elapsed|timestamp)\\s*[:=#]?\\s*\\d").containsMatchIn(turn1))
    }

    @Test
    fun architectAndQuestionSystemPrefixesAreByteStableAcrossTurns() {
        val prompts = AgentPrompts(Agent(settings()))
        val arch = (1..10).map { prompts.architectSystem(hasMap = true) }
        val question = (1..10).map { prompts.questionSystem() }
        assertTrue(arch.all { it == arch[0] })
        assertTrue(question.all { it == question[0] })
        assertEquals(arch[0], arch[4])
        assertEquals(arch[0], arch[9])
        assertEquals(question[0], question[4])
        assertEquals(question[0], question[9])
    }

    @Test
    fun headerHasNoTimestampAndIsStable() {
        val prompts = AgentPrompts(Agent(settings()))
        val h1 = prompts.header()
        val h5 = prompts.header()
        val h10 = prompts.header()
        assertEquals(h1, h5)
        assertEquals(h1, h10)
        assertFalse(Regex("\\b20\\d\\d-\\d\\d-\\d\\d\\b").containsMatchIn(h1))
    }

    @Test
    fun installedToolkitNoteIsSortedAndDeterministic() {
        PersistentVpsRunnerClient.rememberInstalledTools(listOf("rg", "git", "gh", "ktlint"))
        val note = PersistentVpsRunnerClient.installedToolkitNote()
        assertTrue("toolkit notu sıralı olmalı: $note", note.contains("VPS toolkit: gh,git,ktlint,rg."))
        // Farklı giriş sırası aynı bayt çıktısını üretir (KV-cache öneki sıradan bozulmaz).
        PersistentVpsRunnerClient.rememberInstalledTools(listOf("ktlint", "gh", "rg", "git"))
        assertEquals(note, PersistentVpsRunnerClient.installedToolkitNote())
    }
}
