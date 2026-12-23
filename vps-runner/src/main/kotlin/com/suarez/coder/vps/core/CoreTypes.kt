package com.suarez.coder.vps.core

import com.suarez.coder.cost.Pricing
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.vps.FreeTierEndpointResolver
import com.suarez.coder.vps.VpsModelBinding
import com.suarez.coder.vps.llm.ClaudeMessagesClient
import com.suarez.coder.vps.llm.Picture
import com.suarez.coder.vps.llm.PictureParts
import com.suarez.coder.vps.llm.UserMessage
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** One tool call the model asked for. */
internal data class CoreToolCall(
    val id: String,
    val name: String,
    val args: JSONObject,
)

/** A tool call of the current turn with the text the model got back. */
internal data class CoreToolResult(
    val call: CoreToolCall,
    val text: String,
)

/** One model reply with its usage. [truncated] is true when the reply was cut at the output cap. */
internal data class CoreReply(
    val text: String,
    val rawMessage: JSONObject,
    val toolCalls: List<CoreToolCall> = emptyList(),
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val costUsd: Double = 0.0,
    val truncated: Boolean = false,
)

/** Why the loop stopped. [wire] is the name used in events and benchmark records. */
internal enum class CoreStop(
    val wire: String,
) {
    FINISHED("completed"),

    /** The user's message needed an answer and no change, see [CoreHarness.Setup.talk]. */
    ANSWERED("answered"),
    BUDGET("budget_limit"),
    TURNS("max_turns"),
    EMPTY("empty_response"),
}

/** Result of one [CoreLoop.run]. */
internal data class CoreOutcome(
    val stop: CoreStop,
    val summary: String,
    val turns: Int,
    val toolCalls: Int,
    val changedFiles: List<String>,
    val costUsd: Double,
    /** True when a build or test the harness saw passed on exactly the final files. */
    val verified: Boolean,
)

internal data class CoreLimits(
    val maxTurns: Int = DEFAULT_MAX_TURNS,
    /** Cap for the whole job; 0 means no cap. */
    val maxBudgetUsd: Double = 0.0,
    val compactAtTokens: Long = DEFAULT_COMPACT_AT_TOKENS,
    val keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
) {
    companion object {
        const val DEFAULT_MAX_TURNS = 120

        /** Compaction rewrites the cached history, so it starts late. A model with a small window starts earlier. */
        const val DEFAULT_COMPACT_AT_TOKENS = 150_000L
        const val DEFAULT_KEEP_RECENT_MESSAGES = 20

        /** Turns a repair pass gets on top, so feedback that arrives late in a job can still be handled. */
        const val REPAIR_TURNS = 25
        private const val WINDOW_SHARE = 0.7

        /**
         * The threshold for a model with a large window that takes a cached token for next to nothing. A long history is
         * then cheaper than reading the files again that a compaction took away.
         */
        const val LATE_COMPACT_AT_TOKENS = 240_000L
        private const val LARGE_WINDOW = 500_000
        private const val CHEAP_CACHE_SHARE = 0.05

        /** The next prompt may be a good deal longer than the last one. */
        private const val PRICE_STEP_SHARE = 0.85

        /** AMD Token Lab takes a fiftieth of the input price for a cached token. The price table has its models as free. */
        private const val AMD_CACHED_SHARE = 0.02

        /** Most providers keep it in memory for some minutes; DeepSeek keeps it on disk for hours. */
        private const val CACHE_LIFETIME_MS = 5L * 60 * 1000
        private const val DISK_CACHE_LIFETIME_MS = 6L * 60 * 60 * 1000

        /** What [worker]'s endpoint charges for a cached token, as a share of the price of a new one. */
        fun cachedPriceShareOf(worker: VpsModelBinding): Double {
            if (FreeTierEndpointResolver.isAmdTokenLab(worker.provider, worker.model)) return AMD_CACHED_SHARE
            val price = Pricing.defaultFor(worker.model)
            return if (price.input > 0.0) price.cachedInput / price.input else 1.0
        }

        /** How long [worker]'s provider goes on reading a conversation from its cache after the last call. */
        fun cacheLifetimeMsOf(worker: VpsModelBinding): Long = if ("api.deepseek.com" in worker.baseUrl) DISK_CACHE_LIFETIME_MS else CACHE_LIFETIME_MS

        /** The compaction threshold for [worker]. */
        fun compactAtTokensOf(worker: VpsModelBinding): Long =
            compactAtTokensFor(ModelPresetRegistry.resolve(worker.model).contextWindow, cachedPriceShareOf(worker), Pricing.defaultFor(worker.model).longPromptFrom)

        /**
         * The compaction threshold for a model whose context window is [contextWindow] tokens, that charges [cachedPriceShare]
         * of the price of a new token for a cached one, and that raises its prices for prompts beyond [dearerFrom] tokens.
         */
        fun compactAtTokensFor(
            contextWindow: Int,
            cachedPriceShare: Double = 1.0,
            dearerFrom: Long? = null,
        ): Long {
            val limit =
                when {
                    contextWindow <= 0 -> DEFAULT_COMPACT_AT_TOKENS
                    contextWindow >= LARGE_WINDOW && cachedPriceShare <= CHEAP_CACHE_SHARE -> LATE_COMPACT_AT_TOKENS
                    else -> minOf(DEFAULT_COMPACT_AT_TOKENS, (contextWindow * WINDOW_SHARE).toLong())
                }
            return if (dearerFrom == null) limit else minOf(limit, (dearerFrom * PRICE_STEP_SHARE).toLong())
        }
    }
}

