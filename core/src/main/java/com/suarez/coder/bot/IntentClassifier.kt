package com.suarez.coder.bot

import java.util.Locale

/**
 * Deterministik, yan etkisiz niyet sınıflandırıcı (TR/EN iki dilli ağırlıklı sinyal tablosu).
 *
 * Sert garantiler:
 * - Sıfır ağ, sıfır saat, sıfır rastgelelik: aynı girdi → aynı [Classification].
 * - Salt-okunur koruma sinyalleri ("kod degistirme", "read-only") yazma yeteneklerini cezalandırır.
 * - Hiçbir sinyal eşleşmezse güvenli varsayılan [BotCapability.Research] + ReadOnly.
 */
object IntentClassifier {
    /** Eşik altı güven: [IntentRouter] bu durumda LLM assist'e danışabilir. */
    const val LOW_CONFIDENCE: Double = 0.55

    data class Classification(
        val best: BotCapability,
        val runnerUp: BotCapability?,
        val confidence: Double,
        val scores: Map<BotCapability, Double>,
        val matchedSignals: List<String>,
        val readOnlyGuard: Boolean,
        val modeHints: Set<ModeHint>,
    )

    enum class ModeHint { SWARM, CRITIC, GEAR_HIGH, GEAR_LOW }

    private data class Signal(
        val phrase: String,
        val weight: Double,
        val tag: String = phrase,
    )

    private val SECURITY_SIGNALS =
        listOf(
            Signal("guvenlik", 3.4, "security"),
            Signal("security", 3.4, "security"),
            Signal("zafiyet", 3.4, "vulnerability"),
            Signal("vulnerability", 3.4, "vulnerability"),
            Signal("acik ara", 3.0, "vuln-scan"),
            Signal("guvenlik denetimi", 3.8, "security-audit"),
            Signal("security audit", 3.8, "security-audit"),
            Signal("guvenlik taramasi", 3.6, "security-scan"),
            Signal("red team", 3.4, "red-team"),
            Signal("kirmizi takim", 3.4, "red-team"),
            Signal("sizinti", 3.0, "leak"),
            Signal("secret scan", 3.4, "secret-scan"),
            Signal("sir tarama", 3.2, "secret-scan"),
            Signal("gitleaks", 3.4, "secret-scan"),
            Signal("inject", 2.6, "injection"),
            Signal("enjection", 2.6, "injection"),
            Signal("enjekte", 2.6, "injection"),
            Signal("denetle", 2.2, "audit"),
            Signal("audit", 2.4, "audit"),
        )

    private val PR_RELEASE_SIGNALS =
        listOf(
            Signal("pr ac", 3.8, "open-pr"),
            Signal("pull request ac", 3.8, "open-pr"),
            Signal("open pr", 3.8, "open-pr"),
            Signal("open a pull request", 3.8, "open-pr"),
            Signal("pull request", 3.0, "pr"),
            Signal("pr olustur", 3.6, "open-pr"),
            Signal("merge", 3.0, "merge"),
            Signal("birlestir", 2.8, "merge"),
            Signal("release", 3.2, "release"),
            Signal("surum yayinla", 3.6, "release"),
            Signal("yayinla", 2.8, "release"),
            Signal("publish", 2.8, "release"),
            Signal("tag at", 3.0, "tag"),
            Signal("version bump", 3.2, "version"),
            Signal("surum numarasini", 3.0, "version"),
            Signal("ship it", 2.8, "ship"),
            Signal("gemile", 2.2, "ship"),
        )

    private val GARDENER_SIGNALS =
        listOf(
            Signal("gardener", 4.0, "gardener"),
            Signal("bahcivan", 4.0, "gardener"),
            Signal("repo bakimi", 3.6, "repo-care"),
            Signal("repo bakim", 3.6, "repo-care"),
            Signal("teknik borc", 3.4, "tech-debt"),
            Signal("tech debt", 3.4, "tech-debt"),
            Signal("olu kod", 3.4, "dead-code"),
            Signal("dead code", 3.4, "dead-code"),
            Signal("kullanimdisi", 2.8, "unused"),
            Signal("unused", 2.8, "unused"),
            Signal("temizlik", 2.6, "cleanup"),
            Signal("cleanup", 2.8, "cleanup"),
            Signal("lint bulgulari", 3.2, "lint"),
            Signal("lint findings", 3.2, "lint"),
            Signal("kod sagligi", 3.2, "code-health"),
            Signal("code health", 3.2, "code-health"),
        )

