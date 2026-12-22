package com.suarez.coder.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class EffortChipsTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun `max is offered only for a model that has it`() {
        var model by mutableStateOf("gemini-2.5-flash")
        var chosen by mutableStateOf("auto")
        compose.setContent { EffortChips(chosen, model) { chosen = it } }
        compose.onNodeWithTag("effort_auto").assertIsSelected()
        compose.onAllNodesWithTag("effort_max").assertCountEquals(0)

        model = "claude-opus-5-6"
        compose.onNodeWithTag("effort_max").performScrollTo().performClick()
        compose.onNodeWithTag("effort_max").assertIsSelected()
    }
}
