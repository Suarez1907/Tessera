package com.suarez.coder.vps.core

import com.suarez.coder.cost.Pricing
import com.suarez.coder.vps.FreeTierEndpointResolver
import com.suarez.coder.vps.VpsModelBinding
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

        /** AMD Token Lab takes a fiftieth of the input price for a cached token. The price table has its models as free. */
        private const val AMD_CACHED_SHARE = 0.02

        /** What [worker]'s endpoint charges for a cached token, as a share of the price of a new one. */
        fun cachedPriceShareOf(worker: VpsModelBinding): Double {
            if (FreeTierEndpointResolver.isAmdTokenLab(worker.provider, worker.model)) return AMD_CACHED_SHARE
            val price = Pricing.defaultFor(worker.model)
            return if (price.input > 0.0) price.cachedInput / price.input else 1.0
        }

        /**
         * The compaction threshold for a model whose context window is [contextWindow] tokens and that charges
         * [cachedPriceShare] of the price of a new token for a cached one.
         */
        fun compactAtTokensFor(
            contextWindow: Int,
            cachedPriceShare: Double = 1.0,
        ): Long =
            when {
                contextWindow <= 0 -> DEFAULT_COMPACT_AT_TOKENS
                contextWindow >= LARGE_WINDOW && cachedPriceShare <= CHEAP_CACHE_SHARE -> LATE_COMPACT_AT_TOKENS
                else -> minOf(DEFAULT_COMPACT_AT_TOKENS, (contextWindow * WINDOW_SHARE).toLong())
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

    /** One question in a fresh context, for paid layers. Null when the job has no model for it. */
    suspend fun ask(
        purpose: String,
        system: String,
        user: String,
    ): CoreReply? = null

    /** Throws when the job was cancelled or stopped. */
    suspend fun checkpoint() {}

    fun emit(
        type: String,
        payload: JSONObject,
    ) {
    }

    /** Messages the user sent since the last call. */
    fun userMessages(): List<String> = emptyList()

    /** Money the whole job has spent, or null when only the loop's own calls count. */
    fun spentUsd(): Double? = null

    /** True for an error that ends the job. Any other error in a layer only switches that layer off. */
    fun endsJob(t: Throwable): Boolean = t is CancellationException || t is InterruptedException
}

/**
 * The conversation and working state of one job. A delivery gate can call [addUserMessage] with its feedback and run the
 * loop again. Earlier messages keep their bytes, so the provider's prompt cache stays warm.
 */
internal class CoreSession(
    systemText: String,
    val task: String,
    /** Follows the task in the first message, for example what an earlier model left behind. */
    context: String = "",
) {
    val messages: MutableList<JSONObject> =
        mutableListOf(
            JSONObject().put("role", "system").put("content", systemText),
            JSONObject().put("role", "user").put("content", if (context.isBlank()) task else "$task\n\n$context"),
        )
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

    fun addUserMessage(text: String) {
        messages += JSONObject().put("role", "user").put("content", text)
    }
}