    private val AUTOPILOT_SIGNALS =
        listOf(
            Signal("autopilot", 4.0, "autopilot"),
            Signal("otopilot", 4.0, "autopilot"),
            Signal("tam otonom", 3.6, "autonomous"),
            Signal("fully autonomous", 3.6, "autonomous"),
            Signal("kendi kendine", 3.0, "autonomous"),
            Signal("on my own", 2.4, "autonomous"),
            Signal("gece boyu", 3.0, "overnight"),
            Signal("overnight", 3.0, "overnight"),
            Signal("planla ve calistir", 3.4, "plan-run"),
            Signal("plan and execute", 3.4, "plan-run"),
            Signal("uctan uca otomatik", 3.4, "e2e-auto"),
            Signal("pipeline kur", 3.0, "pipeline"),
            Signal("gorev hattı", 2.8, "pipeline"),
            Signal("gorev hatti", 2.8, "pipeline"),
        )

    private val RESEARCH_SIGNALS =
        listOf(
            Signal("arastir", 3.2, "research"),
            Signal("research", 3.2, "research"),
            Signal("nedir", 2.2, "what-is"),
            Signal("what is", 2.2, "what-is"),
            Signal("nasil calisir", 2.6, "how-works"),
            Signal("how does", 2.4, "how-works"),
            Signal("acikla", 2.2, "explain"),
            Signal("explain", 2.2, "explain"),
            Signal("ozetle", 2.2, "summarize"),
            Signal("summarize", 2.2, "summarize"),
            Signal("dokumantasyon", 2.6, "docs"),
            Signal("documentation", 2.6, "docs"),
            Signal("literatur", 3.0, "literature"),
            Signal("literature", 3.0, "literature"),
            Signal("analiz et", 2.2, "analyze"),
            Signal("analyze", 2.2, "analyze"),
            Signal("incele", 1.8, "inspect"),
            Signal("rapor hazirla", 2.6, "report"),
            Signal("web'de ara", 3.0, "web-search"),
            Signal("web search", 3.0, "web-search"),
            Signal("karsilastir", 2.2, "compare"),
            Signal("compare", 2.2, "compare"),
        )

    private val CODING_SIGNALS =
        listOf(
            Signal("kodla", 3.0, "code"),
            Signal("kod yaz", 3.2, "code"),
            Signal("write code", 3.2, "code"),
            Signal("implement", 3.0, "implement"),
            Signal("uygula", 2.4, "implement"),
            Signal("ozellik ekle", 3.0, "feature"),
            Signal("add feature", 3.0, "feature"),
            Signal("duzelt", 2.8, "fix"),
            Signal("fix", 2.8, "fix"),
            Signal("bug", 2.4, "bug"),
            Signal("hata", 1.8, "error"),
            Signal("crash", 2.4, "crash"),
            Signal("cokuyor", 2.4, "crash"),
            Signal("refactor", 2.8, "refactor"),
            Signal("yeniden duzenle", 2.6, "refactor"),
            Signal("test yaz", 2.8, "write-test"),
            Signal("write test", 2.8, "write-test"),
            Signal("unit test", 2.4, "unit-test"),
            Signal("birim test", 2.4, "unit-test"),
            Signal("derle", 2.4, "compile"),
            Signal("compile", 2.4, "compile"),
            Signal("build", 2.0, "build"),
            Signal("gradle", 2.2, "gradle"),
            Signal("patch", 2.4, "patch"),
            Signal("commit", 2.2, "commit"),
            Signal("branch ac", 2.6, "branch"),
            Signal("dal ac", 2.6, "branch"),
            Signal("migrate", 2.4, "migrate"),
            Signal("gelistir", 2.4, "develop"),
            Signal("develop", 2.2, "develop"),
            Signal("ci hatasi", 2.8, "ci-fix"),
            Signal("ci fix", 2.8, "ci-fix"),
        )

    private val READ_ONLY_GUARD_SIGNALS =
        listOf(
            Signal("salt-okunur", 4.5, "read-only-guard"),
            Signal("salt okunur", 4.5, "read-only-guard"),
            Signal("read-only", 4.5, "read-only-guard"),
            Signal("read only", 4.5, "read-only-guard"),
            Signal("degisiklik yapma", 4.2, "no-edit-guard"),
            Signal("kod degistirme", 4.2, "no-edit-guard"),
            Signal("kod yazma", 4.0, "no-edit-guard"),
            Signal("do not modify", 4.2, "no-edit-guard"),
            Signal("don't modify", 4.2, "no-edit-guard"),
            Signal("without editing", 4.0, "no-edit-guard"),
            Signal("sadece oku", 3.8, "read-only-guard"),
            Signal("sadece arastir", 4.0, "research-only"),
        )

    private val SWARM_HINTS = listOf("paralel", "parallel", "swarm", "es zamanli", "concurrent", "coklu gorev", "dag")
    private val CRITIC_HINTS = listOf("elestir", "critic", "gozden gecir", "review the plan", "ikinci goz", "second opinion")
    private val GEAR_HIGH_HINTS = listOf("kapsamli", "uctan uca", "end-to-end", "buyuk", "karmasik", "complex", "derin", "deep")
    private val GEAR_LOW_HINTS = listOf("hizli", "quick", "basit", "simple", "kucuk", "small", "trivial", "tek satir")

