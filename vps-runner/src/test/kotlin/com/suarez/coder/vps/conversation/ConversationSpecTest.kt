package com.suarez.coder.vps.conversation

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationSpecTest {
    private fun turn(
        role: String,
        text: String,
    ) = JSONObject().put("role", role).put("text", text)

    private fun read(
        message: String = "go on",
        turns: List<JSONObject> = emptyList(),
        change: JSONObject.() -> Unit = {},
    ) = ConversationSpec.fromJson(JSONObject().put("id", "c1").put("message", message).put("history", JSONArray(turns)).apply(change))

    @Test
    fun theHistorySaysWhoSpokeAndWhatWasAttached() {
        val spec = read(turns = listOf(turn("user", " look ").put("images", 2), turn("assistant", "nice")))!!
        assertEquals(listOf(ConversationSpec.Turn(true, "look", 2), ConversationSpec.Turn(false, "nice")), spec.history)
        assertTrue(spec.showsAll)
        assertNull(spec.wentBack)
        assertEquals("", spec.splitFrom)
    }

    @Test
    fun thePlaceToWhichTheUserWentBackCountsWhatIsLeftOfTheHistory() {
        val turns = listOf(turn("user", "a"), turn("assistant", "  "), turn("user", "b"), turn("user", "c"))
        fun at(place: Int) = read(turns = turns) { put("wentBack", JSONObject().put("at", place).put("keepsCode", true)) }!!.wentBack
        assertEquals("the empty reply is not kept", ConversationSpec.WentBack(2, keepsCode = true), at(3))
        assertEquals(0, at(0)!!.at)

        val long = read(turns = (1..50).map { turn("user", "message $it") }) { put("wentBack", JSONObject().put("at", 45)) }!!
        assertEquals(40, long.history.size)
        assertFalse(long.showsAll)
        assertEquals("message 45", long.history[long.wentBack!!.at - 1].text)
        assertFalse(long.wentBack!!.keepsCode)
    }

    @Test
    fun aRequestWithoutAMessageCanOnlyGoBack() {
        assertNull(read(message = " "))
        assertTrue(read(message = " ") { put("goesBackOnly", true) }!!.goesBackOnly)
    }

    @Test
    fun anIdThatIsNoFileNameIsNone() {
        assertNull(read { put("id", "../x") })
        assertEquals("", read { put("splitFrom", "../x") }!!.splitFrom)
        assertEquals("a chat is not split off from itself", "", read { put("splitFrom", "c1") }!!.splitFrom)
        assertEquals("c0", read { put("splitFrom", "c0") }!!.splitFrom)
    }
}
