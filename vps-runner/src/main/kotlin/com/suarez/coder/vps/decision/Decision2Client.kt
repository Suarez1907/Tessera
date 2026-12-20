package com.suarez.coder.vps.decision

import com.suarez.coder.llm.Http
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Switches for the VPS micro-decision layer. [enabled] is off unless `TESSERA_DECISION2_ENABLED` says otherwise, so a
 * default run never calls the API. [usdPerMillionInputTokens] is the price used for the cost estimate; 0 means the
 * free tier.
 */
data class Decision2Config(
    val enabled: Boolean,
    val apiKey: String?,
    val model: String = DEFAULT_MODEL,
    val timeoutMs: Long = TIMEOUT_MS,
    val usdPerMillionInputTokens: Double = 0.0,
) {
    val configured: Boolean get() = !apiKey.isNullOrBlank()

    /** Never prints the API key. */
    override fun toString(): String = "Decision2Config(enabled=$enabled, configured=$configured, model=$model, timeoutMs=$timeoutMs)"

    companion object {
        const val DEFAULT_MODEL = "gemini-decision-2"

        /** Hard limit for one micro-decision call. */
        const val TIMEOUT_MS = 5_000L

        private val TRUE_VALUES = setOf("1", "true", "yes", "on")

        /**
         * Reads `TESSERA_DECISION2_ENABLED`, `GEMINI_DECISION2_API_KEY` (falls back to `GEMINI_API_KEY`),
         * `TESSERA_DECISION2_MODEL` and `TESSERA_DECISION2_USD_PER_MTOK`. Anything unset or malformed keeps the safe default.
         */
        fun fromEnv(envProvider: (String) -> String?): Decision2Config {
            val key =
                listOf("GEMINI_DECISION2_API_KEY", "GEMINI_API_KEY")
                    .asSequence()
                    .mapNotNull { envProvider(it)?.trim() }
                    .firstOrNull { it.isNotEmpty() }
            val model = envProvider("TESSERA_DECISION2_MODEL")?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_MODEL
            val price =
                envProvider("TESSERA_DECISION2_USD_PER_MTOK")?.trim()?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            return Decision2Config(
                enabled = parseFlag(envProvider("TESSERA_DECISION2_ENABLED")),
                apiKey = key,
                model = model,
                timeoutMs = TIMEOUT_MS,
                usdPerMillionInputTokens = price,
            )
        }

        internal fun parseFlag(raw: String?): Boolean = raw?.trim()?.lowercase(Locale.ROOT) in TRUE_VALUES
    }
}

private val QUESTION_KEY = Regex("""[A-Za-z0-9_-]{1,64}""")

/** One closed-set question. [key] is a short id that the answer is returned under. */
sealed interface Decision2Question {
    val key: String
    val instructions: String
}

/** A yes/no question. */
data class BooleanQuestion(
    override val key: String,
    override val instructions: String,
) : Decision2Question {
    init {
        checkCommon(key, instructions)
    }
}

/** A pick from [options] (option key to description). */
data class ChoiceQuestion(
    override val key: String,
    override val instructions: String,
    val options: Map<String, String>,
) : Decision2Question {
    init {
        checkCommon(key, instructions)
        require(options.size >= 2) { "a choice question needs at least two options" }
        options.keys.forEach { require(QUESTION_KEY.matches(it)) { "invalid option key: $it" } }
    }
}

/** A rubric question. [levels] runs from the lowest level (index 0) to the highest. */
data class ScoreQuestion(
    override val key: String,
    override val instructions: String,
    val levels: List<String>,
) : Decision2Question {
    init {
        checkCommon(key, instructions)
        require(levels.size >= 2) { "a score question needs at least two levels" }
    }
}

private fun checkCommon(
    key: String,
    instructions: String,
) {
    require(QUESTION_KEY.matches(key)) { "invalid question key: $key" }
    require(instructions.isNotBlank()) { "instructions must not be blank" }
}

sealed interface Decision2Answer {
    val confidence: Double
}

data class BooleanAnswer(
    val yes: Boolean,
    /** Probability that the answer is yes, from 0 to 1. */
    val yesProbability: Double,
    override val confidence: Double,
) : Decision2Answer

data class ChoiceAnswer(
    val choice: String,
    override val confidence: Double,
) : Decision2Answer

data class ScoreAnswer(
    /** Probability-weighted level index, from 0 to [maxLevel]. */
    val expectedLevel: Double,
    val maxLevel: Int,
    override val confidence: Double,
) : Decision2Answer {
    /** The expected level scaled to 0 (lowest) through 1 (highest). */
    val normalized: Double get() = (expectedLevel / maxLevel).coerceIn(0.0, 1.0)
}