/** What the loop needs from the job around it. */
internal interface CoreHost {
    /** Sends the conversation to the worker model. */
    suspend fun callWorker(
        messages: List<JSONObject>,
        tools: JSONArray,
    ): CoreReply

    /** The stronger model the job has beside its worker, or null when there is none. */
    val architect: String? get() = null

    /** One question in a fresh context, for paid layers. Null when the job has no model for it or the model gave no answer. */
    suspend fun ask(
        purpose: String,
        system: String,
        user: String,
    ): CoreReply? = null

    /** Throws when the job was cancelled or stopped. */
    suspend fun checkpoint() {}

    /** Called before a tool runs. [heavy] stands for one that changes files or builds; the host may hold it back until the machine has room. */
    suspend fun beforeTool(heavy: Boolean) {}

    fun emit(
        type: String,
        payload: JSONObject,
    ) {
    }

    /** Messages the user sent since the last call. */
    suspend fun userMessages(): List<UserMessage> = emptyList()

    /** [message] as the worker can take it: with words in the place of pictures when it cannot see. */
    suspend fun forWorker(message: UserMessage): UserMessage = message

    /** What the pictures of [message] show, for a worker that turned out not to see them. */
    suspend fun inWords(message: UserMessage): String = PictureWords.unseen(message)

    /** Keeps a [picture] the worker looked at for the user, and returns its number in the job. Null when nobody could ask for it. */
    fun keepPicture(picture: Picture): Int? = null

    /** True when the worker took back all of the change that its pull request brings. What is left are the files of the base branch, so there is nothing to check. */
    fun isTakenBack(): Boolean = false

    /** Money the whole job has spent, or null when only the loop's own calls count. */
    fun spentUsd(): Double? = null

    /** True for an error that ends the job. Any other error in a layer only switches that layer off. */
    fun endsJob(t: Throwable): Boolean = t is CancellationException || t is InterruptedException
}

/**
 * The conversation and working state of one job. A delivery gate can call [addUserMessage] with its feedback and run the
 * loop again. Earlier messages keep their bytes, so the provider's prompt cache stays warm.
 */
