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
    private const val OPENED = "[harness] The picture"
    private const val MAX_TASK_CHARS = 2_000

    /** Room for a full page of text, and for a model that thinks before it writes. */
    const val MAX_TOKENS = 8_000

    /** Told to write one line for each row and no Markdown, Nova answers in 3 seconds instead of 5 and leaves out less. */
    private val SYSTEM =
        """
        You are the eyes of a coding agent that cannot see pictures. Put the picture into words so that the agent can do its work without seeing it.

        - Say first what it is: a screen of an app or website, an error, a diagram, a chart, a photo.
        - Write down every text in it word for word, errors and stack traces in full.
        - For a screen, go from top to bottom, one line for each row of it: the elements with their colours and state. Then name what looks wrong, such as text that is cut off, elements that overlap, uneven spacing or low contrast. When nothing does, say that.
        - For a diagram, name the boxes and what each arrow connects. For a chart or table, give the numbers.

        Write plain text without Markdown. Say everything once, without a summary at the end. Say so where you cannot read something. Do not guess at causes and do not suggest changes.
        """.trimIndent()

    /** What stands above pictures that the worker opened itself. */
    fun opened(names: Collection<String>): String = "$OPENED${if (names.size > 1) "s you opened, in this order" else " you opened"}: ${names.joinToString(", ")}"

    /** [task] is what the job is about, for pictures that come without words of the user. */
    fun question(
        message: UserMessage,
        task: String,
    ): List<JSONObject> {
        val several = message.pictures.size > 1
        val which = if (several) "these ${message.pictures.size} pictures" else "this picture"
        val source = if (isOpened(message)) "The agent opened $which while it worked on the task below." else "The user sent $which with the message below."
        val words = if (isOpened(message)) "${message.text.removePrefix(OPENED)}\n\nTask:\n${task.take(MAX_TASK_CHARS)}" else message.text
        val text = "$source ${if (several) "Describe them one by one. " else ""}Look closest at what it is about.\n\n$words"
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

    /** Puts [words] in the place of the pictures of [message]. */
    fun note(
        words: String,
        message: UserMessage,
    ): String {
        val count = message.pictures.size
        return "[harness] ${attached(message)}You cannot see ${them(count)}, so another model looked at ${them(count)} and wrote down what ${if (count > 1) "they show" else "it shows"}:\n${words.trim()}"
    }

    fun unseen(message: UserMessage): String {
        val count = message.pictures.size
        val then = if (isOpened(message)) "Work without ${them(count)}, and say in the end that nobody looked." else "Tell the user so, and ask for what you need to know in words."
        return "[harness] ${attached(message)}You cannot see ${them(count)}, and no other model of this job could look at ${them(count)}. $then"
    }

    /** True for pictures the worker opened itself, false for those of the user. */
    fun isOpened(message: UserMessage): Boolean = message.text.startsWith(OPENED)

    private fun attached(message: UserMessage) = if (isOpened(message)) "" else "The user attached ${amount(message.pictures.size)}. "

    private fun amount(count: Int) = if (count > 1) "$count pictures" else "a picture"

    private fun them(count: Int) = if (count > 1) "them" else "it"
}
