package com.suarez.coder.vps.core

import com.suarez.coder.llm.VisionModels
import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.llm.BedrockConverseClient
import com.suarez.coder.vps.llm.UserMessage
import org.json.JSONObject

/**
 * Lets a worker that cannot see work with the user's pictures: another model of the job looks at them and writes down what
 * they show.
 */
internal object PictureWords {
    const val ROLE = "eyes"
    const val LIMIT_MS = 45_000L

    /** Room for a full page of text, and for a model that thinks before it writes. */
    const val MAX_TOKENS = 8_000

    private val SYSTEM =
        """
        You are the eyes of a coding agent that cannot see pictures. Put the picture into words so that the agent can do its work without seeing it.

        - Say first what it is: a screen of an app or website, an error, a diagram, a chart, a photo.
        - Write down every text in it word for word, errors and stack traces in full.
        - For a screen, go from top to bottom: each element with its place, size, colours and state. Then name what looks wrong, such as text that is cut off, elements that overlap, uneven spacing or low contrast.
        - For a diagram, name the boxes and what each arrow connects. For a chart or table, give the numbers.

        Say so where you cannot read something. Do not guess at causes and do not suggest changes.
        """.trimIndent()

    fun question(message: UserMessage): List<JSONObject> {
        val several = message.pictures.size > 1
        val text = "The user sent ${if (several) "these ${message.pictures.size} pictures" else "this picture"} with the message below. ${if (several) "Describe them one by one. " else ""}Look closest at what the message is about.\n\n${message.text}"
        return listOf(
            JSONObject().put("role", "system").put("content", SYSTEM),
            JSONObject().put("role", "user").put("content", UserMessage(text, message.pictures).content()),
        )
    }

    /**
     * The models that can look at a picture for [blind], in the order to ask them. On Bedrock the small Nova works with the
     * job's own key. It read two screenshots of this app in 6 seconds each and missed one of 27 texts, a quotation mark;
     * Grok 4.1 Fast took 14 and 30 seconds and missed six, and Kimi K2.7 left one of its two answers empty.
     */
    fun eyesFor(
        blind: VpsModelBinding,
        others: List<VpsModelBinding>,
    ): List<VpsModelBinding> {
        val all = (listOf(blind) + others).filter { it.model.isNotBlank() && it.baseUrl.isNotBlank() }
        val nova = all.firstOrNull { "bedrock-runtime.us-" in it.baseUrl }?.copy(role = ROLE, model = BedrockConverseClient.NOVA_2_LITE_MODEL, effort = "")
        return (listOfNotNull(nova) + all.filter { VisionModels.canSee(it.model) })
            .filter { it.model != blind.model || it.baseUrl != blind.baseUrl }
            .distinctBy { it.baseUrl to it.model }
    }

    fun note(
        words: String,
        count: Int,
    ): String = "[harness] The user attached ${amount(count)}. You cannot see ${them(count)}, so another model looked at ${them(count)} and wrote down what ${if (count > 1) "they show" else "it shows"}:\n${words.trim()}"

    fun unseen(count: Int): String =
        "[harness] The user attached ${amount(count)}. You cannot see ${them(count)}, and no other model of this job could look at ${them(count)}. Tell the user so, and ask for what you need to know in words."

    private fun amount(count: Int) = if (count > 1) "$count pictures" else "a picture"

    private fun them(count: Int) = if (count > 1) "them" else "it"
}
