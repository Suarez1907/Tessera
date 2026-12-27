package com.suarez.coder.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.suarez.coder.execution.RunnerAbilities
import com.suarez.coder.mcp.McpServerConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class SettingsAbilitiesTest {
    @get:Rule
    val compose = createComposeRule()

    private var servers by mutableStateOf(emptyList<McpServerConfig>())

    private fun openServices(
        start: List<McpServerConfig> = emptyList(),
        there: Map<String, RunnerAbilities.Service> = emptyMap(),
    ) {
        servers = start
        compose.setContent {
            CoderTheme("light") {
                Column(Modifier.verticalScroll(rememberScrollState())) { ServicesContent(servers, there, onKeep = { servers = it }, onAskAgain = {}) }
            }
        }
        compose.waitForIdle()
    }

    private fun shows(text: String) = compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun aPastedPageOfSettingsBecomesAServiceThatOnlyReads() {
        openServices()
        compose.onNodeWithText("Ekle").assertIsNotEnabled()
        compose.onNodeWithTag("service_paste").performTextInput("""{"mcpServers":{"takvim":{"url":"https://mcp.example.com/mcp","headers":{"X-Api-Key":"<YOUR_KEY>"}}}}""")
        compose.waitForIdle()
        assertTrue(shows("takvim bulundu"))
        compose.onNodeWithText("Ekle").performScrollTo().performClick()
        compose.waitForIdle()

        assertEquals(listOf("takvim"), servers.map { it.name })
        assertTrue("changes need the user's word", servers.single().readOnly)
        assertTrue("the place for the key is empty", shows("Anahtarını bekliyor"))
    }

    @Test
    fun wordsThatAreNoServiceAreSaidToBeNone() {
        openServices()
        compose.onNodeWithTag("service_paste").performTextInput("merhaba")
        compose.waitForIdle()
        assertTrue(shows("Burada bir hizmet bulamadım"))
        compose.onNodeWithText("Ekle").assertIsNotEnabled()
        assertEquals(emptyList<McpServerConfig>(), servers)
    }

    @Test
    fun toolsThatWaitForPermissionAreCountedAndCanBeAllowed() {
        val config = McpServerConfig("takvim", "https://mcp.example.com/mcp", readOnly = true)
        openServices(listOf(config), mapOf("takvim" to RunnerAbilities.Service("takvim", tools = emptyList(), error = "", withheld = 2)))
        assertTrue(shows("Araçları değişiklik izni bekliyor"))
        compose.onNodeWithTag("service_takvim").performClick()
        compose.waitForIdle()
        assertTrue(shows("2 araç buna bağlı"))
        compose.onNodeWithText("Değişiklik yapabilsin").performScrollTo().performClick()
        compose.waitForIdle()
        assertFalse(servers.single().readOnly)

        compose.onNodeWithText("Sil").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(emptyList<McpServerConfig>(), servers)
    }

    @Test
    fun aProgramLeavesTheToolboxOnlyAfterASecondWord() {
        val gone = mutableListOf<String>()
        val said = mutableListOf<String>()
        compose.setContent {
            CoderTheme("light") {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ToolboxContent(
                        listOf(RunnerAbilities.Tool("obscura", "Ekransız tarayıcı", listOf("obscura"), 72L * 1024 * 1024, 0)),
                        onRemove = { gone += it },
                        onTryInChat = { said += it },
                    )
                }
            }
        }
        assertTrue(shows("obscura · 72 MB"))
        compose.onNodeWithContentDescription("obscura aracını sil").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<String>(), gone)
        compose.onNodeWithText("Sil").performClick()
        compose.waitForIdle()
        assertEquals(listOf("obscura"), gone)

        compose.onNodeWithText("Kendi aracım (adresini yaz)").performScrollTo().performClick()
        assertTrue(said.single().endsWith("https://"))
    }

    @Test
    fun theLibraryIsAskedForWhenItIsOpenedAndCanBeSearched() {
        var asked = 0
        val said = mutableListOf<String>()
        var skills by mutableStateOf<List<RunnerAbilities.LibrarySkill>?>(null)
        compose.setContent {
            CoderTheme("light") {
                Column(Modifier.verticalScroll(rememberScrollState())) { SkillLibrarySection(1115, skills, onOpen = { asked++ }, onTryInChat = { said += it }) }
            }
        }
        assertTrue(shows("1115 beceri daha"))
        assertEquals("nothing is loaded for somebody who does not look", 0, asked)
        compose.onNodeWithText("Kitaplığa göz at").performClick()
        compose.waitForIdle()
        assertEquals(1, asked)

        fun skill(
            name: String,
            about: String,
            group: String,
        ) = RunnerAbilities.LibrarySkill(name, about, group, "a/b")
        skills = listOf(skill("invoices", "Reads tables out of a PDF", "İş")) + List(20) { skill("topic-$it", "Something else", "Bilim") } + skill("pdf", "Fills forms", "Belgeler")
        compose.waitForIdle()
        assertTrue("first what kinds there are", shows("Bilim · 20") && !shows("topic-1"))
        compose.onNodeWithText("Bilim · 20").performScrollTo().performClick()
        compose.waitForIdle()
        assertTrue(shows("topic-1") && shows("8 beceri daha"))
        compose.onNodeWithText("Bilim · 20").performScrollTo().performClick()
        compose.onNodeWithTag("library_search").performScrollTo().performTextInput("PDF")
        compose.waitForIdle()
        assertTrue(shows("invoices") && !shows("topic-1"))
        assertEquals("a name says more than a description", listOf("pdf", "invoices"), librarySearch(skills!!, "pdf", null).map { it.name })
        assertEquals(listOf("invoices"), librarySearch(skills!!, "pdf", "İş").map { it.name })
        compose.onNodeWithText("invoices").performScrollTo().performClick()
        assertEquals("invoices becerisini kullanarak şunu yap: ", said.single())
    }
}
