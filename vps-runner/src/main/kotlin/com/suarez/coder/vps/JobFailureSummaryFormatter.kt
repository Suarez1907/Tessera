package com.suarez.coder.vps

import com.suarez.coder.llm.ModelRefusedException
import org.json.JSONObject
import java.util.Locale

/**
 * Turns the raw facts of a job that did not finish cleanly into one short, readable paragraph.
 *
 * A failed job used to end with a bare status and at most a raw exception string, so whoever
 * looked at it (a person on the phone, the coordinator agent, the autopilot) had to dig through
 * events to learn what went wrong, what was kept and what to do next. This formatter answers the
 * three questions in one paragraph:
 *
 * 1. Why did it stop? (a [Category] chosen from the error text and the job's counters)
 * 2. What was the last thing it did, and what was saved? (last tool call, WIP branch, files)
 * 3. What is the sensible next step? (resume, switch model, narrow the task, fix credentials…)
 *
 * It is a pure function with no I/O and no dependency on the runner, so it can be wired into any
 * terminal path with one call and tested without a job.
 */
object JobFailureSummaryFormatter {
    enum class Category(val label: String) {
        CANCELLED("iptal edildi"),
        AUTH("kimlik doğrulama/izin hatası"),
        GITHUB_KEY("GitHub anahtarı geçersiz veya süresi dolmuş"),
        QUOTA("kota veya kredi bitti"),
        CONTEXT_LIMIT("bağlam sınırı aşıldı"),
        RATE_LIMIT("sağlayıcı istek sınırı (429)"),
        TIMEOUT("zaman aşımı"),
        LOOP_BREAKER("tekrar eden araç çağrısı döngüsü"),
        VERIFY_FAILED("doğrulama komutu başarısız"),
        REFUSED("model isteği yanıtlamadı"),
        UNKNOWN("bilinmeyen hata"),
    }

    /** One tool call as the runner saw it; only the last few matter. */
    data class ToolCall(
        val name: String,
        val argument: String = "",
        val exitCode: Int? = null,
    )

    data class Input(
        val status: String,
        val lastError: String? = null,
        val timedOut: Boolean = false,
        val rateLimit429Count: Int = 0,
        val loopBreakerHits: Int = 0,
        val modifiedFiles: List<String> = emptyList(),
        val wipBranch: String? = null,
        val wipCommitSha: String? = null,
        val recentToolCalls: List<ToolCall> = emptyList(),
        val durationMs: Long = 0L,
        val costUsd: Double = 0.0,
    )

    data class Summary(
        val category: Category,
        val paragraph: String,
        val nextStep: String,
        val resumable: Boolean,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("category", category.name.lowercase(Locale.ROOT))
                .put("paragraph", paragraph)
                .put("nextStep", nextStep)
                .put("resumable", resumable)
    }

    /** Returns null for a job that completed; every other status gets a summary. */
    fun summarize(input: Input): Summary? {
        if (input.status.trim().equals("completed", ignoreCase = true)) return null
        val category = classify(input)
        val nextStep = nextStepFor(category, input)
        val resumable = category !in NOT_RESUMABLE
        val paragraph =
            buildString {
                append("İş '").append(input.status.ifBlank { "unknown" }).append("' ile bitti: ")
                append(causeSentence(category, input))
                lastAction(input.recentToolCalls)?.let { append(" Son adım: ").append(it).append('.') }
                append(' ').append(savedSentence(input))
                append(' ').append(costSentence(input))
                append(" Öneri: ").append(nextStep)
            }.replace(Regex("\\s+"), " ").trim()
        return Summary(category, paragraph.take(MAX_PARAGRAPH_CHARS), nextStep, resumable)
    }

    internal fun classify(input: Input): Category {
        val status = input.status.trim().lowercase(Locale.ROOT)
        val error = input.lastError.orEmpty().lowercase(Locale.ROOT)
        return when {
            status == "cancelled" || status == "canceled" -> Category.CANCELLED
            ModelRefusedException.TEXT.lowercase(Locale.ROOT) in error -> Category.REFUSED
            GITHUB_KEY_REGEX.containsMatchIn(error) -> Category.GITHUB_KEY
            AUTH_REGEX.containsMatchIn(error) -> Category.AUTH
            QUOTA_REGEX.containsMatchIn(error) -> Category.QUOTA
            CONTEXT_REGEX.containsMatchIn(error) -> Category.CONTEXT_LIMIT
            RATE_LIMIT_REGEX.containsMatchIn(error) || input.rateLimit429Count >= RATE_LIMIT_COUNT_THRESHOLD -> Category.RATE_LIMIT
            input.timedOut || TIMEOUT_REGEX.containsMatchIn(error) -> Category.TIMEOUT
            error.contains("loop-breaker") || input.loopBreakerHits > 0 -> Category.LOOP_BREAKER
            lastFailedVerify(input.recentToolCalls) != null -> Category.VERIFY_FAILED
            else -> Category.UNKNOWN
        }
    }

