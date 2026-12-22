package com.suarez.coder.llm

import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.util.TreeMap

/** The model will not answer this request, and asking again changes nothing. [category] is the provider's word for the reason. */
class ModelRefusedException(
    category: String,
) : IOException(if (category.isEmpty()) TEXT else "$TEXT ($category)") {
    companion object {
        const val TEXT = "Model bu isteği güvenlik kuralları gereği yanıtlamadı"
    }
}

/**
 * One answer of Claude's Messages API, put together from the events of its stream. The notes the model writes between its
 * tool calls come as thinking blocks with text. They count as text here, and only a summary of its thoughts as thinking.
 */
class ClaudeAnswer(
    /** True when the request asked for the notes. Any text in a thinking block is one then. */
    private val showsProgress: Boolean,
) {
    /** What one event adds to the answer. */
    sealed interface Piece {
        /** Text for the user. A new block of it begins with an empty line. */
        data class Text(
            val text: String,
        ) : Piece

        data class Thought(
            val text: String,
        ) : Piece

        /** A tool call that begins, or with neither [id] nor [name] the next part of its [arguments]. */
        data class Call(
            val index: Int,
            val arguments: String,
            val id: String? = null,
            val name: String? = null,
        ) : Piece
    }

    /** One block of the answer: as it began, and what came to each of its fields since. */
    private class Block(
        val start: JSONObject,
    ) {
        val added = HashMap<String, StringBuilder>()
        val type: String get() = start.optString("type")

        fun whole(field: String): String = start.optString(field) + (added[field] ?: "")

        /** The block as if it had come in one piece. */
        fun whole(): JSONObject = JSONObject(start.toString()).also { json -> added.keys.filter { it != ARGUMENTS }.forEach { json.put(it, whole(it)) } }
    }

    private val blocks = TreeMap<Int, Block>()
    private var stopDetails: JSONObject? = null
    private var shownBlock = NONE
    private var hasEnded = false

    /** The token counts as the API names them. */
    val usage = JSONObject()

    /** Why the model stopped; empty while it writes. */
    var stopReason = ""
        private set

    /** Takes the next event in. Null when it brings nothing to show. */
    fun add(event: JSONObject): Piece? {
        val index = event.optInt("index")
        when (event.optString("type")) {
            "message_start" -> noteUsage(event.optJSONObject("message")?.optJSONObject("usage"))
            "content_block_start" -> return started(index, event.optJSONObject("content_block") ?: JSONObject())
            "content_block_delta" -> return grown(index, event.optJSONObject("delta") ?: JSONObject())
            "message_delta" -> {
                val delta = event.optJSONObject("delta") ?: JSONObject()
                stopReason = delta.optString("stop_reason")
                stopDetails = delta.optJSONObject("stop_details")
                noteUsage(event.optJSONObject("usage"))
            }
            "message_stop" -> hasEnded = true
        }
        return null
    }

    /** Throws unless this is a whole answer that may be used. */
    fun requireWhole() {
        if (stopReason == "refusal") throw ModelRefusedException(stopDetails?.optString("category").orEmpty())
        if (stopReason.isEmpty() && !hasEnded) throw EOFException("the stream ended in the middle of the answer")
    }

    /**
     * The blocks as the next request has to hold them. Another model may have taken over in the middle: thoughts and calls
     * from before that point are no longer valid. A call that the output limit cut off is left out.
     */
    fun blocks(): List<JSONObject> {
        val handover = blocks.entries.lastOrNull { it.value.type == "fallback" }?.key ?: NONE
        return blocks.mapNotNull { (index, block) ->
            when (block.type) {
                "text" -> block.whole().takeIf { it.optString("text").isNotBlank() }
                "thinking", "redacted_thinking" -> block.whole().takeIf { index > handover }
                "tool_use" -> {
                    val written = block.whole(ARGUMENTS).ifBlank { "{}" }
                    val input = if (JsonSyntax.isObject(written)) JSONObject(written) else JSONObject().put(BROKEN_INPUT, written)
                    val isCutOff = input.has(BROKEN_INPUT) && stopReason != "tool_use"
                    block.whole().put("input", input).takeIf { index > handover && !isCutOff }
                }
                else -> block.whole()
            }
        }
    }

    /** The tool calls among [blocks]. */
    fun calls(): List<ToolCall> = blocks().filter { it.optString("type") == "tool_use" }.map { ToolCall(it.optString("id"), it.optString("name"), it.getJSONObject("input")) }

    fun tokens(): Usage {
        val read = usage.optLong("cache_read_input_tokens")
        val written = usage.optLong("cache_creation_input_tokens")
        return Usage(
            input = usage.optLong("input_tokens") + read + written,
            output = usage.optLong("output_tokens"),
            cached = read,
            actualUsd = Usage.parseCostUsd(usage),
            cacheWrite = written,
        )
    }

    private fun started(
        index: Int,
        block: JSONObject,
    ): Piece? {
        blocks[index] = Block(block)
        return when (block.optString("type")) {
            "tool_use" -> Piece.Call(index, "", block.optString("id"), block.optString("name"))
            "text" -> shown(index, block.optString("text"))
            "thinking" -> thought(index, block.optString("thinking"))
            else -> null
        }
    }

    private fun grown(
        index: Int,
        delta: JSONObject,
    ): Piece? {
        val (type, field) = FIELDS[delta.optString("type")] ?: return null
        val piece = delta.optString(field)
        blocks.getOrPut(index) { Block(JSONObject().put("type", type)) }.added.getOrPut(field) { StringBuilder() }.append(piece)
        return when (field) {
            "text" -> shown(index, piece)
            "thinking" -> thought(index, piece)
            ARGUMENTS -> Piece.Call(index, piece)
            else -> null
        }
    }

    private fun thought(
        index: Int,
        piece: String,
    ): Piece? =
        when {
            piece.isEmpty() || piece == INTERRUPTED -> null
            showsProgress -> shown(index, piece)
            else -> Piece.Thought(piece)
        }

    private fun shown(
        index: Int,
        piece: String,
    ): Piece? {
        if (piece.isEmpty()) return null
        val gap = if (shownBlock == NONE || shownBlock == index) "" else "\n\n"
        shownBlock = index
        return Piece.Text(gap + piece)
    }

    /** The later counts of a stream replace the earlier ones. */
    private fun noteUsage(news: JSONObject?) {
        for (key in news?.keys()?.asSequence().orEmpty()) if (!news!!.isNull(key)) usage.put(key, news.get(key))
    }

    companion object {
        /** The input of a call whose arguments are not JSON, so that the model sees what it wrote. */
        const val BROKEN_INPUT = "INVALID_JSON"

        private const val NONE = -1
        private const val ARGUMENTS = "partial_json"

        /** What each kind of delta belongs to: the type of its block, and the field that grows. */
        private val FIELDS =
            mapOf(
                "text_delta" to ("text" to "text"),
                "thinking_delta" to ("thinking" to "thinking"),
                "signature_delta" to ("thinking" to "signature"),
                "input_json_delta" to ("tool_use" to ARGUMENTS),
            )

        /** Claude's own mark for a note that the output limit cut short. It says nothing to a reader. */
        private const val INTERRUPTED = "This part of the response was interrupted before it finished."
    }
}
