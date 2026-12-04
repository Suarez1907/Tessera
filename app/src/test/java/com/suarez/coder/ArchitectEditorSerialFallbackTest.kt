package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.PlanFile
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.LlmException
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Proaktif kök-neden sağlamlaştırma: çok-aday (Best-of-N) üretiminde
 * 1) tüm paralel adaylar başarısız olursa 1 kez tekil (serial) `temperature = null` fallback denenir,
 * 2) o da başarısız olursa ilk gerçek hata `LlmException` mesajına kök neden olarak eklenir.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArchitectEditorSerialFallbackTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun settings(ctx: android.content.Context, world: FakeWorld): Settings =
        Settings(ctx).apply {
            githubToken = "gh-tok"
            deepseekKey = "ds-key"
            deepseekBaseUrl = world.url()
            provider = Provider.DEEPSEEK
            architectModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-chat"
            defaultRepo = world.repo
            quickCheck = false
            selfReview = false
            supplyChainCheck = false
            architecturalImmunityEnabled = false
            differentialVerifyEnabled = false
            autoRetryFailedSubtask = false
            executionBackend = "github"
            failover = false
            tournamentEnabled = true
            modelPresetsEnabled = false
            adaptiveBudget = false
        }

    private val ui = object : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = false
    }

    @Test
    fun allParallelCandidatesFail_serialTemperatureNullFallbackSucceeds() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("A.kt" to "class A\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val agent = Agent(settings(ctx, world), tmp.newFolder("serial-fallback"))

            // Sıcak sunucu kuralı: temperature içeren (paralel aday) istekler HTTP 400 alır;
            // temperature=null tekil fallback isteği geçerli SEARCH/REPLACE bloğu alır.
            world.fallback = { req ->
                if (req.has("temperature")) {
                    MockResponse().setResponseCode(400).setBody("ROOTCAUSE400: temperature rejected")
                } else {
                    FakeWorld.reply(FakeWorld.diff("A.kt", "class A", "class A2"))
                }
            }

            val history = mutableListOf<ChatMessage>()
            val originals = HashMap<String, String?>()
            val state = HashMap<String, String?>()
            val outputs = StringBuilder()
            val outcome = ArchitectEditor(agent).editFiles(
                history = history,
                ui = ui,
                planText = "PLAN: A.kt içinde class A -> class A2",
                files = listOf(PlanFile("A.kt", "modify", "class A adını class A2 yap")),
                repo = world.repo,
                branch = "main",
                base = null,
                originals = originals,
                state = state,
                outputs = outputs,
            )

            assertTrue("Serial fallback başarılı olmalı: ${outcome.text}", outcome.ok)
            assertEquals("class A2\n", state["A.kt"])
            val withTemp = world.llmRequests.count { it.has("temperature") }
            val withoutTemp = world.llmRequests.count { !it.has("temperature") }
            assertTrue("En az 3 paralel aday temperature ile denenmeli (bulunan: $withTemp)", withTemp >= 3)
            assertEquals("Tam 1 tekil (serial) temperature=null fallback isteği olmalı", 1, withoutTemp)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun serialFallbackAlsoFails_firstRealErrorIsIncludedInLlmException() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("A.kt" to "class A\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val agent = Agent(settings(ctx, world), tmp.newFolder("serial-rootcause"))

            world.fallback = {
                MockResponse().setResponseCode(400).setBody("ROOTCAUSE400: provider reddetti")
            }

            val history = mutableListOf<ChatMessage>()
            try {
                ArchitectEditor(agent).editFiles(
                    history = history,
                    ui = ui,
                    planText = "PLAN: A.kt düzenle",
                    files = listOf(PlanFile("A.kt", "modify", "class A adını class A2 yap")),
                    repo = world.repo,
                    branch = "main",
                    base = null,
                    originals = HashMap(),
                    state = HashMap(),
                    outputs = StringBuilder(),
                )
                fail("Tüm adaylar + serial fallback başarısızken LlmException fırlatılmalı")
            } catch (e: LlmException) {
                val msg = e.message.orEmpty()
                assertTrue("Mesaj aday başarısızlığını söylemeli: $msg", msg.contains("Aday düzenlemelerin hiçbiri üretilemedi"))
                assertTrue("İlk gerçek hata kök neden olarak eklenmeli: $msg", msg.contains("İlk hata"))
                assertTrue("Provider'ın gerçek hata metni korunmalı: $msg", msg.contains("ROOTCAUSE400"))
            }
            // 3 paralel aday + 1 serial fallback = en az 4 istek; sonsuz döngü yok.
            assertTrue(world.llmRequests.size >= 4)
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }
}