    private fun causeSentence(category: Category, input: Input): String {
        val excerpt = errorExcerpt(input.lastError)
        val detail =
            when (category) {
                Category.RATE_LIMIT ->
                    if (input.rateLimit429Count > 0) " (${input.rateLimit429Count} kez 429)" else ""
                Category.LOOP_BREAKER ->
                    if (input.loopBreakerHits > 0) " (${input.loopBreakerHits} kez durduruldu)" else ""
                Category.VERIFY_FAILED ->
                    lastFailedVerify(input.recentToolCalls)?.let { " (`${shortArg(it.argument)}` çıkış kodu ${it.exitCode})" }.orEmpty()
                else -> ""
            }
        val reason = if (excerpt.isNotEmpty() && category != Category.VERIFY_FAILED) " Hata: \"$excerpt\"." else ""
        return "${category.label}$detail.$reason"
    }

    private fun nextStepFor(category: Category, input: Input): String {
        val hasWip = !input.wipBranch.isNullOrBlank()
        val resume = if (hasWip) "WIP dalından kaldığı yerden sürdür" else "aynı görevi yeniden başlat"
        return when (category) {
            Category.CANCELLED -> "Bilerek iptal edildiyse bir şey gerekmiyor; gerekirse $resume."
            Category.AUTH -> "Modelin API anahtarını veya GitHub iznini düzelt, sonra $resume."
            Category.GITHUB_KEY -> "Uygulamada Ayarlar → GitHub sayfasına yeni bir anahtar gir, sonra $resume. Uygulaman eskiyse güncelle: eski sürümler bu anahtarı işe göndermez, sunucudaki kullanılır."
            Category.QUOTA -> "Başka bir sağlayıcı veya model seç ya da kotanın yenilenmesini bekle, sonra $resume."
            Category.CONTEXT_LIMIT -> "Görevi daha küçük parçalara böl ya da daha geniş bağlamlı bir model seç, sonra $resume."
            Category.RATE_LIMIT -> "Eşzamanlı işleri azalt ya da daha yüksek dakikalık sınırı olan bir modele geç, sonra $resume."
            Category.TIMEOUT -> "${resume.replaceFirstChar { it.uppercase() }}; tekrarlarsa görevi daralt."
            Category.LOOP_BREAKER -> "Görevi daralt ve düzenlenecek dosyayı ya da çalıştırılacak komutu açıkça ver, sonra $resume."
            Category.VERIFY_FAILED -> "Başarısız komutun çıktısındaki hatayı düzelterek $resume."
            Category.REFUSED -> "İşi başka sözlerle anlat ya da başka bir modelle başlat."
            Category.UNKNOWN -> "İş olaylarındaki son hatayı incele, sonra $resume."
        }
    }

    private fun savedSentence(input: Input): String {
        val files = input.modifiedFiles.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val branch = input.wipBranch?.trim().orEmpty()
        return when {
            branch.isNotEmpty() -> {
                val sha = input.wipCommitSha?.trim()?.take(12)?.takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
                "Çalışma '$branch'$sha dalına kaydedildi${fileCount(files)}."
            }
            files.isNotEmpty() -> "WIP kaydı yok; çalışma alanında ${files.size} dosya değişmiş durumda${fileList(files)}."
            else -> "Hiçbir dosya değişmedi."
        }
    }

    private fun fileCount(files: List<String>): String = if (files.isEmpty()) "" else ", ${files.size} dosya${fileList(files)}"

    private fun fileList(files: List<String>): String {
        val shown = files.sorted().take(MAX_FILES_SHOWN)
        val more = if (files.size > shown.size) " ve ${files.size - shown.size} dosya daha" else ""
        return " (${shown.joinToString(", ")}$more)"
    }

