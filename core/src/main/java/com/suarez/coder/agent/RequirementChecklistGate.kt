package com.suarez.coder.agent

import java.util.Locale

/**
 * Parses numbered prompt requirements (`1. ...`, `2) ...`) at job start into an immutable checklist
 * when 2+ numbered items exist, and verifies before accepting `done = true` whether every requested
 * requirement has been addressed by the worker's summary or touched files.
 */
class RequirementChecklistGate private constructor(
    val items: List<RequirementItem>,
) {
    data class RequirementItem(
        val number: Int,
        val rawText: String,
        val title: String,
        val pathHints: Set<String>,
        val symbolHints: Set<String>,
        val keywords: Set<String>,
    )

    data class EvaluationResult(
        val totalItems: Int,
        val addressedNumbers: List<Int>,
        val missingItems: List<RequirementItem>,
    ) {
        val allAddressed: Boolean get() = missingItems.isEmpty()

        /** Concise turn-level append-only reminder listing missing requirement numbers (zero system-prefix mutation). */
        fun nudgeMessage(): String {
            val missingList = missingItems.joinToString(", ") { "#${it.number} (${it.title})" }
            return "Eksik maddeler var: $missingList. Tüm maddeleri tamamlamadan bitirme."
        }
    }

    /** Active only when the prompt specifies 2 or more numbered requirements. */
    val isActive: Boolean get() = items.size >= 2

    fun evaluate(
        summaryText: String,
        touchedFiles: Collection<String>,
    ): EvaluationResult {
        if (!isActive) {
            return EvaluationResult(totalItems = items.size, addressedNumbers = emptyList(), missingItems = emptyList())
        }
        val pathFrequency = HashMap<String, Int>()
        val symbolFrequency = HashMap<String, Int>()
        for (item in items) {
            item.pathHints.forEach { p -> pathFrequency[p] = (pathFrequency[p] ?: 0) + 1 }
            item.symbolHints.forEach { s -> symbolFrequency[s] = (symbolFrequency[s] ?: 0) + 1 }
        }

        val summaryLower = summaryText.lowercase(Locale.ROOT)
        val normalizedTouched =
            touchedFiles
                .map {
                    it
                        .trim()
                        .replace('\\', '/')
                        .removePrefix("./")
                        .lowercase(Locale.ROOT)
                }.filter { it.isNotBlank() }
        val touchedBasenames = normalizedTouched.map { it.substringAfterLast('/') }.toSet()
        val combinedText = (listOf(summaryLower) + normalizedTouched + touchedBasenames).joinToString("\n")

        val addressed = ArrayList<Int>(items.size)
        val missing = ArrayList<RequirementItem>()

        for (item in items) {
            val uniquePaths = item.pathHints.filter { (pathFrequency[it] ?: 0) == 1 }
            val uniqueSymbols = item.symbolHints.filter { (symbolFrequency[it] ?: 0) == 1 }
            if (isItemAddressed(
                    item,
                    uniquePaths,
                    uniqueSymbols,
                    summaryText,
                    summaryLower,
                    normalizedTouched,
                    touchedBasenames,
                    combinedText,
                )
            ) {
                addressed += item.number
            } else {
                missing += item
            }
        }
        return EvaluationResult(
            totalItems = items.size,
            addressedNumbers = addressed,
            missingItems = missing,
        )
    }

    private fun isItemAddressed(
        item: RequirementItem,
        uniquePaths: List<String>,
        uniqueSymbols: List<String>,
        summaryRaw: String,
        summaryLower: String,
        normalizedTouched: List<String>,
        touchedBasenames: Set<String>,
        combinedText: String,
    ): Boolean {
        val n = item.number
        val explicitCitation =
            Regex("""(?:^|[^0-9A-Za-z_])(?:#$n|(?:madde|item|fix|step|adım|gereksinim)\s*#?$n)\b""", RegexOption.IGNORE_CASE)
        val listLineCitation = Regex("""(?m)^\s*$n\s*[.)]\s+\S+""")
        if (explicitCitation.containsMatchIn(summaryLower) || listLineCitation.containsMatchIn(summaryRaw)) {
            return true
        }

        if (uniqueSymbols.any { sym ->
                Regex("""(?<![A-Za-z0-9_])${Regex.escape(sym)}(?![A-Za-z0-9_])""").containsMatchIn(combinedText)
            }
        ) {
            return true
        }

        if (uniquePaths.any { hint ->
                val base = hint.substringAfterLast('/')
                normalizedTouched.any { p -> p == hint || p.endsWith("/$hint") } ||
                    base in touchedBasenames ||
                    (normalizedTouched.isNotEmpty() && summaryLower.contains(hint))
            }
        ) {
            return true
        }

        val requiredHits = minOf(2, item.keywords.size)
        if (requiredHits > 0) {
            val matchedKeywords =
                item.keywords.count { kw ->
                    Regex("""(?<![\p{L}0-9_])${Regex.escape(kw)}(?![\p{L}0-9_])""").containsMatchIn(combinedText)
                }
            if (matchedKeywords >= requiredHits) return true
        }
        return false
    }

    companion object {
        // Düz `1. ...` satırlarının yanı sıra numaralı Markdown başlıkları da (`### 1. Title`, `#### 2. Title`) madde sayılır.
        private val NUMBERED_ITEM_REGEX = Regex("""^\s*(?:#{1,6}\s*)?(\d{1,2})\s*[.)]\s+(.+)$""")
        private val PATH_HINT_REGEX =
            Regex("""\b([A-Za-z0-9_./-]+\.(?:kt|kts|java|xml|yml|yaml|json|md|properties|gradle|py|ts|js|sh))\b""")
        private val BACKTICK_TOKEN_REGEX = Regex("""`([^`\n]{2,80})`""")
        private val PASCAL_SYMBOL_REGEX = Regex("""\b([A-Z][a-z0-9]+(?:[A-Z][A-Za-z0-9]*)+)\b""")
        private val KEYWORD_REGEX = Regex("""[\p{L}][[\p{L}]0-9_]{3,}""")

        // Numaralı başlıklar (`### 1. ...`) bölüm sonu sayılmaz; onlar NUMBERED_ITEM_REGEX ile madde olarak açılır.
        private val HEADING_OR_SECTION_REGEX = Regex("""^\s*(?:#{1,6}\s+(?!\d{1,2}\s*[.)])|\*\*[A-Z])""")

        private val STOP_WORDS =
            setOf(
                "that",
                "this",
                "with",
                "from",
                "into",
                "when",
                "where",
                "which",
                "while",
                "what",
                "will",
                "only",
                "must",
                "never",
                "always",
                "after",
                "before",
                "under",
                "over",
                "each",
                "every",
                "both",
                "also",
                "then",
                "than",
                "make",
                "made",
                "keep",
                "add",
                "update",
                "fix",
                "fixes",
                "ensure",
                "verify",
                "check",
                "test",
                "tests",
                "clean",
                "cleanly",
                "inside",
                "across",
                "file",
                "files",
                "line",
                "lines",
                "code",
                "turn",
                "mode",
                "work",
                "true",
                "false",
                "null",
                "veya",
                "ile",
                "için",
                "icin",
                "olan",
                "olarak",
                "ancak",
                "gibi",
                "daha",
                "sonra",
                "önce",
                "once",
                "kadar",
                "bütün",
                "butun",
                "tüm",
                "tum",
                "her",
                "madde",
                "maddeleri",
                "ekle",
                "düzelt",
                "duzelt",
                "koru",
                "yap",
                "edilir",
                "olsun",
                "değil",
                "degil",
                "üzerinde",
            )

        /** Parses numbered items from [prompt], ignoring fenced code blocks, into a [RequirementChecklistGate]. */
        fun fromPrompt(prompt: String): RequirementChecklistGate {
            if (prompt.isBlank()) return RequirementChecklistGate(emptyList())
            val chunksByNum = LinkedHashMap<Int, StringBuilder>()
            var activeNum: Int? = null
            var inFence = false

            for (line in prompt.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    inFence = !inFence
                    continue
                }
                if (inFence) continue

                val match = NUMBERED_ITEM_REGEX.matchEntire(line)
                if (match != null) {
                    val num = match.groupValues[1].toIntOrNull()
                    val body = match.groupValues[2].trim()
                    if (num != null && num in 1..50 && body.isNotBlank()) {
                        activeNum = num
                        val sb = chunksByNum.getOrPut(num) { StringBuilder() }
                        if (sb.isNotEmpty()) sb.append(' ')
                        sb.append(body)
                        continue
                    }
                }
                if (activeNum != null) {
                    if (trimmed.isEmpty() || HEADING_OR_SECTION_REGEX.containsMatchIn(line)) {
                        if (HEADING_OR_SECTION_REGEX.containsMatchIn(line)) activeNum = null
                    } else if (line.startsWith(" ") || line.startsWith("\t") || trimmed.startsWith("-") || trimmed.startsWith("*")) {
                        chunksByNum[activeNum]?.append(' ')?.append(trimmed.trimStart('-', '*', ' '))
                    }
                }
            }

            if (chunksByNum.size < 2) {
                return RequirementChecklistGate(emptyList())
            }

            val parsed =
                chunksByNum.entries.map { (num, sb) ->
                    val rawText = sb.toString().trim()
                    buildItem(num, rawText)
                }
            return RequirementChecklistGate(parsed)
        }

        private fun buildItem(
            num: Int,
            rawText: String,
        ): RequirementItem {
            val titleSource = rawText.substringBefore('\n').substringBefore(" — ").substringBefore(": ")
            val cleanedTitle =
                titleSource
                    .replace("**", "")
                    .replace("`", "")
                    .replace(Regex("""\([^)]{0,60}\)"""), "")
                    .replace(Regex("""\s+"""), " ")
                    .trim()
                    .ifBlank { rawText.replace("**", "").replace("`", "").trim() }
                    .take(72)

            val pathHints =
                PATH_HINT_REGEX
                    .findAll(rawText)
                    .map {
                        it.groupValues[1]
                            .trim()
                            .replace('\\', '/')
                            .removePrefix("./")
                            .lowercase(Locale.ROOT)
                    }.toSet()

            val symbolHints = LinkedHashSet<String>()
            BACKTICK_TOKEN_REGEX.findAll(rawText).forEach { m ->
                val tok = m.groupValues[1].trim().lowercase(Locale.ROOT)
                if (tok.length >= 4 && !tok.contains(' ') && tok !in pathHints) {
                    symbolHints += tok
                }
            }
            PASCAL_SYMBOL_REGEX.findAll(rawText).forEach { m ->
                val sym = m.groupValues[1].lowercase(Locale.ROOT)
                if (sym.length >= 6 && sym !in pathHints) {
                    symbolHints += sym
                }
            }

            val pathBasenames = pathHints.map { it.substringAfterLast('/') }.toSet()
            val keywords =
                KEYWORD_REGEX
                    .findAll(rawText.lowercase(Locale.ROOT))
                    .map { it.value }
                    .filter { it !in STOP_WORDS && it !in pathBasenames }
                    .toSet()

            return RequirementItem(
                number = num,
                rawText = rawText,
                title = cleanedTitle,
                pathHints = pathHints,
                symbolHints = symbolHints,
                keywords = keywords,
            )
        }
    }
}
