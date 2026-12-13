package com.suarez.coder.omni

import com.suarez.coder.data.RoleRoutingMatrix
import java.util.Locale

/**
 * Snapshot of repo/session context passed to [OmniCapabilityRouter] without I/O or network calls.
 */
data class OmniRoutingContext(
    val activeRepo: String = "",
    val activeBranch: String = "",
    val contextFiles: List<String> = emptyList(),
    val hasAttachments: Boolean = false,
    val hasVpsConfigured: Boolean = false,
    val roleRoutingMatrix: RoleRoutingMatrix = RoleRoutingMatrix(),
    val knownBotHandles: Map<String, String> = emptyMap(),
    val readOnlyBotIds: Set<String> = setOf(OmniCapabilityRouter.RESEARCHER_BOT_ID),
    val lockedBotIds: Set<String> = emptySet(),
    val previousCapability: OmniCapability? = null,
    /**
     * The chat has an unfinished write task (no PR delivered yet). A short conversational follow-up ("durum ne",
     * "niye duruyorsun") then continues that task instead of becoming a chat answer that does no work.
     */
    val openTask: Boolean = false,
)

/**
 * Deterministic, zero-network-latency capability router for Unified Omni-Bot (`@tessera`).
 *
 * Classification priority:
 * 1. Explicit user override tags (`@kodcu`, `@researcher`, `@arastirmaci`, `@konsey`, etc.) ALWAYS win.
 * 2. Weighted bilingual (TR/EN) intent signals + file/repo/attachment context.
 * 3. Safe fallback to [OmniCapability.DIRECT_CHAT] for conversational/ambiguous short prompts.
 *
 * Hard guarantees:
 * - Zero network calls, zero clocks, zero randomness: identical inputs produce byte-identical decisions.
 * - [OmniCapability.RESEARCH_READ_ONLY] ALWAYS returns `readOnlyEnforced = true`.
 * - Locked (`locked = true`) role bindings in [OmniRoutingContext.roleRoutingMatrix] are read-only inspected and never mutated.
 * - `allowAutoMerge` is ALWAYS `false`.
 */
object OmniCapabilityRouter {

    const val OMNI_BOT_ID = "template-omni-tessera"

    /** Longest message still treated as a follow-up of an open task. */
    const val OPEN_TASK_FOLLOW_UP_CHARS = 160
    const val OMNI_HANDLE = "@tessera"
    const val KODCU_BOT_ID = "template-feature-builder"
    const val EVO_BOT_ID = "template-self-evo-free"
    const val CI_BOT_ID = "template-ci-bug-fixer"
    const val TEST_QA_BOT_ID = "template-test-qa"
    const val RESEARCHER_BOT_ID = "template-researcher-bot"
    const val KONSEY_TARGET_ID = "pinned-konsey"

    private val OMNI_TRIGGER_HANDLES = setOf("@tessera", "@omni", "@omnibot")

