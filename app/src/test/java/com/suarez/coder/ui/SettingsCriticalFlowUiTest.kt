package com.suarez.coder.ui

import android.app.Application
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.llm.RoleBindingResolver
import com.suarez.coder.ui.shader.AgslQualityMode
import org.junit.Assert.assertEquals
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
class SettingsCriticalFlowUiTest {

    @get:Rule
    val compose = createComposeRule()

    private fun isolatedVm(): ChatViewModel {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        return ChatViewModel(ctx).apply {
            settings.themeMode = "spatial"
            settings.agslQualityMode = AgslQualityMode.POWER_SAVE_0FPS
            settings.executionMode = ExecutionMode.ZERO_VPS_ACTIONS
            settings.sandboxUrl = ""
            settings.geminiKey = ""
            settings.deepseekKey = ""
            settings.openrouterKey = ""
            settings.anthropicKey = ""
            settings.qwenKey = ""
            settings.nvidiaNimKey = ""
            settings.amdTokenLabKey = ""
            settings.awsBedrockKey = ""
            settings.azureAiKey = ""
            settings.githubToken = ""
            refreshSettings()
        }
    }

    @Test
    fun settingsScreen_rendersAllProviderCardsIncludingBedrockAndAzureWithoutCrash() {
        val vm = isolatedVm()
        compose.setContent {
            CoderTheme("spatial") {
                SettingsScreen(vm = vm, onBack = {})
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("settings_page_PROVIDERS").performScrollTo().performClick()
        compose.waitForIdle()

        listOf(
            "GEMINI" to "Anahtar al: aistudio.google.com",
            "DEEPSEEK" to "Anahtar al: platform.deepseek.com",
            "OPENROUTER" to "Anahtar al: openrouter.ai",
            "ANTHROPIC" to "Anahtar al: console.anthropic.com",
            "QWEN" to "Anahtar al: dashscope.console.aliyun.com",
            "NVIDIA_NIM" to "Anahtar al: build.nvidia.com",
            "AMD_TOKENLAB" to "Anahtar al: tokenlab.amd.com",
            "AWS_BEDROCK" to "Bedrock API anahtarı (Bearer token)",
            "AZURE_AI" to "Azure API anahtarı",
        ).forEach { (providerTag, uniqueCardText) ->
            compose.onNodeWithTag("provider_card_$providerTag").performScrollTo().performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("provider_model_picker_$providerTag")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText(uniqueCardText)
                .performScrollTo()
                .assertIsDisplayed()
        }
        assertTrue(compose.onAllNodesWithText("NVIDIA NIM").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("AMD Token Lab").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("AWS Bedrock").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithText("Azure AI Foundry").fetchSemanticsNodes().isNotEmpty())
    }

    @Test
    fun modelPickerBottomSheet_selectingModelUpdatesProviderState() {
        val vm = isolatedVm()
        compose.setContent {
            CoderTheme("spatial") {
                SettingsScreen(vm = vm, onBack = {})
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("settings_page_PROVIDERS").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("provider_card_AWS_BEDROCK").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("provider_model_picker_AWS_BEDROCK").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("AWS Bedrock · Model Seç").assertIsDisplayed()
        compose.onNodeWithTag("model_picker_list_AWS_BEDROCK")
            .performScrollToNode(hasTestTag("model_option_AWS_BEDROCK_deepseek.r1-v1:0"))
        compose.waitForIdle()
        compose.onNodeWithTag("model_option_AWS_BEDROCK_deepseek.r1-v1:0").performClick()
        compose.waitForIdle()

        assertEquals("deepseek.r1-v1:0", vm.settings.awsBedrockModel)
        assertEquals("deepseek.r1-v1:0", vm.settings.modelFor(Provider.AWS_BEDROCK))

        compose.onNodeWithTag("provider_card_AZURE_AI").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("provider_model_picker_AZURE_AI").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Azure AI · Model Seç").assertIsDisplayed()
        compose.onNodeWithTag("model_picker_list_AZURE_AI")
            .performScrollToNode(hasTestTag("model_option_AZURE_AI_o3"))
        compose.waitForIdle()
        compose.onNodeWithTag("model_option_AZURE_AI_o3").performClick()
        compose.waitForIdle()

        assertEquals("o3", vm.settings.azureAiModel)
        assertEquals("o3", vm.settings.modelFor(Provider.AZURE_AI))
    }

    @Test
    fun roleRoutingPage_togglesAccordionsAndPreservesLockedArchitectModel() {
        val vm = isolatedVm()
        vm.settings.architectModel = "anthropic/claude-opus-5-5"
        vm.settings.setRoleBinding(
            AgentRole.ARCHITECT,
            RoleEndpointBinding(
                provider = Provider.ANTHROPIC,
                modelId = "claude-opus-5-5",
                effortOverride = "high",
                locked = true,
            ),
        )
        vm.refreshSettings()

        compose.setContent {
            CoderTheme("spatial") {
                SettingsScreen(vm = vm, onBack = {})
            }
        }
        compose.waitForIdle()

        compose.onNodeWithTag("settings_page_ROLE_ROUTING").performScrollTo().performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("role_lock_badge_ARCHITECT", useUnmergedTree = true).assertContentDescriptionEquals("Kilitli")
        compose.onNodeWithContentDescription("Mimar Kilidi").assertIsOn()
        compose.onNodeWithTag("role_model_picker_ARCHITECT").assertIsDisplayed()

        // Collapse ARCHITECT accordion
        compose.onNodeWithTag("role_header_ARCHITECT").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("role_model_picker_ARCHITECT").assertDoesNotExist()

        // Expand IMPLEMENTER accordion and pick a model
        compose.onNodeWithTag("role_routing_list")
            .performScrollToNode(hasTestTag("role_header_IMPLEMENTER"))
        compose.waitForIdle()
        compose.onNodeWithTag("role_header_IMPLEMENTER").performClick()
        compose.waitForIdle()

        compose.onNodeWithTag("role_routing_list")
            .performScrollToNode(hasTestTag("role_model_picker_IMPLEMENTER"))
        compose.waitForIdle()
        compose.onNodeWithTag("role_model_picker_IMPLEMENTER").assertIsDisplayed()

        // Expand all / collapse all toggle
        compose.onNodeWithTag("role_routing_list")
            .performScrollToNode(hasTestTag("role_header_ARCHITECT"))
        compose.waitForIdle()
        compose.onNodeWithText("Tümünü Aç").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("role_model_picker_ARCHITECT").assertIsDisplayed()
        compose.onNodeWithText("Tümünü Daralt").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("role_model_picker_ARCHITECT").assertDoesNotExist()

        // Locked architect model remains strictly protected
        assertTrue(vm.settings.isRoleLocked(AgentRole.ARCHITECT))
        assertEquals("anthropic/claude-opus-5-5", vm.settings.architectModel)
        assertEquals(
            "anthropic/claude-opus-5-5",
            RoleBindingResolver.resolve(vm.settings, AgentRole.ARCHITECT).ref.key,
        )
    }
}
