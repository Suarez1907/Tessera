package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.util.TreeMap

/**
 * An answer of Bedrock's `converse-stream`, told in chat-completions chunks while it is written. At the end the events are
 * put together to the body that `converse` would have sent, so the finished answer is read the way it always was.
 */
internal class ConverseStream : StreamFormat {
    private class Block {
        val text = StringBuilder()
        val thought = StringBuilder()
        val signature = StringBuilder()
        val redacted = StringBuilder()
        val input = StringBuilder()
        var call: JSONObject? = null
        var hasText = false
    }

    private val blocks = TreeMap<Int, Block>()
    private var stopReason: String? = null
    private var usage: JSONObject? = null

    override fun chunkOf(event: JSONObject): JSONObject? {
        val index = event.optInt("contentBlockIndex")
        return when (event.optString("type")) {
            "contentBlockStart" -> {
                val call = event.optJSONObject("start")?.optJSONObject("toolUse") ?: return JSONObject()
                blockAt(index).call = call
                callChunk(index, JSONObject().put("name", call.optString("name")), call.optString("toolUseId"))
            }
            "contentBlockDelta" -> event.optJSONObject("delta")?.let { added(index, it) } ?: JSONObject()
            "messageStop" -> JSONObject().also { stopReason = event.optString("stopReason") }
            "metadata" -> JSONObject().also { usage = event.optJSONObject("usage") }
            else -> JSONObject()
        }
    }

    private fun added(
        index: Int,
        delta: JSONObject,
    ): JSONObject {
        val block = blockAt(index)
        if (delta.has("text")) {
            block.hasText = true
            block.text.append(delta.getString("text"))
            return chunk(JSONObject().put("content", delta.getString("text")))
        }
        delta.optJSONObject("toolUse")?.let { more ->
            block.input.append(more.optString("input"))
            return callChunk(index, JSONObject().put("arguments", more.optString("input")))
        }
        val thought = delta.optJSONObject("reasoningContent") ?: return JSONObject()
        block.signature.append(thought.optString("signature"))
        block.redacted.append(thought.optString("redactedContent"))
        block.thought.append(thought.optString("text"))
        return if (thought.has("text")) chunk(JSONObject().put("reasoning_content", thought.getString("text"))) else JSONObject()
    }

    override fun answer(seen: OpenAiStreamAccumulator): JSONObject {
        if (seen.isCutOff) return seen.toChatCompletion()
        // Without its end mark a call may lack half of its arguments, so what came is no answer. The caller asks again.
        if (stopReason == null) throw EOFException("the stream ended in the middle of the answer")
        val content = JSONArray()
        blocks.values.forEach { block -> blockOf(block)?.let(content::put) }
        val body =
            JSONObject()
                .put("output", JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content)))
                .put("stopReason", stopReason)
        usage?.let { body.put("usage", it) }
        return JSONObject(BedrockConverseClient.toOpenAiShape(body.toString()))
    }

    private fun blockOf(block: Block): JSONObject? {
        val call = block.call
        return when {
            call != null -> JSONObject().put("toolUse", JSONObject(call.toString()).put("input", argumentsOf(block.input)))
            block.redacted.isNotEmpty() -> reasoning("redactedContent", block.redacted.toString())
            block.thought.isNotEmpty() || block.signature.isNotEmpty() -> {
                val said = JSONObject().put("text", block.thought.toString())
                if (block.signature.isNotEmpty()) said.put("signature", block.signature.toString())
                reasoning("reasoningText", said)
            }
            block.hasText -> JSONObject().put("text", block.text.toString())
            else -> null
        }
    }

    private fun reasoning(
        kind: String,
        value: Any,
    ): JSONObject = JSONObject().put("reasoningContent", JSONObject().put(kind, value))

    /** An answer that hit the output limit can end in the middle of its arguments. */
    private fun argumentsOf(written: CharSequence): JSONObject = runCatching { JSONObject(written.toString()) }.getOrElse { JSONObject() }

    private fun blockAt(index: Int): Block = blocks.getOrPut(index) { Block() }

    private fun callChunk(
        index: Int,
        function: JSONObject,
        id: String = "",
    ): JSONObject = chunk(JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("index", index).put("id", id).put("function", function))))

    private fun chunk(delta: JSONObject): JSONObject = JSONObject().put("choices", JSONArray().put(JSONObject().put("delta", delta)))
}
