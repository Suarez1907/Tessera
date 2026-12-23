package com.suarez.coder.vps.llm

import org.json.JSONObject

/** What the events in one provider's stream mean. */
internal interface StreamFormat {
    /** The chat-completions chunk that says the same as [event], or null for a mere sign of life. */
    fun chunkOf(event: JSONObject): JSONObject?

    /** The whole answer as a chat-completions body, once the stream has ended. [seen] holds what the chunks added up to. */
    fun answer(seen: OpenAiStreamAccumulator): JSONObject

    /** Servers that stream chat-completions chunks already. */
    object ChatCompletions : StreamFormat {
        override fun chunkOf(event: JSONObject): JSONObject = event

        override fun answer(seen: OpenAiStreamAccumulator): JSONObject = seen.toChatCompletion()
    }
}
