package com.suarez.coder.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.suarez.coder.execution.ColabWish
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.execution.RunnerColab
import com.suarez.coder.execution.colab
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsColabTest {
    @get:Rule
    val compose = createComposeRule()

    private var there by mutableStateOf<RunnerColab?>(null)
    private val wishes = ArrayList<ColabWish>()
    private val written = ArrayList<String>()
    private val opened = ArrayList<String>()

    private fun open(start: RunnerColab?) {
        there = start
        val browser =
            object : UriHandler {
                override fun openUri(uri: String) {
                    opened += uri
                }
            }
        compose.setContent {
            CompositionLocalProvider(LocalUriHandler provides browser) {
                CoderTheme("light") {
                    Column(Modifier.verticalScroll(rememberScrollState())) { ColabContent(there, problem = null, isBusy = false, onWish = { wishes += it }, onTryInChat = { written += it }) }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun theUserAllowsItAtGoogleAndBringsTheCode() {
        open(RunnerColab(RunnerColab.State.FAILED, problem = "Kod geçersiz."))
        assertTrue(shows("Kod geçersiz."))
        compose.onNodeWithText("Google hesabını bağla").performClick()
        assertEquals(listOf<ColabWish>(ColabWish.Connect), wishes)

        there = RunnerColab(RunnerColab.State.WAITING, address = "https://accounts.google.com/x")
        compose.waitForIdle()
        compose.onNodeWithText("Google sayfasını aç").performClick()
        assertEquals(listOf("https://accounts.google.com/x"), opened)
        compose.onNodeWithText("Bağla").assertIsNotEnabled()
        compose.onNodeWithTag("colab_code").performTextInput(" 4/abc ")
        compose.onNodeWithText("Bağla").performClick()
        assertEquals("""{"code":"4\/abc"}""", wishes.last().body.toString())
    }

    @Test
    fun theAccountShowsWhatIsLeftAndWhatRuns() {
        val machine = RunnerColab.Machine("tessera-1", "l4", sinceMs = 0, units = 0.42, isBusy = true)
        open(RunnerColab(RunnerColab.State.ON, email = "a@example.com", balance = 187.4, jobLimit = 10.0, month = 12.6, machines = listOf(machine), rates = mapOf("t4" to 1.2, "cpu" to 0.08)))
        for (text in listOf("187 birim kaldı", "a@example.com", "bu ay 13 birim", "Çalışıyor · 0,42 birim")) assertTrue(text, shows(text))
        compose.onNodeWithText("10").assertIsSelected()
        compose.onNodeWithText("25").performScrollTo().performClick()
        assertEquals("""{"jobLimit":25}""", wishes.last().body.toString())
        compose.onNodeWithText("Kapat").performScrollTo().performClick()
        assertEquals("/machines/tessera-1", wishes.last().path)
        compose.onNodeWithText("Testleri büyük makinede koş").performScrollTo().performClick()
        assertTrue("cpu-high" in written.single())

        compose.onNodeWithText("Bağlantıyı kes").performScrollTo().performClick()
        assertFalse("it asks first", ColabWish.Disconnect in wishes)
        compose.onNodeWithText("Kes").performClick()
        assertEquals(ColabWish.Disconnect, wishes.last())
    }

    @Test
    fun theSpendingPageShowsTheUnitsOfAConnectedAccountOnly() {
        there = RunnerColab(RunnerColab.State.OFF)
        compose.setContent { CoderTheme("light") { ColabUnits(there) } }
        assertFalse(shows("birim"))
        there = RunnerColab(RunnerColab.State.ON, balance = 187.4, month = 12.6)
        compose.waitForIdle()
        assertTrue(shows("bu ay 13 birim kullandı, 187 birim kaldı"))
    }

    @Test
    fun theServerIsAskedAndItsAnswerIsRead() =
        runBlocking {
            MockWebServer().use { server ->
                val client = PersistentVpsRunnerClient(server.url("/").toString(), "token")
                server.enqueue(MockResponse().setBody("""{"ok":true,"state":"ON","email":"a@example.com","jobLimit":10,"month":0.5,"machines":[{"name":"n","machine":"t4","sinceMs":5,"units":0.1,"busy":false}],"kinds":[{"id":"t4","rate":1.2}]}"""))
                val on = client.colab(ColabWish.Look)!!
                assertNull("Google could not be asked", on.balance)
                assertEquals("t4", on.machines.single().kind)
                assertEquals(1.2, on.rates.getValue("t4"), 0.0)

                server.enqueue(MockResponse().setResponseCode(400).setBody("""{"ok":false,"state":"FAILED","problem":"Kod geçersiz."}"""))
                assertEquals("Kod geçersiz.", client.colab(ColabWish.Enter("4/x"))?.problem)
                server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
                assertNull("an old server", client.colab(ColabWish.Stop("n")))

                assertEquals("GET /v2/colab HTTP/1.1", server.takeRequest().requestLine)
                val code = server.takeRequest()
                assertEquals("POST /v2/colab/code HTTP/1.1", code.requestLine)
                assertEquals("4/x", JSONObject(code.body.readUtf8()).getString("code"))
                assertEquals("DELETE /v2/colab/machines/n HTTP/1.1", server.takeRequest().requestLine)
            }
        }
}