sealed interface Decision2Result {
    data class Answered(
        val answers: Map<String, Decision2Answer>,
        val inputTokens: Long,
        val costUsd: Double,
        val latencyMs: Long,
    ) : Decision2Result

    /** The caller must use its local fallback. [reason] is a fixed label that never contains provider text or the key. */
    data class Unavailable(
        val reason: String,
    ) : Decision2Result
}

data class Decision2Snapshot(
    /** HTTP requests sent to the API. */
    val calls: Long,
    /** Successful calls whose estimated cost was zero. */
    val freeTierCalls: Long,
    /** Decisions answered by the caller's local fallback: disabled, unconfigured, or any failed call. */
    val fallbackCalls: Long,
    val estimatedCostUsd: Double,
)

/** Thread-safe counters for one [Decision2Client]. */
class Decision2Telemetry {
    private val lock = Any()
    private var calls = 0L
    private var freeTierCalls = 0L
    private var fallbackCalls = 0L
    private var estimatedCostUsd = 0.0

    fun recordCall() = synchronized(lock) { calls++ }

    fun recordSuccess(costUsd: Double) =
        synchronized(lock) {
            if (costUsd <= 0.0) freeTierCalls++
            estimatedCostUsd += costUsd
        }

    fun recordFallback() = synchronized(lock) { fallbackCalls++ }

    fun snapshot(): Decision2Snapshot = synchronized(lock) { Decision2Snapshot(calls, freeTierCalls, fallbackCalls, estimatedCostUsd) }
}

data class Decision2HttpResponse(
    val code: Int,
    val body: String,
)

/** Sends one POST to the decision endpoint. Tests replace it with a stub. */
fun interface Decision2Transport {
    /** Throws [IOException] on a network failure. */
    fun post(
        apiKey: String,
        body: String,
    ): Decision2HttpResponse
}

/** OkHttp transport with the given call timeout. Sends the key in the `x-goog-api-key` header, never in the URL. */
class OkHttpDecision2Transport(
    timeoutMs: Long,
    private val url: String = URL,
    base: OkHttpClient = Http.client,
) : Decision2Transport {
    private val client: OkHttpClient =
        base
            .newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

    override fun post(
        apiKey: String,
        body: String,
    ): Decision2HttpResponse {
        val request =
            Request
                .Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .post(body.toRequestBody(Http.JSON))
                .build()
        client.newCall(request).execute().use { response ->
            return Decision2HttpResponse(response.code, response.body?.string().orEmpty())
        }
    }

    companion object {
        const val URL = "https://generativelanguage.googleapis.com/v1beta/decisions"
    }
}

/**
 * Micro-decisions (yes/no, choice, rubric score) for side tasks. Every call returns within [Decision2Config.timeoutMs].
 * Any failure returns [Decision2Result.Unavailable], and the caller then runs its deterministic local rule. A request
 * with several questions is all or nothing: one missing answer makes the whole result unavailable.
 */
