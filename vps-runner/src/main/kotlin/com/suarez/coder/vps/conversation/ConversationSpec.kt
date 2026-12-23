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
    /** Set once the user went back to an earlier point of the chat. What stood below it is not in [history] any more. */
    val wentBack: WentBack? = null,
    /** The chat that this one was split off from, blank for one that began by itself. The new one starts with the code of that point. */
    val splitFrom: String = "",
    /** The user went back and has said nothing since. The job only takes the chat and its code back. */
    val goesBackOnly: Boolean = false,
) {
    data class Turn(
        val fromUser: Boolean,
        val text: String,
        /** How many pictures were attached. */
        val pictures: Int = 0,
    )

    data class WentBack(
        /** How much of the history was left then. */
        val at: Int,
        /** The user shortened the talk only; the code stays as it is. */
        val keepsCode: Boolean = false,
    )

    /** False when the chat may be longer than what the client sent of it. */
    internal val showsAll: Boolean get() = history.size < MAX_TURNS

    companion object {
        private const val MAX_TURNS = 40
        private const val MAX_TURN_CHARS = 16_000
        private val ID = Regex("[A-Za-z0-9_-]{1,64}")

        /** Null when the request belongs to no chat, or names one with an id that cannot be a file name. */
        fun fromJson(raw: JSONObject?): ConversationSpec? {
            val id = raw?.optString("id")?.trim().orEmpty()
            val message = raw?.optString("message")?.trim().orEmpty()
            val goesBackOnly = raw?.optBoolean("goesBackOnly") == true
            if (raw == null || !ID.matches(id) || message.isEmpty() && !goesBackOnly) return null
            val turns = raw.optJSONArray("history") ?: JSONArray()
            val history =
                (0 until turns.length())
                    .mapNotNull { i ->
                        val turn = turns.optJSONObject(i) ?: return@mapNotNull null
                        val text = turn.optString("text").trim().take(MAX_TURN_CHARS)
                        if (text.isEmpty()) null else i to Turn(turn.optString("role").trim().equals("user", ignoreCase = true), text, turn.optInt("images").coerceAtLeast(0))
                    }.takeLast(MAX_TURNS)
            return ConversationSpec(
                id = id,
                message = message,
                history = history.map { it.second },
                pictures = Picture.listFrom(raw.optJSONArray("images")),
                wentBack = raw.optJSONObject("wentBack")?.let { back -> WentBack(history.count { (i, _) -> i < back.optInt("at") }, back.optBoolean("keepsCode")) },
                splitFrom = raw.optString("splitFrom").trim().takeIf { ID.matches(it) && it != id }.orEmpty(),
                goesBackOnly = goesBackOnly,
            )
        }
    }
}