    private fun costSentence(input: Input): String {
        val minutes = (input.durationMs.coerceAtLeast(0L) + 30_000L) / 60_000L
        val cost = if (input.costUsd.isFinite()) input.costUsd.coerceAtLeast(0.0) else 0.0
        val duration = if (minutes < 1) "1 dakikadan kısa" else "$minutes dakika"
        return "Süre $duration, maliyet ${String.format(Locale.ROOT, "$%.2f", cost)}."
    }

    private fun lastAction(calls: List<ToolCall>): String? {
        val last = calls.lastOrNull { it.name.isNotBlank() } ?: return null
        val arg = shortArg(last.argument)
        val exit = last.exitCode?.let { " → çıkış $it" }.orEmpty()
        return if (arg.isEmpty()) "${last.name}$exit" else "${last.name} `$arg`$exit"
    }

    private fun lastFailedVerify(calls: List<ToolCall>): ToolCall? {
        val last = calls.lastOrNull { it.name == "run_shell" && VERIFY_COMMAND_REGEX.containsMatchIn(it.argument) } ?: return null
        val code = last.exitCode ?: return null
        return if (code != 0) last else null
    }

    private fun shortArg(argument: String): String {
        val oneLine = redact(argument).replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length <= MAX_ARG_CHARS) oneLine else oneLine.take(MAX_ARG_CHARS - 1) + "…"
    }

    internal fun errorExcerpt(error: String?): String {
        val firstLine =
            error.orEmpty()
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
        val clean = redact(firstLine).replace('"', '\'')
        return if (clean.length <= MAX_ERROR_CHARS) clean else clean.take(MAX_ERROR_CHARS - 1) + "…"
    }

    /** Keeps keys and tokens that providers sometimes echo back out of a summary meant for people. */
    internal fun redact(text: String): String =
        SECRET_PATTERNS.fold(text) { acc, regex -> regex.replace(acc, "[gizli]") }

    private val NOT_RESUMABLE = setOf(Category.AUTH, Category.GITHUB_KEY, Category.QUOTA, Category.REFUSED)

    private const val RATE_LIMIT_COUNT_THRESHOLD = 3
    private const val MAX_PARAGRAPH_CHARS = 700
    private const val MAX_ERROR_CHARS = 160
    private const val MAX_ARG_CHARS = 80
    private const val MAX_FILES_SHOWN = 3

    private val AUTH_REGEX =
        Regex("(status|http|code|error)[ :=]*(401|403)\\b|\\b(401|403) (unauthori[sz]ed|forbidden)|unauthori[sz]ed|forbidden|invalid[ _-]?api[ _-]?key|authentication|bad credentials")

    /** What git says when GitHub turns the key down: it then asks for a user name, and nobody is there to answer. */
    private val GITHUB_KEY_REGEX =
        Regex("could not read (username|password) for '?https://github\\.com|authentication failed for '?https://github\\.com|invalid username or (token|password)")
    private val QUOTA_REGEX =
        Regex("insufficient_quota|quota|kota|billing|credit balance|exceeded your current|monthly limit")
    private val CONTEXT_REGEX =
        Regex("context[ _-]?length|maximum context|context window|too many tokens|prompt is too long|token limit|bağlam sınırı")
    private val RATE_LIMIT_REGEX =
        Regex("\\b429\\b|rate[ _-]?limit|too many requests|tokens per minute|\\btpm\\b|throttl")
    private val TIMEOUT_REGEX =
        Regex("timeout|timed out|zaman aşımı|idle_timeout|deadline exceeded")
    private val VERIFY_COMMAND_REGEX =
        Regex(
            "(^|[\\s;&|(])(\\./gradlew|gradle|cargo\\s+(build|check|test|clippy|nextest)|(npm|pnpm|yarn)\\s+(run\\s+)?(test|build|lint)|" +
                "npx\\s+(tsc|jest|vitest|eslint)|tsc|pytest|go\\s+(build|test|vet)|make|mvn|flutter\\s+(test|analyze|build)|dotnet\\s+(build|test))\\b",
        )
    private val SECRET_PATTERNS =
        listOf(
            Regex("\\b(sk|rk|pk)-[A-Za-z0-9_-]{16,}"),
            Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}"),
            Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}"),
            Regex("\\bAKIA[0-9A-Z]{16}\\b"),
            Regex("(?i)bearer\\s+[A-Za-z0-9._~+/=-]{12,}"),
            Regex("(?i)(api[_-]?key|token|secret|password)=([^\\s&]+)"),
            Regex("https?://[^\\s/@]+:[^\\s/@]+@"),
        )
}
