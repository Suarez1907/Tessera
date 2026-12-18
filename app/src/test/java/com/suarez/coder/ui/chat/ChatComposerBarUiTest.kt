package com.suarez.coder.ui.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.suarez.coder.ui.CoderTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ChatComposerBarUiTest {

    @get:Rule
    val compose = createComposeRule()

    private var sendCount = 0
    private var stopCount = 0

    private fun setComposer(running: Boolean, hasAttachments: Boolean = false, initialText: String = "") {
        compose.setContent {
            CoderTheme("spatial") {
                var text by remember { mutableStateOf(initialText) }
                ChatComposerBar(
                    text = text,
                    running = running,
                    hasAttachments = hasAttachments,
                    onChange = { text = it },
                    onSend = { sendCount++ },
                    onStop = { stopCount++ },
                    onPickImage = {},
                    onPickDocument = {},
                    onMic = {},
                )
            }
        }
        compose.waitForIdle()
    }

    @Test
    fun emptyIdleComposerDisablesSendButKeepsAttachmentActions() {
        setComposer(running = false)

        compose.onNodeWithTag("chat_input_field").assertIsDisplayed()
        compose.onNodeWithTag("chat_send_button").assertIsNotEnabled()
        compose.onNodeWithTag("chat_stop_button").assertDoesNotExist()
        compose.onNodeWithContentDescription("Görsel ekle").assertIsEnabled()
        compose.onNodeWithContentDescription("Dosya ekle").assertIsEnabled()
        compose.onNodeWithContentDescription("Sesle yaz").assertIsEnabled()
    }

    @Test
    fun typingEnablesSendAndTappingItSendsOnce() {
        setComposer(running = false)

        compose.onNodeWithTag("chat_input_field").performTextInput("PR durumunu özetle")
        compose.waitForIdle()
        compose.onNodeWithTag("chat_send_button").assertIsEnabled().performClick()
        compose.waitForIdle()

        assertEquals(1, sendCount)
    }

    @Test
    fun runningShowsStopAndLocksAttachmentActions() {
        setComposer(running = true)

        compose.onNodeWithTag("chat_stop_button").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals(1, stopCount)

        compose.onNodeWithTag("chat_send_button").assertDoesNotExist()
        compose.onNodeWithContentDescription("Görsel ekle").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Dosya ekle").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Sesle yaz").assertIsNotEnabled()
    }

    @Test
    fun runningWithDraftOffersRedirectNextToStop() {
        setComposer(running = true, initialText = "bu dosyaya da bak")

        compose.onNodeWithContentDescription("Canlı yönlendir").assertIsDisplayed()
        compose.onNodeWithTag("chat_stop_button").assertIsDisplayed()
        compose.onNodeWithTag("chat_send_button").assertDoesNotExist()
    }
}