internal class CoreSession private constructor(
    val messages: MutableList<JSONObject>,
    val task: String,
    /** Where [task] stands in [messages]. Everything before it is from earlier jobs of the same chat. */
    val taskAt: Int,
) {
    /** A new conversation. [context] follows the task in its message, for example what an earlier model left behind. */
    constructor(systemText: String, task: String, context: String = "", pictures: List<Picture> = emptyList()) :
        this(mutableListOf(message("system", systemText), message("user", UserMessage(withContext(task, context), pictures).content())), task, 1)

    /** True when the conversation began in an earlier job. */
    val isContinued: Boolean get() = taskAt > 1
    val work = WorkState()
    val disabledLayers: MutableSet<String> = linkedSetOf()
    var turns = 0
    var toolCalls = 0
    var costUsd = 0.0

    /** Size of the first [countedMessages] messages as the provider counted them; 0 before the first call. */
    var contextTokens = 0L
    var countedMessages = 0
    var lastSummary = ""
    var finishRejections = 0

    /** What the tools answered in the current turn, for [CoreLayer.afterTurn]. */
    var turnResults: List<CoreToolResult> = emptyList()

    /** How often old tool output in this conversation was shortened. */
    var compactions = 0

    /** The turn in which a layer last told the model to change its ways, so that two layers do not do so at once. */
    var advisedAtTurn = 0

    /** How often [CoreLoop.run] started on this conversation: once for the work, once more each time a gate sent it back. */
    var passes = 0

    fun addUserMessage(
        text: String,
        pictures: List<Picture> = emptyList(),
    ) {
        messages += message("user", UserMessage(text, pictures).content())
    }

    /**
     * Shows the worker pictures that it opened itself. When they get too many for one request, those from before give way,
     * all at once, because each time costs the provider's cache. The worker can open them again; the user's pictures stay.
     */
    fun show(opened: UserMessage) {
        val before = messages.indices.filter { PictureParts.isPictured(messages[it]) && PictureWords.isOpened(PictureParts.read(messages[it])) }
        val chars = before.sumOf { PictureParts.charsIn(messages[it]) } + opened.pictures.sumOf { it.data.length }
        if (before.size >= MAX_SHOWN || chars > MAX_SHOWN_CHARS) for (i in before) messages[i] = PictureParts.inWords(messages[i], SHOWN_BEFORE)
        addUserMessage(opened.text, opened.pictures)
    }

    /** What the user said while the work was going on. */
    fun hear(message: UserMessage) = addUserMessage(CoreLoop.USER_MESSAGE_PREFIX + message.text, message.pictures)

    /** The same conversation for another worker. What the two do from here on stays apart. */
    fun copy(): CoreSession =
        CoreSession(messages.toMutableList(), task, taskAt).also {
            it.contextTokens = contextTokens
            it.countedMessages = countedMessages
        }

    /** Leaves out what the model thought to itself; what it said and did stays. */
    fun forgetThoughts() {
        val said = HistoryCompactor.withoutReasoning(messages)
        messages.clear()
        messages += said
    }

    /** Makes a conversation whole again that was stopped in the middle of a turn. */
    fun closeOpenCalls() {
        val whole = withAnswers(messages, STOPPED)
        messages.clear()
        messages += whole
    }

    /** Puts [words] in the place of every picture. False when there are none. */
    suspend fun replacePictures(words: suspend (UserMessage) -> String): Boolean {
        val pictured = messages.indices.filter { PictureParts.isPictured(messages[it]) }
        for (i in pictured) messages[i] = PictureParts.inWords(messages[i], words(PictureParts.read(messages[i])))
        return pictured.isNotEmpty()
    }

    /** Takes the blocks Claude signed out of every message; its text and calls stay. False when there are none. */
    fun forgetSignedThoughts(): Boolean {
        val signed = messages.indices.filter { messages[it].has(ClaudeMessagesClient.BLOCKS) }
        for (i in signed) messages[i] = JSONObject(messages[i].toString()).also { it.remove(ClaudeMessagesClient.BLOCKS) }
        return signed.isNotEmpty()
    }

    companion object {
        private const val MAX_SHOWN = 12
        private const val MAX_SHOWN_CHARS = 8_000_000L
        private const val SHOWN_BEFORE = "[No longer shown, to make room for newer ones. Open it again if you need it.]"

        private const val STOPPED = "[harness] Stopped before this ran."

        /** Every call needs an answer, or the provider refuses the conversation: [words] stand for the ones that never ran. */
        fun withAnswers(
            messages: List<JSONObject>,
            words: String,
        ): List<JSONObject> {
            val answered = messages.mapNotNullTo(HashSet()) { it.optString("tool_call_id").ifEmpty { null } }
            return messages.flatMap { message ->
                val calls = message.optJSONArray("tool_calls") ?: return@flatMap listOf(message)
                val open = (0 until calls.length()).map { calls.getJSONObject(it) }.filter { it.optString("id") !in answered }
                listOf(message) +
                    open.map {
                        JSONObject().put("role", "tool").put("tool_call_id", it.optString("id")).put("name", it.optJSONObject("function")?.optString("name").orEmpty()).put("content", words)
                    }
            }
        }

        /** Goes on with the [earlier] messages of a chat; [task] is what the user says now. */
        fun continuing(
            earlier: List<JSONObject>,
            earlierTokens: Long,
            task: String,
            context: String = "",
            pictures: List<Picture> = emptyList(),
        ) = CoreSession((earlier + message("user", UserMessage(withContext(task, context), pictures).content())).toMutableList(), task, earlier.size).also {
            it.contextTokens = earlierTokens
            it.countedMessages = earlier.size
        }

        private fun message(
            role: String,
            content: Any,
        ) = JSONObject().put("role", role).put("content", content)

        private fun withContext(
            task: String,
            context: String,
        ) = if (context.isBlank()) task else "$task\n\n$context"
    }
}
