package com.suarez.coder.execution

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CascadeBindingsTest {
    private fun settings(escalation: String) =
        Settings(ApplicationProvider.getApplicationContext<android.app.Application>()).apply { escalationModel = escalation }

    @Test fun escalationSettingBecomesOrderedCascadeTiersForVpsJobs() {
        val tiers = PersistentVpsRunnerClient.escalationBindings(settings("qwen/qwen-coder-plus, gemini/gemini-pro-x"))
        assertEquals(listOf("escalation", "escalation"), tiers.map { it.role })
        assertEquals(listOf("qwen-coder-plus", "gemini-pro-x"), tiers.map { it.model })
        assertTrue(PersistentVpsRunnerClient.collectModelBindings(settings("qwen/qwen-coder-plus")).any { it.role == "escalation" })
    }

    @Test fun noneOrBlankSendsNoTiers() {
        assertTrue(PersistentVpsRunnerClient.escalationBindings(settings("none")).isEmpty())
        assertTrue(PersistentVpsRunnerClient.escalationBindings(settings("")).isEmpty())
    }
}
