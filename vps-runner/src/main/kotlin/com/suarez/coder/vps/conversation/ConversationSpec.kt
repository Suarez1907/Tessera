package com.suarez.coder.vps.conversation

import com.suarez.coder.vps.llm.Picture
import org.json.JSONArray
import org.json.JSONObject

/**
 * The chat a job belongs to. A client that sends it posts every message of the user as a job of its own, talk and work
 * alike: the model decides what the message needs, and the next job of the same chat goes on where this one stopped.
 */
data class ConversationSpec(
    val id: String,
    /** The message just as the user wrote it. The job's prompt may say more, for a runner that keeps no conversations. */
    val message: String,
    /** What was said before this message, oldest first, as the client shows it. */
    val history: List<Turn> = emptyList(),
    /** What the user attached to this message. Megabytes, so the job lets go of them when it ends. */
    var pictures: List<Picture> = emptyList(),
) {
    data class Turn(
        val fromUser: Boolean,
        val text: String,
    )

    companion object {
        private const val MAX_TURNS = 40
        private const val MAX_TURN_CHARS = 16_000
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Null when the request belongs to no chat, or names one with an id that cannot be a file name. */
        fun fromJson(raw: JSONObject?): ConversationSpec? {
            val id = raw?.optString("id")?.trim().orEmpty()
            val message = raw?.optString("message")?.trim().orEmpty()
            if (!ID.matches(id) || message.isEmpty()) return null
            val turns = raw?.optJSONArray("history") ?: JSONArray()
            val history =
                (0 until turns.length()).mapNotNull { i ->
                    val turn = turns.optJSONObject(i) ?: return@mapNotNull null
                    val text = turn.optString("text").trim().take(MAX_TURN_CHARS)
                    if (text.isEmpty()) null else Turn(turn.optString("role").trim().equals("user", ignoreCase = true), text)
                }
            return ConversationSpec(id, message, history.takeLast(MAX_TURNS), Picture.listFrom(raw?.optJSONArray("images")))
        }
    }
}
