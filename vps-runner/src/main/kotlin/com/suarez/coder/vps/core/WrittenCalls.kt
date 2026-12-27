package com.suarez.coder.vps.core

import com.suarez.coder.vps.llm.ClaudeMessagesClient
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.security.MessageDigest

/**
 * Tool calls that a model wrote into its text, as `{"name":"read_file","arguments":{...}}`, instead of making them. Cheap
 * models do that now and then, mostly next to real calls. Without this the call is lost, and in a chat the user gets to read it.
 */
internal object WrittenCalls {
    private const val WRAPPING = """(?:\s|,|\[|]|```[a-z]*|</?tool_calls?>)*"""
    private val START = Regex("""(?m)^$WRAPPING\{\s*"(?:name|tool|arguments|parameters)"\s*:""")
    private val BETWEEN = Regex(WRAPPING)
    private val NAME = Regex("""^\{\s*"(?:name|tool)"\s*:\s*"([\w.-]+)"""")

    /** What comes before the first written call of [text], or all of it. */
    fun textBefore(text: String): String = START.find(text)?.let { text.substring(0, it.range.first).trimEnd() } ?: text

    /**
     * [reply] with the calls that end its text made real. The same object when there are none, or when something other than calls
     * to [tools] follows. A call that breaks off leaves the text and is named in [CoreReply.lostCall]: half a file helps nobody,
     * and it would go along with every later request.
     */
    fun recovered(
        reply: CoreReply,
        tools: Set<String>,
    ): CoreReply {
        // What Claude wrote goes back as it came, so nothing can be made of it afterwards.
        if (reply.rawMessage.has(ClaudeMessagesClient.BLOCKS)) return reply
        val start = START.find(reply.text) ?: return reply
        val before = reply.text.substring(0, start.range.first).trimEnd()
        val written = callsOf(reply.text.substring(start.range.first), tools)
        if (written == null) {
            val lost = brokenOff(reply.text.substring(start.range.first), tools) ?: return reply
            val message = JSONObject(reply.rawMessage.toString()).put("content", before.ifEmpty { JSONObject.NULL })
            return reply.copy(text = before, rawMessage = message, lostCall = lost)
        }
        val message = JSONObject(reply.rawMessage.toString())
        val all = JSONArray()
        written.forEach { all.put(asMessage(it)) }
        message.optJSONArray("tool_calls")?.let { made -> for (i in 0 until made.length()) all.put(made.get(i)) }
        message.put("content", before.ifEmpty { JSONObject.NULL }).put("tool_calls", all)
        return reply.copy(text = before, rawMessage = message, toolCalls = written + reply.toolCalls)
    }

    /** The tool of [text] when that is the beginning of one call to it. */
    private fun brokenOff(
        text: String,
        tools: Set<String>,
    ): String? {
        val at = text.indexOf('{')
        if (objectEnd(text, at) != null) return null
        val name = NAME.find(text.substring(at))?.groupValues?.get(1) ?: return null
        return ToolCallNormalizer.normalize(CoreToolCall("", name, JSONObject())).name.takeIf { it in tools }
    }

    /** Null unless [text] is nothing but calls to [tools]. */
    private fun callsOf(
        text: String,
        tools: Set<String>,
    ): List<CoreToolCall>? {
        val calls = ArrayList<CoreToolCall>()
        val id = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(6).joinToString("") { "%02x".format(it) }
        var at = 0
        while (true) {
            at = BETWEEN.matchAt(text, at)?.range?.last?.plus(1) ?: at
            if (at >= text.length) return calls.takeIf { it.isNotEmpty() }
            val end = objectEnd(text, at) ?: return null
            val call = runCatching { JSONTokener(text.substring(at, end)).nextValue() as? JSONObject }.getOrNull() ?: return null
            val name = call.optString("name").ifEmpty { call.optString("tool") }
            val args = argumentsOf(call) ?: return null
            if (ToolCallNormalizer.normalize(CoreToolCall("", name, args)).name !in tools) return null
            calls += CoreToolCall("written_${id}_${calls.size}", name, args)
            at = end
        }
    }

    private fun argumentsOf(call: JSONObject): JSONObject? {
        val value = call.opt("arguments") ?: call.opt("parameters") ?: return null
        return value as? JSONObject ?: runCatching { JSONObject(value.toString()) }.getOrNull()
    }

    /** The end of the JSON object that starts at [from], or null when none does or it is cut off. */
    private fun objectEnd(
        text: String,
        from: Int,
    ): Int? {
        if (text[from] != '{') return null
        var depth = 0
        var quoted = false
        var i = from
        while (i < text.length) {
            when (text[i]) {
                '\\' -> if (quoted) i++
                '"' -> quoted = !quoted
                '{' -> if (!quoted) depth++
                '}' -> if (!quoted && --depth == 0) return i + 1
            }
            i++
        }
        return null
    }

    private fun asMessage(call: CoreToolCall): JSONObject =
        JSONObject()
            .put("id", call.id)
            .put("type", "function")
            .put("function", JSONObject().put("name", call.name).put("arguments", call.args.toString()))
}
