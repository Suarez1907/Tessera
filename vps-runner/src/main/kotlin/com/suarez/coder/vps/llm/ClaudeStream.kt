package com.suarez.coder.vps.llm

import com.suarez.coder.llm.ClaudeAnswer
import com.suarez.coder.llm.ClaudeAnswer.Piece
import org.json.JSONArray
import org.json.JSONObject

/** An answer of Claude, told in chat-completions chunks. */
internal class ClaudeStream(
    /** True when the request asked for the notes the model writes between its tool calls. */
    showsProgress: Boolean,
) : StreamFormat {
    private val answer = ClaudeAnswer(showsProgress)

    override fun chunkOf(event: JSONObject): JSONObject? {
        val type = event.optString("type")
        if (type == "ping") return null
        return when (val piece = answer.add(event)) {
            is Piece.Text -> chunk(JSONObject().put("content", piece.text))
            is Piece.Thought -> chunk(JSONObject().put("reasoning_content", piece.text))
            is Piece.Call -> chunk(JSONObject().put("tool_calls", JSONArray().put(callOf(piece))))
            null -> if (type == "message_delta") chunk(JSONObject(), finishReason()).put("usage", answer.usage) else JSONObject()
        }
    }

    override fun answer(seen: OpenAiStreamAccumulator): JSONObject {
        answer.requireWhole()
        val kept = answer.blocks()
        val whole = seen.toChatCompletion()
        val message = whole.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
        val ids = kept.filter { it.optString("type") == "tool_use" }.mapTo(HashSet()) { it.optString("id") }
        val calls = message.optJSONArray("tool_calls") ?: JSONArray()
        val made = (0 until calls.length()).map { calls.getJSONObject(it) }.filter { it.optString("id") in ids }
        if (made.isEmpty()) message.remove("tool_calls") else message.put("tool_calls", JSONArray(made))
        if (kept.isNotEmpty()) message.put(ClaudeMessagesClient.BLOCKS, JSONArray(kept))
        return whole
    }

    private fun callOf(piece: Piece.Call): JSONObject {
        val function = JSONObject().put("arguments", piece.arguments)
        piece.name?.let { function.put("name", it) }
        val call = JSONObject().put("index", piece.index).put("function", function)
        return if (piece.id == null) call else call.put("id", piece.id)
    }

    private fun chunk(
        delta: JSONObject,
        finishReason: String? = null,
    ): JSONObject = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", delta).put("finish_reason", finishReason ?: JSONObject.NULL)))

    private fun finishReason(): String =
        when (answer.stopReason) {
            "tool_use" -> "tool_calls"
            "max_tokens", "model_context_window_exceeded" -> "length"
            else -> "stop"
        }
}