    /** Eşitlik bozma sırası: güvenlik önce, sonra salt-okunur, en son yazma yetenekleri. */
    private val TIE_BREAK_ORDER =
        listOf(
            BotCapability.SecurityAudit,
            BotCapability.Research,
            BotCapability.PrMergeRelease,
            BotCapability.Gardener,
            BotCapability.Autopilot,
            BotCapability.Coding,
        )

    fun foldTurkish(raw: String): String =
        raw
            .replace('İ', 'i')
            .replace('I', 'i')
            .lowercase(Locale.ROOT)
            .replace('ı', 'i')
            .replace('ş', 's')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ö', 'o')
            .replace('ç', 'c')

    /** Saf fonksiyon: [userText] için deterministik sınıflandırma. */
    fun classify(userText: String): Classification {
        val folded = foldTurkish(userText.trim())
        val scores = BotCapability.entries.associateWith { 0.0 }.toMutableMap()
        val signals = BotCapability.entries.associateWith { ArrayList<String>() }

        fun apply(
            capability: BotCapability,
            table: List<Signal>,
        ) {
            for (sig in table) {
                if (containsSignal(folded, sig.phrase)) {
                    scores.merge(capability, sig.weight, Double::plus)
                    signals.getValue(capability).add(sig.tag)
                }
            }
        }

        apply(BotCapability.SecurityAudit, SECURITY_SIGNALS)
        apply(BotCapability.PrMergeRelease, PR_RELEASE_SIGNALS)
        apply(BotCapability.Gardener, GARDENER_SIGNALS)
        apply(BotCapability.Autopilot, AUTOPILOT_SIGNALS)
        apply(BotCapability.Research, RESEARCH_SIGNALS)
        apply(BotCapability.Coding, CODING_SIGNALS)

        val guardSignals = READ_ONLY_GUARD_SIGNALS.filter { containsSignal(folded, it.phrase) }
        val readOnlyGuard = guardSignals.isNotEmpty()
        if (readOnlyGuard) {
            scores.merge(BotCapability.Research, guardSignals.sumOf { it.weight }, Double::plus)
            signals.getValue(BotCapability.Research).addAll(guardSignals.map { it.tag })
            scores.merge(BotCapability.Coding, -3.0, Double::plus)
            scores.merge(BotCapability.Autopilot, -2.0, Double::plus)
            scores[BotCapability.Coding] = scores.getValue(BotCapability.Coding).coerceAtLeast(0.0)
            scores[BotCapability.Autopilot] = scores.getValue(BotCapability.Autopilot).coerceAtLeast(0.0)
        }

        val hints =
            buildSet {
                if (SWARM_HINTS.any { containsSignal(folded, it) }) add(ModeHint.SWARM)
                if (CRITIC_HINTS.any { containsSignal(folded, it) }) add(ModeHint.CRITIC)
                if (GEAR_HIGH_HINTS.any { containsSignal(folded, it) }) add(ModeHint.GEAR_HIGH)
                if (GEAR_LOW_HINTS.any { containsSignal(folded, it) }) add(ModeHint.GEAR_LOW)
            }

        val ranked = TIE_BREAK_ORDER.sortedByDescending { scores.getValue(it) }
        val best = ranked.first()
        val bestScore = scores.getValue(best)

        // Hiçbir sinyal eşleşmedi → güvenli varsayılan: salt-okunur araştırma, düşük güven.
        if (bestScore <= 0.0) {
            return Classification(
                best = BotCapability.Research,
                runnerUp = null,
                confidence = 0.40,
                scores = scores.toMap(),
                matchedSignals = emptyList(),
                readOnlyGuard = readOnlyGuard,
                modeHints = hints,
            )
        }

        val runnerUp = ranked.getOrNull(1)?.takeIf { scores.getValue(it) > 0.0 }
        val total = scores.values.sum().coerceAtLeast(1.0)
        val margin = (bestScore - (runnerUp?.let { scores.getValue(it) } ?: 0.0)).coerceAtLeast(0.0)
        val confidence =
            (0.50 + (bestScore / total) * 0.35 + (margin / (bestScore + 1.0)) * 0.20)
                .coerceIn(0.35, 0.98)

        return Classification(
            best = best,
            runnerUp = runnerUp,
            confidence = confidence,
            scores = scores.toMap(),
            matchedSignals = signals.getValue(best).distinct().take(5),
            readOnlyGuard = readOnlyGuard,
            modeHints = hints,
        )
    }

    private fun containsSignal(
        foldedText: String,
        phrase: String,
    ): Boolean {
        if (phrase.isEmpty()) return false
        return if (phrase.all { it.isLetterOrDigit() } && phrase.length <= 4) {
            Regex("""\b${Regex.escape(phrase)}\b""").containsMatchIn(foldedText)
        } else {
            foldedText.contains(phrase)
        }
    }
}
