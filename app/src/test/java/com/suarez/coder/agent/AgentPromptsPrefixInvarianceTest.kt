package com.suarez.coder.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * AgentPrompts statik önek değişmezliği (KV-cache):
 * Aynı oturumun Tur 1 / Tur 5 / Tur 10 header() çıktısı, iş ortasında toolkit health drift'i
 * olsa bile bayt-bayt özdeş kalır. Toolkit notu ilk dolu yakalamada dondurulur.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentPromptsPrefixInvarianceTest {

    private fun settings() = Settings(ApplicationProvider.getApplicationContext<Context>()).apply {
        executionMode = ExecutionMode.HYBRID_PHONE_VPS
        sandboxUrl = "https://sandbox.example.com"
        sandboxToken = "test-token"
        defaultRepo = "Suarez1907/coder"
        defaultBranch = "main"
        customInstructions = ""
        lazyToolSchemas = false
    }

    @Test
    fun headerIsByteIdenticalAcrossTurns1_5_10DespiteToolkitDrift() {
        PersistentVpsRunnerClient.rememberInstalledTools(listOf("ktlint", "gh"))
        val prompts = AgentPrompts(Agent(settings()))

        val turn1 = prompts.header()
        assertTrue("Toolkit notu ilk turda görünmeli: $turn1", turn1.contains("VPS toolkit: gh,ktlint"))

        // İş ortasında health probe toolkit kümesini değiştirir (drift). Önek dondurulmuş kalır.
        PersistentVpsRunnerClient.rememberInstalledTools(
            listOf("playwright", "tesseract", "gh", "ktlint", "gitleaks", "actionlint"),
        )
        val turn5 = prompts.header()
        val turn10 = prompts.header()

        assertEquals("Header Tur 1↔5 değişmiş (KV-cache prefix bust)", turn1, turn5)
        assertEquals("Header Tur 1↔10 değişmiş (KV-cache prefix bust)", turn1, turn10)
        // agentSystem de aynı dondurulmuş öneki taşır.
        assertEquals(prompts.agentSystem(), prompts.agentSystem())
    }

    @Test
    fun toolkitNoteIsSortedAndDeterministic() {
        PersistentVpsRunnerClient.rememberInstalledTools(listOf("gh", " ktlint ", "gh", "actionlint"))
        assertEquals(
            "VPS toolkit: actionlint,gh,ktlint. hints=actionlint/yamllint,gh,ktlint",
            PersistentVpsRunnerClient.installedToolkitNote(),
        )
        // Farklı giriş sırası aynı notu üretir.
        PersistentVpsRunnerClient.rememberInstalledTools(listOf("actionlint", "ktlint", "gh"))
        assertEquals(
            "VPS toolkit: actionlint,gh,ktlint. hints=actionlint/yamllint,gh,ktlint",
            PersistentVpsRunnerClient.installedToolkitNote(),
        )
    }
}
