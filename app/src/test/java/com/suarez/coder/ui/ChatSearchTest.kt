package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h900dp-xhdpi")
class ChatSearchTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var vm: ChatViewModel

    private fun keep(
        id: String,
        vararg said: String,
    ) = vm.sessionStore.save(id, said.flatMap { listOf(ChatMessage.User(it), ChatMessage.Assistant("Tamam.")) }, "o/r", 0.0)

    @Before
    fun setUp() {
        vm = ChatViewModel(ApplicationProvider.getApplicationContext<Application>())
        keep("net", "İnternet kopunca iş ekranı donuyor")
        keep("queue", "Kuyruktaki işler sunucu kapanınca kayboluyor")
        keep("price", "Fiyat tablosunu temizle")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        vm.sessions = vm.sessionStore.list()
        compose.setContent { HistoryDrawer(vm = vm, onOpen = {}, onNewChat = {}, onDashboard = {}) }
    }

    private fun search(words: String) {
        compose.onNode(hasSetTextAction()).apply {
            performTextClearance()
            performTextInput(words)
        }
    }

    private fun shows(text: String) = compose.onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun chatsAboutTheSameThingStandBelowThoseWithTheVeryWords() {
        search("sunucu kapanınca")
        compose.waitUntil(10_000) { shows("Kuyruktaki") && !shows("Fiyat tablosunu") }
        assertTrue("found by its very words", !shows("Konusu benzeyenler"))

        search("işler kuyrukta kayboldu")
        compose.waitUntil(10_000) { shows("Konusu benzeyenler") }
        compose.onNodeWithText("Konusu benzeyenler").assertIsDisplayed()
        val heading = compose.onNodeWithText("Konusu benzeyenler").fetchSemanticsNode().boundsInRoot.top
        val row = compose.onNode(androidx.compose.ui.test.hasText("Kuyruktaki", substring = true)).fetchSemanticsNode().boundsInRoot.top
        assertTrue(row > heading)
        assertTrue(!shows("Fiyat tablosunu"))

        search("zürafa")
        compose.waitUntil(10_000) { shows("Sonuç yok.") }
    }

    /** The open chat tells an addition from a rewrite by what it last loaded, which a search must not change. */
    @Test
    fun aSearchOnlyReadsTheChats() {
        val said = vm.sessionStore.load("net")
        assertEquals(listOf("İnternet kopunca iş ekranı donuyor"), vm.sessionStore.saidIn("net"))
        vm.sessionStore.save("net", said + ChatMessage.User("Teşekkürler"), "o/r", 0.0)
        assertTrue("only the new message is written", vm.sessionStore.lastWriteBytes < 120)
        assertEquals(emptyList<String>(), vm.sessionStore.saidIn("nobody"))
    }
}
