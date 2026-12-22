package com.suarez.coder.vps

import com.suarez.coder.vps.core.WrittenCalls
import com.suarez.coder.vps.llm.OpenAiStreamAccumulator
import org.json.JSONObject

/**
 * What the model is writing right now, for clients that show it while it grows. Nothing here is stored: the finished reply
 * and every tool call arrive as events of their own. All state is guarded by [monitor], the lock clients wait on for events.
 */
class LiveReply(
    private val monitor: Any,
    private val redact: (String) -> String,
    private val clockNs: () -> Long = System::nanoTime,
) {
    /** How much of the reply one client has been sent. */
    class Seen {
        internal var version = 0
        internal var call = 0
        internal var text = ""
    }

    private var version = 0
    private var call = 0
    private var text = ""
    private var thought = ""
    private var tool = ""
    private var toolChars = 0
    private var publishedNs = 0L

    /** A new model call begins. Clients can say so even when its provider sends the reply in one piece. */
    fun begin() =
        synchronized(monitor) {
            call++
            publish("", "", "", 0)
        }

    /** Called for every piece of the reply. Clients are woken a few times a second, not for each word. */
    fun update(reply: OpenAiStreamAccumulator) {
        if (clockNs() - publishedNs < MIN_GAP_NS) return
        val shown = redact(WrittenCalls.textBefore(reply.text))
        // Thoughts and arguments change with every piece, so one line and a size are all a client needs of them.
        val line = if (shown.isBlank()) redact(reply.reasoning.takeLast(MAX_THOUGHT_CHARS * 2).trim().substringAfterLast('\n').takeLast(MAX_THOUGHT_CHARS)) else ""
        synchronized(monitor) { publish(shown, line, reply.openCall, reply.openCallChars) }
    }

    private fun publish(
        text: String,
        thought: String,
        tool: String,
        toolChars: Int,
    ) {
        this.text = text
        this.thought = thought
        this.tool = tool
        this.toolChars = toolChars
        version++
        publishedNs = clockNs()
        (monitor as Object).notifyAll()
    }

    /** True when [seen] lacks something. The caller holds [monitor]. */
    fun hasNewsFor(seen: Seen): Boolean = seen.version != version

    /** What [seen] lacks, or null. `offset` says where `text` goes on: a client keeps that many characters of what it has. */
    fun newsFor(seen: Seen): JSONObject? =
        synchronized(monitor) {
            if (!hasNewsFor(seen)) return null
            val offset = if (seen.call == call && text.startsWith(seen.text)) seen.text.length else 0
            seen.version = version
            seen.call = call
            seen.text = text
            JSONObject()
                .put("call", call)
                .put("offset", offset)
                .put("text", text.substring(offset))
                .put("thought", thought)
                .put("tool", tool)
                .put("toolChars", toolChars)
        }

    private companion object {
        const val MIN_GAP_NS = 100_000_000L
        const val MAX_THOUGHT_CHARS = 160
    }
}
