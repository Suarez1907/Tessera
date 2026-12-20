package com.suarez.coder.vps.context

import com.suarez.coder.policy.HarnessThresholds
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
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

/** One page recalled from the NPU L2 store. [storedAtMs] is when the page was written. */
data class L2RecalledPage(val sourceLabel: String, val content: String, val storedAtMs: Long)

/** Source of L2 pages for compaction. Implementations may throw; [TurnContextCompactor.compactWithL2Recall] falls back. */
interface L2PageRecall {
    suspend fun search(query: String, topK: Int): List<L2RecalledPage>

    /** True when the file behind [sourceLabel] changed after [storedAtMs], so the stored excerpt no longer matches it. */
    fun isStale(sourceLabel: String, storedAtMs: Long): Boolean
}

/**
 * Whether a page labelled with a file path is out of date. Labels without a dot are tool names (`run_shell`), which
 * are not file content, so they are never stale. A file that was deleted, or that resolves outside [workdir], is stale.
 */
internal fun isStaleFilePage(workdir: File, sourceLabel: String, storedAtMs: Long): Boolean {
    if (!sourceLabel.contains('.')) return false
    val root = workdir.canonicalFile
    val file = File(root, sourceLabel).canonicalFile
    if (!file.path.startsWith(root.path + File.separator)) return true
    if (!file.isFile) return true
    return file.lastModified() > storedAtMs
}

/** Aggressively replaces old, verbose turns with their durable paths, tool outcomes and error signatures. */
object TurnContextCompactor {
    private const val CHARS_PER_TOKEN = 3.5
    private const val MAX_ERROR_CHARS = 160
    private const val MAX_PATHS = 80
    private const val MAX_TOOLS = 60
    private const val MAX_ERRORS = 40

    /** Recall limits: at most this many pages, and at most [L2_RECALL_BUDGET_CHARS] characters for the whole section. */
    const val L2_RECALL_MAX_PAGES = 4
    const val L2_RECALL_BUDGET_CHARS = 3_000
    private const val L2_EXCERPT_MAX_LINES = 12
    private const val L2_EXCERPT_LINE_CHARS = 160
    private const val L2_QUERY_PROMPT_CHARS = 1_000
    private const val L2_QUERY_ERROR_CHARS = 300
    private const val L2_HEADER = "[L2 GERİ ÇAĞRILAN İLGİLİ KOD PARÇALARI — dosya satır aralıkları]"
    private const val SUMMARY_CLOSE = "[/COMPACTED_OLD_TURNS]"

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

    /**
     * Like [compact], but also recalls the L2 pages most relevant to the job. The query is [jobPrompt] plus the latest
     * error line in [turns]. Any failure in recall, or a recall that finds nothing usable, returns the plain [compact]
     * result unchanged. Cancellation is still propagated.
     */
    suspend fun compactWithL2Recall(
        turns: List<TurnEntry>,
        keepRecentTurns: Int = 4,
        targetTokenBudget: Int = 18_000,
        jobPrompt: String,
        recall: L2PageRecall?,
    ): CompactionResult {
        val plain = compact(turns, keepRecentTurns, targetTokenBudget)
        if (!plain.compacted || recall == null) return plain
        val section =
            try {
                val query = recallQuery(jobPrompt, turns)
                if (query.isBlank()) "" else renderL2Excerpts(recall, query, recall.search(query, L2_RECALL_MAX_PAGES))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ""
            }
        if (section.isEmpty()) return plain
        return compact(turns, keepRecentTurns, targetTokenBudget, l2Section = section)
    }

    fun compact(
        turns: List<TurnEntry>,
        keepRecentTurns: Int = 4,
        targetTokenBudget: Int = DEFAULT_TARGET_TOKENS,
        l2Section: String = "",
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
                if (l2Section.isNotEmpty()) appendLine(l2Section)
                append(SUMMARY_CLOSE)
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

    /** Job prompt plus the most recent error line in [turns]. Blank when neither exists. */
    internal fun recallQuery(jobPrompt: String, turns: List<TurnEntry>): String {
        val prompt = jobPrompt.trim().take(L2_QUERY_PROMPT_CHARS)
        val error =
            turns.asReversed().asSequence()
                .flatMap { turn -> turn.content.lineSequence().map { it.trim() } }
                .firstOrNull { it.isNotEmpty() && errorPattern.containsMatchIn(it) }
                ?.take(L2_QUERY_ERROR_CHARS)
                .orEmpty()
        return listOf(prompt, error).filter { it.isNotEmpty() }.joinToString("\n")
    }

    /**
     * Renders the recalled pages as short excerpts, each with its path and line range. Pages that are stale, empty or
     * that fail to render are skipped. Stops at [L2_RECALL_MAX_PAGES] pages or [L2_RECALL_BUDGET_CHARS] characters.
     * Returns "" when nothing usable is left.
     */
    private fun renderL2Excerpts(
        recall: L2PageRecall,
        query: String,
        pages: List<L2RecalledPage>,
    ): String {
        val terms = queryTerms(query)
        val body = StringBuilder()
        var rendered = 0
        for (page in pages) {
            if (rendered >= L2_RECALL_MAX_PAGES) break
            val entry =
                runCatching {
                    if (page.content.isBlank() || recall.isStale(page.sourceLabel, page.storedAtMs)) null
                    else excerptEntry(page, terms)
                }.getOrNull() ?: continue
            if (L2_HEADER.length + 1 + body.length + entry.length > L2_RECALL_BUDGET_CHARS) break
            body.append(entry)
            rendered++
        }
        if (rendered == 0) return ""
        return L2_HEADER + "\n" + body.toString().trimEnd()
    }

    /** Short lowercase words from the query, used to find the line in a page that matches the job. */
    private fun queryTerms(query: String): List<String> =
        Regex("[\\p{L}\\p{N}_.]{4,}").findAll(query.lowercase()).map { it.value }.distinct().take(16).toList()

    /** One excerpt: the window around the first line that matches a query term, or the page head. */
    private fun excerptEntry(page: L2RecalledPage, terms: List<String>): String? {
        val lines = page.content.lines()
        val hit = lines.indexOfFirst { line -> terms.any { line.lowercase().contains(it) } }
        val from = if (hit < 0) 0 else (hit - 2).coerceAtLeast(0)
        val to = (from + L2_EXCERPT_MAX_LINES).coerceAtMost(lines.size)
        val window = lines.subList(from, to).map { it.trimEnd().take(L2_EXCERPT_LINE_CHARS) }
        val trimmed = window.dropLastWhile { it.isBlank() }.dropWhile { it.isBlank() }
        if (trimmed.isEmpty()) return null
        val start = from + window.indexOfFirst { it.isNotBlank() } + 1
        val end = start + trimmed.size - 1
        return "- ${page.sourceLabel}:$start-$end\n```\n${trimmed.joinToString("\n")}\n```\n"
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
