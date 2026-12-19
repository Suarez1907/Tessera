package com.suarez.coder.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import com.suarez.coder.ui.LocalDeveloperTelemetry
import android.os.Looper
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.data.Provider
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.ui.shader.AgslQualityMode
import kotlinx.coroutines.CompletableDeferred
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ChatExecutionLockUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val servers = ArrayList<MockWebServer>()

    @After
    fun tearDown() {
        servers.forEach { runCatching { it.shutdown() } }
        servers.clear()
    }

    private fun offlineChatVm(baseUrl: String): ChatViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            settings.sandboxUrl = ""
            settings.provider = Provider.DEEPSEEK
            settings.deepseekKey = "test-local-key"
            settings.deepseekModel = "deepseek-chat"
            settings.deepseekBaseUrl = baseUrl.trimEnd('/')
            settings.defaultRepo = ""
            settings.contextRepo = ""
            settings.githubToken = ""
            settings.architectMode = false
            settings.smartRouting = false
            settings.tier0Classify = false
            settings.specApproval = false
            settings.pipelining = false
            settings.quickCheck = false
            settings.useDecision1 = false
            settings.modelPresetsEnabled = false
            settings.contextualRouting = false
            settings.similarTasks = false
            settings.docsLookup = false
            settings.repoMapForArchitect = false
            messages.clear()
            refreshSettings()
        }
    }

    private fun pumpLooperAndCompose(maxTicks: Int = 100, stopWhen: () -> Boolean) {
        var ticks = 0
        while (!stopWhen() && ticks++ < maxTicks) {
            Thread.sleep(25)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            compose.waitForIdle()
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        compose.waitForIdle()
    }

    private fun openAiOkJson(text: String): String =
        JSONObject()
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("message", JSONObject().put("role", "assistant").put("content", text))
                        .put("finish_reason", "stop"),
                ),
            )
            .put("usage", JSONObject().put("prompt_tokens", 12).put("completion_tokens", 6))
            .toString()

    @Test
    fun sendingMessageSetsIsRunningTrueAndStopUnlocksUiAndInput() {
        val requestArrived = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requestArrived.countDown()
                    releaseResponse.await(5, TimeUnit.SECONDS)
                    return MockResponse().setResponseCode(200).setBody(openAiOkJson("İptal edilebilir yanıt"))
                }
            }
            start()
        }
        servers += server
        val vm = offlineChatVm(server.url("/").toString())

        compose.setContent {
            CompositionLocalProvider(LocalDeveloperTelemetry provides true) {
                CoderTheme("spatial") {
                    ChatScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()

        assertFalse(vm.isRunning)
        compose.onNodeWithTag("chat_send_button").assertIsNotEnabled()

        compose.onNodeWithTag("chat_input_field").performTextInput("Test mesajı gönder")
        compose.waitForIdle()
        compose.onNodeWithTag("chat_send_button").assertIsEnabled().performClick()

        // Running state engages immediately while request is in flight
        pumpLooperAndCompose(maxTicks = 40) { vm.isRunning && requestArrived.count == 0L }
        assertTrue("Expected request to reach local MockWebServer", requestArrived.await(2, TimeUnit.SECONDS))
        assertTrue("isRunning must be true while chat run is active", vm.isRunning)
        assertTrue(vm.hasActiveRunForTest())

        compose.onNodeWithTag("chat_stop_button").assertIsDisplayed()
        compose.onNodeWithTag("chat_running_row").assertIsDisplayed()
        compose.onNodeWithContentDescription("Görsel ekle").assertIsNotEnabled()
        compose.onNodeWithTag("live_status_state_text", useUnmergedTree = true)
            .assert(hasText("Çalışıyor", substring = true))

        // Stop cancels active run and unlocks UI + input
        compose.onNodeWithTag("chat_stop_button").performClick()
        releaseResponse.countDown()
        pumpLooperAndCompose(maxTicks = 80) { !vm.isRunning && !vm.hasActiveRunForTest() }

        assertFalse("isRunning must return to false after Stop", vm.isRunning)
        assertFalse(vm.hasActiveRunForTest())
        compose.onNodeWithTag("chat_stop_button").assertDoesNotExist()
        compose.onNodeWithContentDescription("Görsel ekle").assertIsEnabled()

        compose.onNodeWithTag("chat_input_field").performTextInput("Durdurma sonrası yeni mesaj")
        compose.waitForIdle()
        compose.onNodeWithTag("chat_send_button").assertIsEnabled()
    }

    @Test
    fun watchdogLevel3AndServerErrorAlwaysResetIsRunningAndKeepInputUsable() {
        val calls = AtomicInteger(0)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (calls.incrementAndGet() == 1) {
                        MockResponse()
                            .setResponseCode(401)
                            .setBody("""{"error":{"message":"Simulated API error"}}""")
                    } else {
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(openAiOkJson("Kurtarma tamamlandı"))
                    }
                }
            }
            start()
        }
        servers += server
        val vm = offlineChatVm(server.url("/").toString())

        compose.setContent {
            CompositionLocalProvider(LocalDeveloperTelemetry provides true) {
                CoderTheme("spatial") {
                    ChatScreen(vm = vm, onOpenSettings = {})
                }
            }
        }
        compose.waitForIdle()

        // 1. Watchdog Level-3 stagnation termination unlocks UI cleanly
        val gate = CompletableDeferred<Unit>()
        val wdJob = vm.launchRunForTest { _, _ ->
            gate.await()
            throw WatchdogStagnationException(
                summary3Lines = "Watchdog Durdurdu: 6 dk boyunca gerçek ilerleme yok.\nKök neden: test.\nKorunan temiz iş: Yok.",
                stagnantMs = 360_000L,
            )
        }
        pumpLooperAndCompose(maxTicks = 20) { vm.isRunning }
        assertTrue(vm.isRunning)
        compose.onNodeWithTag("chat_stop_button").assertIsDisplayed()

        gate.complete(Unit)
        pumpLooperAndCompose(maxTicks = 80) { wdJob?.isCompleted == true && !vm.isRunning }

        assertFalse("isRunning must reset to false after Watchdog Level-3", vm.isRunning)
        assertFalse(vm.hasActiveRunForTest())
        compose.onNodeWithTag("chat_run_error_banner").assertIsDisplayed()
        compose.onNodeWithText("Çalışma yarıda kaldı").assertIsDisplayed()
        compose.onNode(
            hasTestTag("chat_run_error_banner") and
                hasAnyDescendant(hasText("Watchdog Durdurdu", substring = true)),
        ).assertIsDisplayed()

        // Input remains usable after Watchdog termination
        compose.onNodeWithTag("chat_input_field").performTextInput("Hata sonrası mesaj")
        compose.waitForIdle()
        compose.onNodeWithTag("chat_send_button").assertIsEnabled().performClick()

        // 2. Non-transient HTTP 401 error terminates run cleanly and clears isRunning
        pumpLooperAndCompose(maxTicks = 120) { calls.get() >= 1 && !vm.isRunning }
        assertFalse("isRunning must reset to false after HTTP error", vm.isRunning)
        compose.onNodeWithTag("chat_run_error_banner").assertIsDisplayed()

        // 3. Subsequent message succeeds on second attempt
        compose.onNodeWithTag("chat_input_field").performTextInput("İkinci deneme")
        compose.waitForIdle()
        compose.onNodeWithTag("chat_send_button").assertIsEnabled().performClick()
        pumpLooperAndCompose(maxTicks = 200) { calls.get() >= 2 && !vm.isRunning }

        assertFalse(vm.isRunning)
        compose.onNodeWithText("Kurtarma tamamlandı").assertIsDisplayed()
    }
}
