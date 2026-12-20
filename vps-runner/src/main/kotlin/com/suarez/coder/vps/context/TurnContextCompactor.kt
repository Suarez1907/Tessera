package com.suarez.coder.vps.context

import com.suarez.coder.policy.HarnessThresholds
import org.json.JSONObject
import kotlin.math.ceil
import kotlin.math.max

/** A single worker conversation turn. [rawMessage] lets callers retain native tool-call messages verbatim. */
data class TurnEntry(
    val role: String,
    val content: String,
    val toolName: String? = null,
    val exitCode: Int? = null,
    val filePaths: List<String> = emptyList(),
    val outcome: String? = null,
    val rawMessage: JSONObject? = null,
) {
    companion object {
        /** Converts an OpenAI chat message without discarding its original tool-call payload. */
        fun fromChatMessage(message: JSONObject): TurnEntry {
            val calls = message.optJSONArray("tool_calls")
            val toolNames = LinkedHashSet<String>()
            val paths = LinkedHashSet<String>()
            if (calls != null) {
                for (index in 0 until calls.length()) {
                    val call = calls.optJSONObject(index) ?: continue
                    val function = call.optJSONObject("function")
                    val name = function?.optString("name")?.trim().orEmpty()
                    if (name.isNotEmpty()) toolNames += name
                    val arguments = function?.optString("arguments").orEmpty()
                    paths += TurnContextCompactor.extractFilePaths(arguments)
                }
            }
            val directName = message.optString("name").trim()
            if (directName.isNotEmpty()) toolNames += directName
            return TurnEntry(
                role = message.optString("role", "unknown"),
                content = message.optString("content"),
                toolName = toolNames.takeIf { it.isNotEmpty() }?.joinToString(","),
                filePaths = paths.toList(),
                rawMessage = message,
            )
        }
    }
}

data class CompactionResult(
    val compacted: Boolean,
    val compactedTurns: Int,
    val beforeChars: Int,
    val afterChars: Int,
    val estimatedTokensSaved: Int,
    val summaryBlock: String,
    val keptTurns: List<TurnEntry>,
) {
    fun toEventJson(): JSONObject =
        JSONObject()
            .put("compacted", compacted)
            .put("compactedTurns", compactedTurns)
            .put("beforeChars", beforeChars)
            .put("afterChars", afterChars)
            .put("estimatedTokensSaved", estimatedTokensSaved)
            .put("keptTurns", keptTurns.size)
            .put(
                "message",
                if (compacted) {
                    "Eski $compactedTurns tur özetlendi; yaklaşık $estimatedTokensSaved token kazanıldı, son ${keptTurns.size} tur korundu"
                } else {
                    "Bağlam token bütçesi içinde; eski turları sıkıştırmaya gerek yok"
                },
            )
}

/** Aggressively replaces old, verbose turns with their durable paths, tool outcomes and error signatures. */
object TurnContextCompactor {
    private const val CHARS_PER_TOKEN = 3.5
    private const val MAX_ERROR_CHARS = 160
    private const val MAX_PATHS = 80
    private const val MAX_TOOLS = 60
    private const val MAX_ERRORS = 40

    private val errorPattern = Regex("error:|AssertionError|FAILED|Exception", RegexOption.IGNORE_CASE)
    private val exitCodePattern = Regex("(?:exit(?:\\s+code)?|exitCode)\\s*[:=]\\s*(-?\\d+)", RegexOption.IGNORE_CASE)
    private val filePathPattern =
        Regex(
            "(?<![A-Za-z0-9_])(?:[A-Za-z0-9_.-]+/)*[A-Za-z0-9_.-]+\\.[A-Za-z][A-Za-z0-9]{0,11}(?::\\d+(?:-\\d+)?)?",
        )
    private val urlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val lineSuffixPattern = Regex(":\\d+(?:-\\d+)?$")

    val DEFAULT_HIGH_WATERMARK_TOKENS = HarnessThresholds.DEFAULT.compactorHighWatermarkTokens
    val DEFAULT_TARGET_TOKENS = HarnessThresholds.DEFAULT.compactorTargetTokens
    const val DEFAULT_EMERGENCY_TOKENS = 60_000
    val DEFAULT_COOLDOWN_TURNS = HarnessThresholds.DEFAULT.compactorCooldownTurns