    // Boundary-guarded @mention matching so email addresses (user@tessera.io) never trigger overrides.
    private val MENTION_RE = Regex("(?<![A-Za-z0-9._%+-])@([A-Za-z0-9_\\-çğıöşüÇĞİÖŞÜ]+)")
    private val OMNI_TRIGGER_RE = Regex("(?<![A-Za-z0-9._%+-])@(?:tessera|omni|omnibot)(?![A-Za-z0-9_-])", RegexOption.IGNORE_CASE)
    private val NAMED_CODE_FILE_RE = Regex(
        """[\w./-]+\.(kt|kts|java|py|ts|tsx|js|jsx|go|rs|swift|dart|c|cpp|h|cs|rb|php|gradle|yml|yaml|json|toml|xml)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val NAMED_UI_FILE_RE = Regex(
        """[\w./-]*(screen|dialog|sheet|card|ui|view|page|component|theme|layout|shader)[\w./-]*\.(kt|tsx|jsx|html|css|xml)\b|\.(html|css|tsx|jsx)\b""",
        RegexOption.IGNORE_CASE,
    )

    private data class WeightedSignal(
        val phrase: String,
        val weight: Double,
        val tag: String = phrase,
    )

    private val COUNCIL_SIGNALS = listOf(
        WeightedSignal("konsey", 3.5, "konsey"),
        WeightedSignal("council", 3.5, "council"),
        WeightedSignal("coklu model", 3.2, "multi-model"),
        WeightedSignal("multi-model", 3.2, "multi-model"),
        WeightedSignal("multi model", 3.0, "multi-model"),
        WeightedSignal("debate", 3.0, "debate"),
        WeightedSignal("tartisma", 2.8, "debate"),
        WeightedSignal("tartis", 2.6, "debate"),
        WeightedSignal("karsilastir", 2.2, "compare"),
        WeightedSignal("compare approaches", 2.6, "compare"),
        WeightedSignal("trade-off", 2.5, "trade-off"),
        WeightedSignal("tradeoff", 2.5, "trade-off"),
        WeightedSignal("pros and cons", 2.5, "pros-cons"),
        WeightedSignal("arti eksi", 2.4, "pros-cons"),
        WeightedSignal("uzlasi", 2.5, "consensus"),
        WeightedSignal("consensus", 2.5, "consensus"),
        WeightedSignal("oylama", 2.4, "vote"),
        WeightedSignal("mimari karar", 2.6, "arch-decision"),
        WeightedSignal("architectural decision", 2.6, "arch-decision"),
        WeightedSignal("panel", 1.8, "panel"),
    )

    private val UI_VERIFY_SIGNALS = listOf(
        WeightedSignal("playwright", 4.0, "playwright"),
        WeightedSignal("vps_visual_qa", 4.0, "visual-qa"),
        WeightedSignal("vps_verify_web_ui", 4.0, "web-ui-verify"),
        WeightedSignal("visual qa", 3.5, "visual-qa"),
        WeightedSignal("gorsel dogrulama", 3.4, "visual-verify"),
        WeightedSignal("ui dogrula", 3.4, "ui-verify"),
        WeightedSignal("ui verify", 3.4, "ui-verify"),
        WeightedSignal("verify ui", 3.4, "ui-verify"),
        WeightedSignal("web ui", 3.0, "web-ui"),
        WeightedSignal("ekran goruntusu", 2.8, "screenshot"),
        WeightedSignal("screenshot", 2.8, "screenshot"),
        WeightedSignal("roborazzi", 3.0, "roborazzi"),
        WeightedSignal("e2e", 2.4, "e2e"),
        WeightedSignal("tarayici", 2.2, "browser"),
        WeightedSignal("browser", 2.2, "browser"),
        WeightedSignal("compose ui", 2.0, "compose-ui"),
        WeightedSignal("layout", 1.5, "layout"),
        WeightedSignal("responsive", 1.8, "responsive"),
        WeightedSignal("viewport", 2.0, "viewport"),
        WeightedSignal("dom", 1.5, "dom"),
        WeightedSignal("tiklanabilir", 1.8, "clickable"),
        WeightedSignal("render", 1.4, "render"),
    )

    private val ADVERSARIAL_REVIEW_SIGNALS = listOf(
        WeightedSignal("adversarial", 4.0, "adversarial"),
        WeightedSignal("elestirel incele", 3.8, "adversarial-review"),
        WeightedSignal("elestirel", 3.2, "adversarial"),
        WeightedSignal("code review", 3.5, "code-review"),
        WeightedSignal("kod incele", 3.5, "code-review"),
        WeightedSignal("pr incele", 3.5, "pr-review"),
        WeightedSignal("review pr", 3.5, "pr-review"),
        WeightedSignal("review this", 3.0, "review"),
        WeightedSignal("diff incele", 3.4, "diff-review"),
        WeightedSignal("inspect diff", 3.4, "diff-review"),
        WeightedSignal("security review", 3.5, "security-review"),
        WeightedSignal("guvenlik taramasi", 3.4, "security-audit"),
        WeightedSignal("vulnerability", 3.0, "vulnerability"),
        WeightedSignal("zafiyet", 3.0, "vulnerability"),
        WeightedSignal("acik bul", 2.8, "audit"),
        WeightedSignal("audit", 2.8, "audit"),
        WeightedSignal("denetim", 2.8, "audit"),
        WeightedSignal("denetle", 2.8, "audit"),
        WeightedSignal("red team", 3.2, "red-team"),
        WeightedSignal("critic", 2.6, "critic"),
        WeightedSignal("risk analizi", 2.8, "risk-analysis"),
        WeightedSignal("risk analysis", 2.8, "risk-analysis"),
        WeightedSignal("kirmizi cizgi", 2.4, "red-line-check"),
        WeightedSignal("find bugs", 2.5, "bug-hunt"),
    )

    private val READ_ONLY_GUARD_SIGNALS = listOf(
        WeightedSignal("salt-okunur", 4.5, "read-only-guard"),
        WeightedSignal("salt okunur", 4.5, "read-only-guard"),
        WeightedSignal("read-only", 4.5, "read-only-guard"),
        WeightedSignal("read only", 4.5, "read-only-guard"),
        WeightedSignal("degisiklik yapma", 4.2, "no-edit-guard"),
        WeightedSignal("kod degistirme", 4.2, "no-edit-guard"),
        WeightedSignal("kod yazma", 4.0, "no-edit-guard"),
        WeightedSignal("do not modify", 4.2, "no-edit-guard"),
        WeightedSignal("don't modify", 4.2, "no-edit-guard"),
        WeightedSignal("without editing", 4.0, "no-edit-guard"),
        WeightedSignal("sadece oku", 3.8, "read-only-guard"),
        WeightedSignal("sadece arastir", 4.0, "research-only"),
    )

    private val RESEARCH_SIGNALS = listOf(
        WeightedSignal("arastir", 3.2, "research"),
        WeightedSignal("research", 3.2, "research"),
        WeightedSignal("literatur", 3.0, "literature"),
        WeightedSignal("literature", 3.0, "literature"),
        WeightedSignal("last30days", 3.5, "last30days"),
        WeightedSignal("son 30 gun", 3.2, "last30days"),
        WeightedSignal("web search", 3.0, "web-search"),
        WeightedSignal("web'de ara", 3.0, "web-search"),
        WeightedSignal("dokumantasyon", 2.6, "docs"),
        WeightedSignal("documentation", 2.6, "docs"),
        WeightedSignal("investigate", 2.6, "investigate"),
        WeightedSignal("rapor hazirla", 2.6, "report"),
        WeightedSignal("nasil calisir", 2.4, "how-works"),
        WeightedSignal("how does", 2.4, "how-works"),
        WeightedSignal("explain", 2.2, "explain"),
        WeightedSignal("acikla", 2.2, "explain"),
        WeightedSignal("anlat", 2.0, "explain"),
        WeightedSignal("ozetle", 2.2, "summarize"),
        WeightedSignal("summarize", 2.2, "summarize"),
        WeightedSignal("analiz et", 2.1, "analyze"),
        WeightedSignal("analyze", 2.1, "analyze"),
        WeightedSignal("nedir", 2.0, "what-is"),
        WeightedSignal("what is", 2.0, "what-is"),
        WeightedSignal("why does", 1.9, "why"),
        WeightedSignal("neden", 1.6, "why"),
        WeightedSignal("listele", 1.6, "list"),
        WeightedSignal("incele", 1.4, "inspect"),
    )

    private val CODE_BUILD_SIGNALS = listOf(
        WeightedSignal("pr ac", 3.4, "open-pr"),
        WeightedSignal("pull request", 3.2, "pr"),
        WeightedSignal("branch", 2.4, "branch"),
        WeightedSignal("dal ac", 2.8, "branch"),
        WeightedSignal("commit", 2.6, "commit"),
        WeightedSignal("patch", 2.6, "patch"),
        WeightedSignal("apply diff", 2.8, "diff"),
        WeightedSignal("diff uygula", 2.8, "diff"),
        WeightedSignal("refactor", 2.8, "refactor"),
        WeightedSignal("yeniden duzenle", 2.6, "refactor"),
        WeightedSignal("implement", 2.8, "implement"),
        WeightedSignal("uygula", 2.3, "implement"),
        WeightedSignal("gelistir", 2.6, "develop"),
        WeightedSignal("kodla", 2.8, "code"),
        WeightedSignal("ekle", 2.2, "add"),
        WeightedSignal("olustur", 2.2, "create"),
        WeightedSignal("create", 2.1, "create"),
        WeightedSignal("degistir", 2.4, "modify"),
        WeightedSignal("guncelle", 2.3, "update"),
        WeightedSignal("update", 2.1, "update"),
        WeightedSignal("duzelt", 2.6, "fix"),
        WeightedSignal("fix", 2.6, "fix"),
        WeightedSignal("bug", 2.0, "bug"),
        WeightedSignal("hata", 1.7, "error"),
        WeightedSignal("crashes", 2.2, "crash"),
        WeightedSignal("cokuyor", 2.2, "crash"),
        WeightedSignal("gradle", 2.4, "gradle"),
        WeightedSignal("derle", 2.5, "compile"),
        WeightedSignal("compile", 2.5, "compile"),
        WeightedSignal("build", 2.2, "build"),
        WeightedSignal("apk", 2.4, "apk"),
        WeightedSignal("test yaz", 2.8, "write-test"),
        WeightedSignal("write test", 2.8, "write-test"),
        WeightedSignal("unit test", 2.5, "unit-test"),
        WeightedSignal("birim test", 2.5, "unit-test"),
        WeightedSignal("ci hatasi", 2.8, "ci-fix"),
        WeightedSignal("ci fix", 2.8, "ci-fix"),
        WeightedSignal("vps", 2.2, "vps"),
        WeightedSignal("migrate", 2.4, "migrate"),
        WeightedSignal("kaldir", 2.0, "remove"),
        WeightedSignal("remove", 2.0, "remove"),
        WeightedSignal("delete", 2.0, "delete"),
        WeightedSignal("sil", 1.8, "delete"),
        WeightedSignal("rename", 2.2, "rename"),
        WeightedSignal("add feature", 2.8, "feature"),
        WeightedSignal("ozellik ekle", 2.8, "feature"),
    )

    private val GREETING_SIGNALS = listOf(
        WeightedSignal("merhaba", 2.2, "greeting"),
        WeightedSignal("selam", 2.2, "greeting"),
        WeightedSignal("hello", 2.2, "greeting"),
        WeightedSignal("hi", 1.8, "greeting"),
        WeightedSignal("hey", 1.8, "greeting"),
        WeightedSignal("tesekkur", 2.0, "thanks"),
        WeightedSignal("thanks", 2.0, "thanks"),
        WeightedSignal("thank you", 2.0, "thanks"),
        WeightedSignal("nasilsin", 2.0, "smalltalk"),
        WeightedSignal("tamam", 1.5, "ack"),
        WeightedSignal("gunaydin", 2.0, "greeting"),
        WeightedSignal("iyi aksamlar", 2.0, "greeting"),
    )

    private val TIE_BREAK_ORDER = listOf(
        OmniCapability.RESEARCH_READ_ONLY,
        OmniCapability.COUNCIL_DEBATE,
        OmniCapability.UI_VERIFY_WEB,
        OmniCapability.ADVERSARIAL_REVIEW,
        OmniCapability.CODE_BUILD_VPS,
        OmniCapability.DIRECT_CHAT,
    )

    fun normalizeTag(raw: String): String {
        val folded = foldTurkish(raw.trim().removePrefix("@"))
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .trim('-')
            .ifBlank { "bot" }
        return "@$folded"
    }

    fun hasOmniTrigger(prompt: String): Boolean = OMNI_TRIGGER_RE.containsMatchIn(prompt)

    fun stripTriggerAndOverrideTags(prompt: String): String {
        val trimmed = prompt.trim()
        if (trimmed.isEmpty()) return ""
        val firstOverride = findFirstOverrideTag(trimmed)
        var cleaned = OMNI_TRIGGER_RE.replace(trimmed, " ")
        if (firstOverride != null) {
            cleaned = cleaned.replaceFirst(firstOverride.rawToken, " ")
        }
        return cleaned.replace(Regex("\\s+"), " ").trim().ifBlank { trimmed }
    }

    /**
     * Routes [prompt] deterministically to an [OmniRoutingDecision].
     * Pure function: zero network calls, zero clocks, zero mutations to [context].
     */
    fun route(
        prompt: String,
        context: OmniRoutingContext = OmniRoutingContext(),
    ): OmniRoutingDecision {
        val raw = prompt.trim()
        if (raw.isEmpty()) {
            return OmniRoutingDecision(
                primaryCapability = OmniCapability.DIRECT_CHAT,
                confidence = 1.0,
                reason = "Boş istek doğrudan sohbete yönlendirildi",
                suggestedBotId = null,
                readOnlyEnforced = false,
                fallbackCapability = OmniCapability.RESEARCH_READ_ONLY,
                matchedSignals = emptyList(),
                lockedBindingPreserved = isBindingLocked(OmniCapability.DIRECT_CHAT, null, context),
                allowAutoMerge = false,
            )
        }

        // Priority 1: Explicit user override tags ALWAYS win over heuristic scoring.
        findFirstOverrideTag(raw)?.let { tag ->
            resolveExplicitOverride(tag, raw, context)?.let { return it }
        }

        val cleaned = stripTriggerAndOverrideTags(raw)
        val folded = foldTurkish(cleaned)

        val scores = linkedMapOf(
            OmniCapability.RESEARCH_READ_ONLY to 0.0,
            OmniCapability.CODE_BUILD_VPS to 0.0,
            OmniCapability.UI_VERIFY_WEB to 0.0,
            OmniCapability.ADVERSARIAL_REVIEW to 0.0,
            OmniCapability.COUNCIL_DEBATE to 0.0,
            OmniCapability.DIRECT_CHAT to 1.0, // calm baseline for conversational prompts
        )
        val signalsByCap = OmniCapability.entries.associateWith { ArrayList<String>() }

        fun applySignals(cap: OmniCapability, table: List<WeightedSignal>) {
            for (sig in table) {
                if (containsSignal(folded, sig.phrase)) {
                    scores[cap] = scores.getValue(cap) + sig.weight
                    signalsByCap.getValue(cap).add(sig.tag)
                }
            }
        }

        applySignals(OmniCapability.COUNCIL_DEBATE, COUNCIL_SIGNALS)
        applySignals(OmniCapability.UI_VERIFY_WEB, UI_VERIFY_SIGNALS)
        applySignals(OmniCapability.ADVERSARIAL_REVIEW, ADVERSARIAL_REVIEW_SIGNALS)
        applySignals(OmniCapability.RESEARCH_READ_ONLY, READ_ONLY_GUARD_SIGNALS)
        applySignals(OmniCapability.RESEARCH_READ_ONLY, RESEARCH_SIGNALS)
        applySignals(OmniCapability.CODE_BUILD_VPS, CODE_BUILD_SIGNALS)

        // Strict read-only guard penalizes mutation capability when user asks not to modify code.
        val hasReadOnlyGuard = signalsByCap.getValue(OmniCapability.RESEARCH_READ_ONLY).any {
            it == "read-only-guard" || it == "no-edit-guard" || it == "research-only"
        }
        if (hasReadOnlyGuard) {
            scores[OmniCapability.CODE_BUILD_VPS] = (scores.getValue(OmniCapability.CODE_BUILD_VPS) - 3.0).coerceAtLeast(0.0)
        }

        // File, repository, and attachment context adjustments.
        val codeFilesInPrompt = NAMED_CODE_FILE_RE.findAll(cleaned).map { it.value }.toList()
        val uiFilesInPrompt = NAMED_UI_FILE_RE.findAll(cleaned).map { it.value }.toList()
        if (codeFilesInPrompt.isNotEmpty()) {
            val editBoost = if (scores.getValue(OmniCapability.CODE_BUILD_VPS) > 0.0) 1.6 else 0.9
            if (!hasReadOnlyGuard) {
                scores[OmniCapability.CODE_BUILD_VPS] = scores.getValue(OmniCapability.CODE_BUILD_VPS) + editBoost
                signalsByCap.getValue(OmniCapability.CODE_BUILD_VPS).add("file:${codeFilesInPrompt.first()}")
            } else {
                scores[OmniCapability.RESEARCH_READ_ONLY] = scores.getValue(OmniCapability.RESEARCH_READ_ONLY) + 1.0
                signalsByCap.getValue(OmniCapability.RESEARCH_READ_ONLY).add("file:${codeFilesInPrompt.first()}")
            }
        }
        if (uiFilesInPrompt.isNotEmpty() && scores.getValue(OmniCapability.UI_VERIFY_WEB) > 0.0) {
            scores[OmniCapability.UI_VERIFY_WEB] = scores.getValue(OmniCapability.UI_VERIFY_WEB) + 1.5
            signalsByCap.getValue(OmniCapability.UI_VERIFY_WEB).add("ui-file")
        }
        if (context.hasAttachments) {
            val looksLikeUiVerify = scores.getValue(OmniCapability.UI_VERIFY_WEB) > 0.0 ||
                containsAny(folded, listOf("ekran", "goruntu", "screen", "ui", "bak", "check", "hizala", "bozuk", "gorunuyor"))
            if (looksLikeUiVerify && !hasReadOnlyGuard && scores.getValue(OmniCapability.CODE_BUILD_VPS) < 2.5) {
                scores[OmniCapability.UI_VERIFY_WEB] = scores.getValue(OmniCapability.UI_VERIFY_WEB) + 2.2
                signalsByCap.getValue(OmniCapability.UI_VERIFY_WEB).add("attachment")
            }
        }
        if (!hasReadOnlyGuard && (context.contextFiles.isNotEmpty() || context.activeRepo.isNotBlank())) {
            if (scores.getValue(OmniCapability.CODE_BUILD_VPS) > 0.0) {
                scores[OmniCapability.CODE_BUILD_VPS] = scores.getValue(OmniCapability.CODE_BUILD_VPS) + 0.6
                if (context.activeRepo.isNotBlank()) {
                    signalsByCap.getValue(OmniCapability.CODE_BUILD_VPS).add("repo-ctx")
                }
            }
        }
        if (!hasReadOnlyGuard && context.hasVpsConfigured && scores.getValue(OmniCapability.CODE_BUILD_VPS) > 0.0) {
            scores[OmniCapability.CODE_BUILD_VPS] = scores.getValue(OmniCapability.CODE_BUILD_VPS) + 0.3
        }

        // Only apply greeting boost when no specialist capability matched strongly.
        val maxSpecialistScore = OmniCapability.entries
            .filter { it != OmniCapability.DIRECT_CHAT }
            .maxOf { scores.getValue(it) }
        if (maxSpecialistScore < 1.5) {
            applySignals(OmniCapability.DIRECT_CHAT, GREETING_SIGNALS)
        }
        if (cleaned.endsWith("?") && maxSpecialistScore < 1.5 && scores.getValue(OmniCapability.RESEARCH_READ_ONLY) == 0.0) {
            scores[OmniCapability.RESEARCH_READ_ONLY] = scores.getValue(OmniCapability.RESEARCH_READ_ONLY) + 1.4
            signalsByCap.getValue(OmniCapability.RESEARCH_READ_ONLY).add("question-mark")
        }

        // Deterministic winner & runner-up selection.
        val ranked = TIE_BREAK_ORDER.sortedByDescending { scores.getValue(it) }
        if (context.openTask && ranked.first() == OmniCapability.DIRECT_CHAT && cleaned.length <= OPEN_TASK_FOLLOW_UP_CHARS) {
            return OmniRoutingDecision(
                primaryCapability = OmniCapability.CODE_BUILD_VPS,
                confidence = 0.9,
                reason = "Süren görevin devamı",
                suggestedBotId = suggestedBotForHeuristic(OmniCapability.CODE_BUILD_VPS, folded, context),
                readOnlyEnforced = false,
                fallbackCapability = OmniCapability.DIRECT_CHAT,
                explicitOverrideTag = null,
                matchedSignals = listOf("open-task"),
                lockedBindingPreserved = isBindingLocked(OmniCapability.CODE_BUILD_VPS, null, context),
                allowAutoMerge = false,
            )
        }
        val primary = ranked.first()
        val runnerUp = ranked.getOrNull(1) ?: OmniCapability.DIRECT_CHAT
        val primaryScore = scores.getValue(primary)
        val runnerUpScore = scores.getValue(runnerUp)

        val confidence = if (primary == OmniCapability.DIRECT_CHAT && maxSpecialistScore < 1.0) {
            0.78
        } else {
            val total = scores.values.sum().coerceAtLeast(1.0)
            val margin = (primaryScore - runnerUpScore).coerceAtLeast(0.0)
            val rawConf = 0.50 + (primaryScore / total) * 0.35 + (margin / (primaryScore + 1.0)) * 0.20
            rawConf.coerceIn(0.50, 0.98)
        }

        val suggestedBotId = suggestedBotForHeuristic(primary, folded, context)
        val readOnlyEnforced = primary == OmniCapability.RESEARCH_READ_ONLY ||
            primary == OmniCapability.ADVERSARIAL_REVIEW ||
            primary == OmniCapability.COUNCIL_DEBATE ||
            (suggestedBotId != null && suggestedBotId in context.readOnlyBotIds)

        val fallback = if (runnerUp != primary && scores.getValue(runnerUp) > 0.5) {
            runnerUp
        } else {
            defaultFallbackFor(primary)
        }

        val matched = signalsByCap.getValue(primary).distinct().take(5)
        val reason = buildHeuristicReason(primary, matched, hasReadOnlyGuard, context)

        return OmniRoutingDecision(
            primaryCapability = primary,
            confidence = confidence,
            reason = reason,
            suggestedBotId = suggestedBotId,
            readOnlyEnforced = readOnlyEnforced,
            fallbackCapability = fallback,
            explicitOverrideTag = null,
            matchedSignals = matched,
            lockedBindingPreserved = isBindingLocked(primary, suggestedBotId, context),
            allowAutoMerge = false,
        )
    }

    private data class ParsedMention(
        val rawToken: String,
        val normalizedTag: String,
    )

    private fun findFirstOverrideTag(prompt: String): ParsedMention? {
        for (match in MENTION_RE.findAll(prompt)) {
            val norm = normalizeTag(match.groupValues[1])
            if (norm in OMNI_TRIGGER_HANDLES) continue
            return ParsedMention(rawToken = match.value, normalizedTag = norm)
        }
        return null
    }

    private fun resolveExplicitOverride(
        mention: ParsedMention,
        rawPrompt: String,
        context: OmniRoutingContext,
    ): OmniRoutingDecision? {
        val tag = mention.normalizedTag
        val folded = foldTurkish(rawPrompt)
        val mapped: Pair<OmniCapability, String?>? = when (tag) {
            "@arastirmaci", "@researcher", "@research", "@arastirma" ->
                OmniCapability.RESEARCH_READ_ONLY to RESEARCHER_BOT_ID
            "@kodcu", "@feature", "@coder", "@vps" ->
                OmniCapability.CODE_BUILD_VPS to KODCU_BOT_ID
            "@evrim", "@evo" ->
                OmniCapability.CODE_BUILD_VPS to EVO_BOT_ID
            "@ci", "@fixer" ->
                OmniCapability.CODE_BUILD_VPS to CI_BOT_ID
            "@konsey", "@council" ->
                OmniCapability.COUNCIL_DEBATE to KONSEY_TARGET_ID
            "@playwright", "@uiverify", "@visualqa", "@ui" ->
                OmniCapability.UI_VERIFY_WEB to TEST_QA_BOT_ID
            "@review", "@reviewer", "@critic", "@audit", "@denetim", "@elestirmen" ->
                OmniCapability.ADVERSARIAL_REVIEW to TEST_QA_BOT_ID
            "@testci", "@qa", "@test" -> {
                val cap = if (UI_VERIFY_SIGNALS.any { containsSignal(folded, it.phrase) }) {
                    OmniCapability.UI_VERIFY_WEB
                } else {
                    OmniCapability.CODE_BUILD_VPS
                }
                cap to TEST_QA_BOT_ID
            }
            "@chat", "@sohbet", "@direct" ->
                OmniCapability.DIRECT_CHAT to null
            else -> {
                val normalizedKnown = context.knownBotHandles.entries.firstOrNull {
                    normalizeTag(it.key) == tag
                }?.value
                if (normalizedKnown != null) {
                    val cap = if (normalizedKnown in context.readOnlyBotIds) {
                        OmniCapability.RESEARCH_READ_ONLY
                    } else {
                        OmniCapability.CODE_BUILD_VPS
                    }
                    cap to normalizedKnown
                } else {
                    null
                }
            }
        }
        if (mapped == null) return null
        val (cap, botId) = mapped
        val readOnly = cap == OmniCapability.RESEARCH_READ_ONLY ||
            cap == OmniCapability.ADVERSARIAL_REVIEW ||
            cap == OmniCapability.COUNCIL_DEBATE ||
            (botId != null && botId in context.readOnlyBotIds)
        return OmniRoutingDecision(
            primaryCapability = cap,
            confidence = 1.0,
            reason = "Açık kullanıcı etiketi ($tag)",
            suggestedBotId = botId,
            readOnlyEnforced = readOnly,
            fallbackCapability = defaultFallbackFor(cap),
            explicitOverrideTag = tag,
            matchedSignals = listOf("override:$tag"),
            lockedBindingPreserved = isBindingLocked(cap, botId, context),
            allowAutoMerge = false,
        )
    }

    private fun suggestedBotForHeuristic(
        primary: OmniCapability,
        foldedPrompt: String,
        context: OmniRoutingContext,
    ): String? = when (primary) {
        OmniCapability.RESEARCH_READ_ONLY -> RESEARCHER_BOT_ID
        OmniCapability.COUNCIL_DEBATE -> KONSEY_TARGET_ID
        OmniCapability.UI_VERIFY_WEB, OmniCapability.ADVERSARIAL_REVIEW -> TEST_QA_BOT_ID
        OmniCapability.DIRECT_CHAT -> null
        OmniCapability.CODE_BUILD_VPS -> when {
            containsAny(foldedPrompt, listOf("ci hatasi", "ci fix", "github actions", "build failed")) -> CI_BOT_ID
            containsAny(foldedPrompt, listOf("oz-evrim", "evrim", "self-evo")) -> EVO_BOT_ID
            containsAny(foldedPrompt, listOf("test yaz", "write test", "unit test", "birim test")) -> TEST_QA_BOT_ID
            else -> KODCU_BOT_ID
        }
    }

    private fun defaultFallbackFor(primary: OmniCapability): OmniCapability = when (primary) {
        OmniCapability.RESEARCH_READ_ONLY -> OmniCapability.DIRECT_CHAT
        OmniCapability.CODE_BUILD_VPS -> OmniCapability.DIRECT_CHAT
        OmniCapability.UI_VERIFY_WEB -> OmniCapability.CODE_BUILD_VPS
        OmniCapability.ADVERSARIAL_REVIEW -> OmniCapability.RESEARCH_READ_ONLY
        OmniCapability.COUNCIL_DEBATE -> OmniCapability.ADVERSARIAL_REVIEW
        OmniCapability.DIRECT_CHAT -> OmniCapability.RESEARCH_READ_ONLY
    }

    private fun buildHeuristicReason(
        primary: OmniCapability,
        matched: List<String>,
        hasReadOnlyGuard: Boolean,
        context: OmniRoutingContext,
    ): String {
        val signalPreview = matched.take(3).joinToString(", ")
        return when (primary) {
            OmniCapability.RESEARCH_READ_ONLY -> when {
                hasReadOnlyGuard -> "Salt-okunur araştırma korundu ($signalPreview)"
                signalPreview.isNotBlank() -> "Araştırma / okuma sinyali ($signalPreview)"
                else -> "Salt-okunur bilgi ve araştırma isteği"
            }
            OmniCapability.CODE_BUILD_VPS -> when {
                context.hasVpsConfigured && signalPreview.isNotBlank() -> "Kod / VPS geliştirme sinyali ($signalPreview)"
                signalPreview.isNotBlank() -> "Kod düzenleme / PR sinyali ($signalPreview)"
                else -> "Kod geliştirme isteği"
            }
            OmniCapability.UI_VERIFY_WEB -> if (signalPreview.isNotBlank()) {
                "UI / Playwright doğrulama sinyali ($signalPreview)"
            } else {
                "Görsel / UI doğrulama isteği"
            }
            OmniCapability.ADVERSARIAL_REVIEW -> if (signalPreview.isNotBlank()) {
                "Eleştirel inceleme / denetim sinyali ($signalPreview)"
            } else {
                "Salt-okunur kod ve güvenlik incelemesi"
            }
            OmniCapability.COUNCIL_DEBATE -> if (signalPreview.isNotBlank()) {
                "Çoklu model tartışma sinyali ($signalPreview)"
            } else {
                "Çoklu model Konsey kararı"
            }
            OmniCapability.DIRECT_CHAT -> if (signalPreview.isNotBlank()) {
                "Doğrudan sohbet ($signalPreview)"
            } else {
                "Genel sohbet / doğrudan yanıt"
            }
        }
    }

    private fun isBindingLocked(
        capability: OmniCapability,
        suggestedBotId: String?,
        context: OmniRoutingContext,
    ): Boolean {
        val roleLocked = context.roleRoutingMatrix.isLocked(capability.associatedRole)
        val botLocked = suggestedBotId != null && suggestedBotId in context.lockedBotIds
        return roleLocked || botLocked
    }

    private fun containsSignal(foldedText: String, phrase: String): Boolean {
        if (phrase.isEmpty()) return false
        return if (phrase.all { it.isLetterOrDigit() } && phrase.length <= 4) {
            Regex("""\b${Regex.escape(phrase)}\b""").containsMatchIn(foldedText)
        } else {
            foldedText.contains(phrase)
        }
    }

    private fun containsAny(foldedText: String, phrases: List<String>): Boolean =
        phrases.any { containsSignal(foldedText, it) }

    internal fun foldTurkish(raw: String): String = raw
        .replace('İ', 'i')
        .replace('I', 'i')
        .lowercase(Locale.ROOT)
        .replace('ı', 'i')
        .replace('ş', 's')
        .replace('ğ', 'g')
        .replace('ü', 'u')
        .replace('ö', 'o')
        .replace('ç', 'c')
}
