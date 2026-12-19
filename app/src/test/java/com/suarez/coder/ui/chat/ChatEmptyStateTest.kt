package com.suarez.coder.ui.chat

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.suarez.coder.ui.CoderTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

class ChatEmptyStateContentTest {

    @Test
    fun startersAreThreeOrFourCrispChipsWithDistinctLabels() {
        val starters = ChatEmptyStateContent.starters
        assertTrue("expected 3 to 4 starters, got ${starters.size}", starters.size in 3..4)
        assertEquals(starters.size, starters.map { it.label }.toSet().size)
        assertTrue(starters.all { it.label.isNotBlank() && it.label.length <= 24 })
        assertTrue(starters.all { it.prompt.isNotBlank() })
    }

    @Test
    fun startersCoverRepoDebugResearchAndPrStatus() {
        val labels = ChatEmptyStateContent.starters.map { it.label }
        assertTrue(labels.containsAll(listOf("Repoyu analiz et", "Hata ayıkla", "İnternette araştır", "PR durumunu özetle")))
    }

    @Test
    fun greetingIsAShortHeroLine() {
        assertEquals("Merhaba", ChatEmptyStateContent.GREETING)
        assertFalse(ChatEmptyStateContent.SUBTITLE.isBlank())
    }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class ChatEmptyStateUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun rendersGreetingAndEveryStarterChip() {
        compose.setContent {
            CoderTheme("spatial") {
                ChatEmptyState(onPickStarter = {})
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("chat_empty_greeting").assertIsDisplayed()
        compose.onNodeWithText("Merhaba").assertIsDisplayed()
        ChatEmptyStateContent.starters.forEach { starter ->
            compose.onNodeWithText(starter.label).assertIsDisplayed()
        }
    }

    @Test
    fun tappingAChipReturnsThatStarterWithoutSending() {
        val picked = mutableListOf<ChatStarter>()
        compose.setContent {
            CoderTheme("spatial") {
                ChatEmptyState(onPickStarter = { picked += it })
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Hata ayıkla").performClick()
        compose.waitForIdle()

        assertEquals(listOf(ChatEmptyStateContent.starters.first { it.label == "Hata ayıkla" }), picked)
    }
}