    data class Budget(val high: Int, val target: Int, val emergency: Int)

    fun budgetForContextWindow(contextWindow: Int): Budget =
        if (contextWindow >= 128_000) {
            Budget(high = 60_000, target = 40_000, emergency = 80_000)
        } else {
            Budget(DEFAULT_HIGH_WATERMARK_TOKENS, DEFAULT_TARGET_TOKENS, DEFAULT_EMERGENCY_TOKENS)
        }

    fun shouldCompactTail(
        messages: List<JSONObject>,
        prefixCount: Int,
        currentTurn: Int,
        lastCompactedTurn: Int,
        budget: Budget,
    ): Boolean =
        shouldCompact(
            effectiveTokens = estimateTokens(messages.drop(prefixCount.coerceIn(0, messages.size)).sumOf { it.toString().length }),
            currentTurn = currentTurn,
            lastCompactedTurn = lastCompactedTurn,
            highWatermarkTokens = budget.high,
            emergencyTokens = budget.emergency,
        )

    /**
     * Hysteresis + cooldown guard so context compaction does not thrash every turn and destroy KV-cache.
     * - Bypasses cooldown when [effectiveTokens] >= [emergencyTokens] (60K).
     * - Skips compaction when [effectiveTokens] < [highWatermarkTokens] (32K).
     * - Enforces at least [cooldownTurns] (3) turns since [lastCompactedTurn].
     */
    fun shouldCompact(
        effectiveTokens: Int,
        currentTurn: Int,
        lastCompactedTurn: Int,
        highWatermarkTokens: Int = DEFAULT_HIGH_WATERMARK_TOKENS,
        emergencyTokens: Int = DEFAULT_EMERGENCY_TOKENS,
        cooldownTurns: Int = DEFAULT_COOLDOWN_TURNS,
    ): Boolean {
        if (effectiveTokens >= emergencyTokens) return true
        if (effectiveTokens < highWatermarkTokens) return false
        if (lastCompactedTurn < 0) return true
        return (currentTurn - lastCompactedTurn) >= cooldownTurns
    }

    fun estimateTokens(chars: Int): Int = ceil(max(0, chars) / CHARS_PER_TOKEN).toInt()

    fun compact(
        turns: List<TurnEntry>,
        keepRecentTurns: Int = 4,
        targetTokenBudget: Int = DEFAULT_TARGET_TOKENS,
    ): CompactionResult {
        val beforeChars = turns.sumOf { it.rawMessage?.toString()?.length ?: it.content.length }
        val beforeTokens = estimateTokens(beforeChars)
        val keep = keepRecentTurns.coerceAtLeast(0)
        val tailStart = keptTailStart(turns, keep)
        if (beforeTokens <= targetTokenBudget || turns.size <= keep || tailStart == 0) {
            return CompactionResult(
                compacted = false,
                compactedTurns = 0,
                beforeChars = beforeChars,
                afterChars = beforeChars,
                estimatedTokensSaved = 0,
                summaryBlock = "",
                keptTurns = turns,
            )
        }

        val oldTurns = turns.take(tailStart)
        val keptTurns = turns.drop(tailStart)
        val paths = LinkedHashSet<String>()
        val tools = LinkedHashSet<String>()
        val errors = LinkedHashSet<String>()
        for (turn in oldTurns) {
            paths += turn.filePaths.map(::normalizeFilePath)
            paths += extractFilePaths(turn.content)
            toolSummary(turn)?.let(tools::add)
            turn.content
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && errorPattern.containsMatchIn(it) }
                .forEach { errors += it.take(MAX_ERROR_CHARS) }
        }

