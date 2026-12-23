package com.suarez.coder.execution

import com.suarez.coder.mcp.McpServerConfig
import com.suarez.coder.skills.Skill
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AbilitiesToShareTest {
    private val style = Skill("house-style", "How we write", body = "Short names.", resources = mapOf("notes.md" to "n"))
    private val calendar = McpServerConfig("Takvim", "https://mcp.example.com/mcp")

    private fun names(o: JSONObject, key: String) = o.getJSONArray(key).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("name") } }

    @Test
    fun onlyWhatIsTurnedOnAndMeantForTheServerIsShared() {
        val shared =
            AbilitiesToShare(
                skills =
                    listOf(
                        style,
                        style.copy(name = "off", enabled = false),
                        style.copy(name = "draft", status = Skill.Status.DRAFT),
                        style.copy(name = "phone", source = Skill.Source.BUILTIN),
                    ),
                services = listOf(calendar, calendar.copy(name = "off", enabled = false), calendar.copy(name = "empty", endpointUrl = "")),
            ).toJson()

        assertEquals(listOf("house-style"), names(shared, "skills"))
        assertEquals(1, shared.getJSONArray("services").length())
        val files = shared.getJSONArray("skills").getJSONObject(0).getJSONObject("files")
        assertEquals(setOf("SKILL.md", "notes.md"), files.keys().asSequence().toSet())
    }

    @Test
    fun theStampChangesOnlyWithWhatIsShared() {
        val stamp = AbilitiesToShare(listOf(style), listOf(calendar)).stamp
        assertEquals("how often a skill was used changes nothing", stamp, AbilitiesToShare(listOf(style.copy(usageCount = 9)), listOf(calendar)).stamp)
        assertNotEquals(stamp, AbilitiesToShare(listOf(style.copy(body = "Long names.")), listOf(calendar)).stamp)
        assertNotEquals(stamp, AbilitiesToShare(listOf(style), listOf(calendar.copy(authHeader = "Bearer k"))).stamp)
        assertEquals("nothing to share is what a new runner has", "", AbilitiesToShare(emptyList(), emptyList()).stamp)
    }
}