class Decision2Client(
    private val config: Decision2Config,
    private val transport: Decision2Transport = OkHttpDecision2Transport(config.timeoutMs),
    val telemetry: Decision2Telemetry = Decision2Telemetry(),
) {
    /** True when the flag is on and a key is set. */
    val available: Boolean get() = config.enabled && config.configured

    suspend fun decide(
        input: String,
        questions: List<Decision2Question>,
    ): Decision2Result {
        require(questions.isNotEmpty() && questions.size <= MAX_QUESTIONS) { "1..$MAX_QUESTIONS questions required" }
        require(questions.map { it.key }.toSet().size == questions.size) { "question keys must be unique" }
        if (!config.enabled) return fallback("disabled")
        val apiKey = config.apiKey?.takeIf { it.isNotBlank() } ?: return fallback("unconfigured")
        if (input.isBlank()) return fallback("empty_input")

        val body = buildBody(config.model, input, questions).toString()
        telemetry.recordCall()
        val started = System.nanoTime()
        // The transport runs on its own daemon thread. withContext would wait for a blocking call even after the timeout,
        // so the deadline is enforced on the deferred instead. The OkHttp call timeout ends the abandoned thread.
        val outcome = CompletableDeferred<Decision2HttpResponse>()
        Thread({
            try {
                outcome.complete(transport.post(apiKey, body))
            } catch (t: Throwable) {
                outcome.completeExceptionally(t)
            }
        }, "decision2-call").apply { isDaemon = true }.start()
        val response: Decision2HttpResponse
        try {
            response = withTimeoutOrNull(config.timeoutMs) { outcome.await() } ?: return fallback("timeout")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return fallback("network")
        } catch (e: Exception) {
            return fallback("transport")
        }

        if (response.code == 429) return fallback("rate_limited")
        if (response.code !in 200..299) return fallback("http_${response.code}")
        val parsed =
            try {
                parseAnswers(response.body, questions)
            } catch (e: Decision2FormatException) {
                return fallback(e.reason)
            } catch (_: JSONException) {
                return fallback("parse_error")
            }
        val latencyMs = (System.nanoTime() - started) / 1_000_000
        // Without a usage field the input size estimate is roughly 4 characters per token.
        val tokens = parsed.inputTokens.takeIf { it > 0L } ?: (input.length / 4).toLong()
        val cost = tokens * config.usdPerMillionInputTokens / 1_000_000.0
        telemetry.recordSuccess(cost)
        return Decision2Result.Answered(parsed.answers, tokens, cost, latencyMs)
    }

    private fun fallback(reason: String): Decision2Result {
        telemetry.recordFallback()
        return Decision2Result.Unavailable(reason)
    }

    companion object {
        /** Longer inputs are cut. A micro-decision needs the task summary, not the full log. */
        const val MAX_INPUT_CHARS = 6_000
        const val MAX_QUESTIONS = 100

        internal fun buildBody(
            model: String,
            input: String,
            questions: List<Decision2Question>,
        ): JSONObject {
            val qs = JSONObject()
            for (q in questions) {
                val o = JSONObject().put("instructions", q.instructions)
                when (q) {
                    is BooleanQuestion -> o.put("type", "noul")
                    is ChoiceQuestion ->
                        o.put("type", "choice").put("criteria", JSONObject().also { c -> q.options.forEach { (k, v) -> c.put(k, v) } })
                    is ScoreQuestion -> o.put("type", "score").put("criteria", JSONArray(q.levels))
                }
                qs.put(q.key, o)
            }
            return JSONObject().put("model", model).put("input", input.take(MAX_INPUT_CHARS)).put("questions", qs)
        }

        internal fun parseAnswers(
            body: String,
            questions: List<Decision2Question>,
        ): ParsedAnswers {
            val json =
                try {
                    JSONObject(body)
                } catch (e: JSONException) {
                    throw Decision2FormatException("parse_error")
                }
            val answersJson = json.optJSONObject("answers") ?: throw Decision2FormatException("parse_error")
            val answers = LinkedHashMap<String, Decision2Answer>()
            for (q in questions) {
                val a = answersJson.optJSONObject(q.key) ?: throw Decision2FormatException("incomplete")
                answers[q.key] = parseOne(q, a)
            }
            val usage = json.optJSONObject("usage")
            val tokens =
                when {
                    usage == null -> 0L
                    usage.has("total_input_tokens") -> usage.optLong("total_input_tokens")
                    usage.has("input_tokens") -> usage.optLong("input_tokens")
                    else -> 0L
                }
            return ParsedAnswers(answers, tokens)
        }

        private fun parseOne(
            q: Decision2Question,
            a: JSONObject,
        ): Decision2Answer {
            val reported =
                if (a.has("confidence") && !a.isNull("confidence")) {
                    a.getDouble("confidence").takeIf { it in 0.0..1.0 } ?: throw Decision2FormatException("parse_error")
                } else {
                    null
                }
            return when (q) {
                is BooleanQuestion -> {
                    val p = a.getDouble("noul").takeIf { it in 0.0..1.0 } ?: throw Decision2FormatException("parse_error")
                    BooleanAnswer(yes = p >= 0.5, yesProbability = p, confidence = reported ?: maxOf(p, 1.0 - p))
                }
                is ChoiceQuestion -> {
                    val choice = a.optString("choice").trim()
                    if (!q.options.containsKey(choice)) throw Decision2FormatException("parse_error")
                    ChoiceAnswer(choice = choice, confidence = reported ?: 0.0)
                }
                is ScoreQuestion -> {
                    val maxLevel = q.levels.size - 1
                    val score = a.getDouble("score").takeIf { it in 0.0..maxLevel.toDouble() } ?: throw Decision2FormatException("parse_error")
                    ScoreAnswer(expectedLevel = score, maxLevel = maxLevel, confidence = reported ?: 0.0)
                }
            }
        }
    }
}

/** Answers read from one response, with the input token count the API billed. */
internal class ParsedAnswers(
    val answers: Map<String, Decision2Answer>,
    val inputTokens: Long,
)

/** Thrown while reading a response. [reason] is the fixed label reported in [Decision2Result.Unavailable]. */
internal class Decision2FormatException(
    val reason: String,
) : Exception(reason)