        val summaryBlock =
            buildString {
                appendLine("[COMPACTED_OLD_TURNS]")
                appendLine("Özet: ${oldTurns.size} eski tur; ayrıntılı dosya içerikleri ve uzun komut çıktıları kaldırıldı.")
                appendLine("Dosyalar (okunan/değiştirilen):")
                if (paths.isEmpty()) {
                    appendLine("- (kayıt yok)")
                } else {
                    paths.filter { it.isNotBlank() }.take(MAX_PATHS).forEach { appendLine("- $it") }
                }
                appendLine("Araçlar ve sonuçlar:")
                if (tools.isEmpty()) {
                    appendLine("- (kayıt yok)")
                } else {
                    tools.take(MAX_TOOLS).forEach { appendLine("- $it") }
                }
                appendLine("Anahtar hatalar:")
                if (errors.isEmpty()) {
                    appendLine("- (kayıt yok)")
                } else {
                    errors.take(MAX_ERRORS).forEach { appendLine("- $it") }
                }
                append("[/COMPACTED_OLD_TURNS]")
            }
        val afterChars = summaryBlock.length + keptTurns.sumOf { it.rawMessage?.toString()?.length ?: it.content.length }
        return CompactionResult(
            compacted = true,
            compactedTurns = oldTurns.size,
            beforeChars = beforeChars,
            afterChars = afterChars,
            estimatedTokensSaved = max(0, beforeTokens - estimateTokens(afterChars)),
            summaryBlock = summaryBlock,
            keptTurns = keptTurns,
        )
    }

    internal fun extractFilePaths(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return filePathPattern
            .findAll(urlPattern.replace(text, " "))
            .map { normalizeFilePath(it.value.trim('.', ',', ';', ')', ']', '}')) }
            .filter { it.isNotBlank() && !it.equals("http", ignoreCase = true) }
            .toList()
    }

    /**
     * Index of the first kept turn. It is [keep] turns from the end, moved back to the assistant message that issued
     * the tool calls when the kept tail would start with a `tool` message. It also starts at or before the last
     * verification run, so that result stays verbatim.
     */
    private fun keptTailStart(
        turns: List<TurnEntry>,
        keep: Int,
    ): Int {
        if (turns.isEmpty()) return 0
        var start =
            if (keep == 0) {
                turns.size
            } else {
                val cut = (turns.size - keep).coerceAtLeast(0)
                assistantGroupStart(turns, cut) ?: cut
            }
        // The last verification stays verbatim only when it is close to the tail. An older one is summarized like any
        // other turn, otherwise one early run_gradle would pin everything after it and compaction could never bound
        // the prompt.
        val lastVerification = turns.indexOfLast(::isVerificationTurn)
        if (lastVerification in (start - MAX_VERIFICATION_REACH).coerceAtLeast(0) until start) {
            val verificationStart = assistantGroupStart(turns, lastVerification)
            if (verificationStart != null && verificationStart in 1 until start) start = verificationStart
        }
        return start
    }

    /** How many turns before the normal cut the last verification run may sit and still be kept verbatim. */
    private const val MAX_VERIFICATION_REACH = 6

    /**
     * Walks back over `tool` messages from [index] to the assistant message whose tool calls they answer. Null when
     * no such assistant message exists, for example for an orphaned tool result.
     */
    private fun assistantGroupStart(
        turns: List<TurnEntry>,
        index: Int,
    ): Int? {
        var start = index
        while (start > 0 && turns[start].role == "tool") start--
        return start.takeIf { turns[it].role == "assistant" }
    }

    private fun isVerificationTurn(turn: TurnEntry): Boolean = turn.toolName?.split(",")?.contains("run_gradle") == true

    private fun normalizeFilePath(path: String): String = lineSuffixPattern.replace(path.trim(), "")

    private fun toolSummary(turn: TurnEntry): String? {
        val inferredName =
            turn.toolName?.takeIf { it.isNotBlank() }
                ?: Regex("(?:tool|name)[\"']?\\s*[:=]\\s*[\"']?([A-Za-z_][A-Za-z0-9_]*)", RegexOption.IGNORE_CASE)
                    .find(turn.content)
                    ?.groupValues
                    ?.get(1)
        val exitCode =
            turn.exitCode ?: exitCodePattern
                .find(turn.content)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        val outcome =
            turn.outcome?.takeIf { it.isNotBlank() }
                ?: when {
                    turn.content.contains("FAILED", ignoreCase = true) -> "FAILED"
                    turn.content.contains("success", ignoreCase = true) -> "success"
                    else -> null
                }
        if (inferredName == null && exitCode == null && outcome == null) return null
        return buildString {
            append(inferredName ?: turn.role.ifBlank { "tool" })
            if (exitCode != null) append(" · exit=$exitCode")
            if (outcome != null) append(" · $outcome")
        }.take(MAX_ERROR_CHARS)
    }
}
