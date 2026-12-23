package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject
import java.util.TreeMap

/**
 * Rebuilds one OpenAI chat-completions answer from its SSE chunks (`choices[0].delta`).
 * [toChatCompletion] returns the same JSON shape a non-streaming response has, so the caller's parser does not change:
 * content and reasoning are joined, tool-call argument deltas are joined by their `index`, and usage comes
 * from the final chunk that carries it (`stream_options.include_usage`).
 */
class OpenAiStreamAccumulator {
    private class CallParts {
        var id: String = ""
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private val content = StringBuilder()
    private val thoughts = StringBuilder()
    private val calls = TreeMap<Int, CallParts>()
    private var finishReason: String? = null
    private var usage: JSONObject? = null
    private var chunkCount = 0

    /** Number of chunks received so far. */
    val chunks: Int get() = chunkCount

    /** The answer and the thoughts as far as they have come. */
    val text: String get() = content.toString()
    val reasoning: String get() = thoughts.toString()

    /** The tool call that is being written, blank before the first one, and the length of its arguments so far. */
    val openCall: String get() = calls.lastEntry()?.value?.name?.toString().orEmpty()
    val openCallChars: Int get() = calls.lastEntry()?.value?.arguments?.length ?: 0

    /** Characters of reasoning so far; 0 as soon as the answer itself has begun. */
    val thinkingChars: Int get() = if (content.isBlank() && calls.isEmpty()) thoughts.length else 0

    /** True when the server has said nothing yet that makes up an answer: no text, no call, no end mark and no bill. */
    val isUnanswered: Boolean get() = finishReason == null && usage == null && content.isBlank() && calls.isEmpty()

    /** True when [cutOff] ended the answer, and not the server. */
    var isCutOff: Boolean = false
        private set

    /** Ends the answer here, as the server's output limit would. The server's own token count is lost with the rest of the stream. */
    fun cutOff() {
        isCutOff = true
        finishReason = "length"
        if (usage == null) usage = JSONObject().put("completion_tokens", (content.length + thoughts.length) / CHARS_PER_TOKEN)
    }

    fun add(chunk: JSONObject) {
        chunkCount++
        chunk.optJSONObject("usage")?.let { usage = it }
        val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return
        nonNullString(choice, "finish_reason")?.takeIf { it.isNotBlank() }?.let { finishReason = it }
        val delta = choice.optJSONObject("delta") ?: return
        nonNullString(delta, "content")?.let { content.append(it) }
        ReasoningField.textOf(delta)?.let { thoughts.append(it) }
        val arr = delta.optJSONArray("tool_calls") ?: return
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val index = entry.optInt("index", i)
            val parts = calls.getOrPut(index) { CallParts() }
            nonNullString(entry, "id")?.takeIf { it.isNotBlank() }?.let { parts.id = it }
            val fn = entry.optJSONObject("function") ?: continue
            nonNullString(fn, "name")?.let { parts.name.append(it) }
            nonNullString(fn, "arguments")?.let { parts.arguments.append(it) }
        }
    }

    fun toChatCompletion(): JSONObject {
        val message = JSONObject().put("role", "assistant")
        message.put("content", if (content.isEmpty() && calls.isNotEmpty()) JSONObject.NULL else content.toString())
        if (thoughts.isNotEmpty()) message.put(ReasoningField.STORED, reasoning)
        if (calls.isNotEmpty()) {
            val arr = JSONArray()
            calls.values.forEachIndexed { i, c ->
                arr.put(
                    JSONObject()
                        .put("id", c.id.ifBlank { "call_$i" })
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject().put("name", c.name.toString()).put("arguments", c.arguments.toString()),
                        ),
                )
            }
            message.put("tool_calls", arr)
        }
        val choice =
            JSONObject()
                .put("index", 0)
                .put("message", message)
                .put("finish_reason", finishReason ?: JSONObject.NULL)
        return JSONObject().put("choices", JSONArray().put(choice)).also { out ->
            usage?.let { out.put("usage", it) }
        }
    }

    private fun nonNullString(obj: JSONObject, key: String): String? =
        if (obj.has(key) && !obj.isNull(key)) obj.optString(key) else null

    private companion object {
        const val CHARS_PER_TOKEN = 4
    }
}
