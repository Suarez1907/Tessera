package com.suarez.coder.vps.llm

import com.suarez.coder.vps.routing.LlmRequestParams
import org.json.JSONObject

/**
 * The field that carries a model's private reasoning in an OpenAI-compatible message.
 *
 * Servers do not agree on its name: DeepSeek, Moonshot and most vLLM setups read `reasoning_content`, while newer vLLM
 * versions, OpenRouter, Groq and Cerebras answer with `reasoning`. Reading only the first name lost the reasoning of
 * every model behind the others, so the model thought everything through again in each turn. The history always keeps it as
 * `reasoning_content`.
 */
internal object ReasoningField {
    const val STORED = "reasoning_content"
    private const val SHORT = "reasoning"

    /** Endpoints that read an earlier turn's reasoning from `reasoning`; some of them reject the other name. */
    private val READS_SHORT_NAME = listOf("openrouter.ai", "groq.com", "cerebras.ai")

    /** The reasoning in a message or a stream delta. A server that sends both names repeats the text, so one is read. */
    fun textOf(message: JSONObject): String? = message.opt(STORED) as? String ?: message.opt(SHORT) as? String

    /** Gives the reasoning of a received message its stored name. A null one goes: sent back, it is rejected with HTTP 400. */
    fun store(message: JSONObject) {
        val text = textOf(message)
        message.remove(STORED)
        if (message.opt(SHORT) !is JSONObject) message.remove(SHORT)
        if (!text.isNullOrEmpty()) message.put(STORED, text)
    }

    /** Gives an outgoing message the name its endpoint reads. Other makers' models get none there: they need signed reasoning. */
    fun forEndpoint(
        message: JSONObject,
        baseUrl: String,
        model: String,
    ): JSONObject {
        if (READS_SHORT_NAME.none { baseUrl.contains(it, ignoreCase = true) }) return message
        val text = message.remove(STORED) as? String ?: return message
        if (LlmRequestParams.usesVendorSampling(model)) message.put(SHORT, text)
        return message
    }
}
