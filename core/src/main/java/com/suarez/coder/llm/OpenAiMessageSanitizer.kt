package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Deterministic last-line-of-defence for OpenAI-compatible `messages` arrays.
 *
 * Providers reject (HTTP 400) a `role:"tool"` message that does not answer a preceding assistant `tool_calls`,
 * and an assistant `tool_calls` entry that has no `tool` answer. Compaction, trimming and provider handoffs can
 * produce both. This pass drops orphaned tool messages and strips unanswered tool calls. Input is not mutated.
 */
object OpenAiMessageSanitizer {
    fun sanitize(messages: List<JSONObject>): List<JSONObject> {
        val out = ArrayList<JSONObject>(messages.size)
        var i = 0
        while (i < messages.size) {
            val m = messages[i]
            val role = m.optString("role")
            val calls = m.optJSONArray("tool_calls")
            if (role == "assistant" && calls != null && calls.length() > 0) {
                val ids = LinkedHashSet<String>()
                for (k in 0 until calls.length()) {
                    calls.optJSONObject(k)?.optString("id")?.takeIf { it.isNotEmpty() }?.let { ids.add(it) }
                }
                var j = i + 1
                val answered = LinkedHashSet<String>()
                val answers = ArrayList<JSONObject>()
                while (j < messages.size && messages[j].optString("role") == "tool") {
                    val id = messages[j].optString("tool_call_id")
                    if (id in ids && answered.add(id)) answers.add(messages[j])
                    j++
                }
                val keptCalls = JSONArray()
                for (k in 0 until calls.length()) {
                    val c = calls.optJSONObject(k) ?: continue
                    if (c.optString("id") in answered) keptCalls.put(c)
                }
                if (keptCalls.length() == calls.length()) {
                    out.add(m)
                } else {
                    val copy = JSONObject(m.toString())
                    if (keptCalls.length() > 0) {
                        copy.put("tool_calls", keptCalls)
                        out.add(copy)
                    } else {
                        copy.remove("tool_calls")
                        val content = copy.opt("content")
                        val hasContent = content != null && content != JSONObject.NULL && content.toString().isNotBlank()
                        if (hasContent) out.add(copy)
                    }
                }
                out.addAll(answers)
                i = j
            } else if (role == "tool") {
                i++ // orphan: no preceding assistant tool_calls consumed it
            } else {
                out.add(m)
                i++
            }
        }
        return out
    }
}
