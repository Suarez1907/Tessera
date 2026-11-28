package com.suarez.coder.evolution

import org.json.JSONArray
import org.json.JSONObject

enum class DraftVerdict { PROMOTE, KEEP_FREE_ONLY, REJECT }

enum class DraftKind { RULE, ANTIBODY }

data class DraftItem(
    val id: String,
    val kind: DraftKind,
    val text: String,
    val scope: String = "*",
    val source: String = "",
)

data class DraftDecision(
    val item: DraftItem,
    val verdict: DraftVerdict,
    val reason: String,
)

data class DraftJudgeReport(
    val judgeModel: String,
    val decisions: List<DraftDecision>,
    val promoted: Int,
    val keptFreeOnly: Int,
    val rejected: Int,
    val costUsd: Double = 0.0,
    val summary: String = "",
)

/**
 * Evaluates DRAFT rules and antibodies with an optional judge model.
 * - Uses [draftJudgeModel] if non-blank, otherwise falls back to [activeModel].
 * - Never reads or modifies the user's architectModel preference.
 * - Hard-blocks any attempt to delete or disable locked ProofCarryingPatchGate core invariants.
 */
object DraftJudge {

    private val LOCKED_INVARIANT_MARKERS = listOf(
        "proofcarryingpatchgate",
        "proof_carrying_patch_gate",
        "locked_invariant",
        "core_invariant",
        "invariants.json",
    )

    private val DESTRUCTIVE_VERBS = listOf(
        "delete", "remove", "disable", "bypass", "skip",
        "sil", "kaldır", "devre dışı", "atla",
    )

    /** Resolves judge model: explicit [draftJudgeModel] or fallback to [activeModel]. Architect model is never touched. */
    fun resolveJudgeModel(draftJudgeModel: String?, activeModel: String): String =
        draftJudgeModel?.trim()?.takeIf { it.isNotBlank() } ?: activeModel.trim()

    /** True when the draft item targets locked ProofCarryingPatchGate core invariants. */
    fun isProtectedInvariant(item: DraftItem): Boolean {
        val hay = "${item.id} ${item.scope} ${item.source} ${item.text}".lowercase()
        return LOCKED_INVARIANT_MARKERS.any { hay.contains(it) }
    }

    /**
     * Hard guard: rejects any decision set that attempts to delete/disable locked ProofCarryingPatchGate invariants.
     * Throws [IllegalStateException] if violated.
     */
    fun requireNotDeletingCoreInvariants(decisions: List<DraftDecision>) {
        for (d in decisions) {
            if (!isProtectedInvariant(d.item)) continue
            val hay = "${d.item.text} ${d.reason}".lowercase()
            val triesToDelete = d.verdict == DraftVerdict.REJECT || DESTRUCTIVE_VERBS.any { hay.contains(it) }
            check(!triesToDelete) {
                "ProofCarryingPatchGate çekirdek değişmezi (${d.item.id}) hakem kararıyla silinemez veya devre dışı bırakılamaz."
            }
        }
    }

    fun buildSystemPrompt(): String = """
        Sen kıdemli bir yazılım mühendisliği hakemisin.
        Sana verilen DRAFT kural ve antikor adaylarını şu 3 ölçüte göre değerlendir:
        1. Yalnızca zayıf/ücretsiz (free) modellerin yaptığı bir hata mı (KEEP_FREE_ONLY), yoksa güçlü/frontier modeller için de geçerli evrensel bir mühendislik değişmezi mi (PROMOTE)?
        2. Mevcut aktif kurallarla çakışma veya tekrar var mı (REJECT)?
        3. Yanlış pozitif (false-positive) riski yüksek mi (REJECT)?

        ÖNEMLİ GÜVENLİK KURALI: ProofCarryingPatchGate çekirdek değişmezlerini (invariants) asla silme veya devre dışı bırakma.

        Yalnızca geçerli JSON dizisi döndür, başka açıklama ekleme:
        [{"id":"<aday-id>","verdict":"PROMOTE|KEEP_FREE_ONLY|REJECT","reason":"Tek cümlelik Türkçe gerekçe."}]
    """.trimIndent()

    fun buildUserPrompt(drafts: List<DraftItem>, activeRules: List<String>): String = buildString {
        if (activeRules.isNotEmpty()) {
            appendLine("## Mevcut Aktif Kurallar")
            activeRules.take(25).forEach { appendLine("- $it") }
            appendLine()
        }
        appendLine("## Değerlendirilecek Taslak Adaylar")
        for (d in drafts) {
            appendLine("- id=${d.id} | tür=${d.kind.name} | kapsam=${d.scope} | metin=${d.text}")
        }
    }

    /** Parses judge JSON array output into typed decisions; missing items default to KEEP_FREE_ONLY. */
    fun parseDecisions(raw: String, drafts: List<DraftItem>): List<DraftDecision> {
        val cleaned = extractJsonArray(raw)
        val byId = LinkedHashMap<String, Pair<DraftVerdict, String>>()
        if (cleaned != null) {
            runCatching {
                val arr = JSONArray(cleaned)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id").trim()
                    if (id.isBlank()) continue
                    val verdict = runCatching { DraftVerdict.valueOf(o.optString("verdict").trim().uppercase()) }
                        .getOrDefault(DraftVerdict.KEEP_FREE_ONLY)
                    val reason = o.optString("reason").trim().ifBlank { "Gerekçe belirtilmedi." }
                    byId[id] = verdict to reason
                }
            }
        }
        return drafts.map { item ->
            val pair = byId[item.id]
            val verdict = pair?.first ?: DraftVerdict.KEEP_FREE_ONLY
            val reason = pair?.second ?: "Hakem yanıtında yer almadı; taslak olarak korundu."
            // Never allow LLM output to silently reject a protected core invariant.
            if (isProtectedInvariant(item) && verdict == DraftVerdict.REJECT) {
                DraftDecision(item, DraftVerdict.PROMOTE, "ProofCarryingPatchGate çekirdek değişmezi koruması: silinemedi, korundu.")
            } else {
                DraftDecision(item, verdict, reason)
            }
        }
    }

    /** Evaluates [drafts] using [completer] and enforces core invariant protection. */
    suspend fun evaluateDrafts(
        drafts: List<DraftItem>,
        activeRules: List<String>,
        judgeModel: String,
        completer: EvolutionCompleter,
        maxUsd: Double = 0.05,
    ): DraftJudgeReport {
        if (drafts.isEmpty()) {
            return DraftJudgeReport(
                judgeModel = judgeModel,
                decisions = emptyList(),
                promoted = 0,
                keptFreeOnly = 0,
                rejected = 0,
                summary = "Değerlendirilecek taslak kural veya antikor bulunamadı.",
            )
        }
        val completion = completer.complete(buildSystemPrompt(), buildUserPrompt(drafts, activeRules), maxUsd)
        val decisions = parseDecisions(completion?.text.orEmpty(), drafts)
        requireNotDeletingCoreInvariants(decisions)
        val promoted = decisions.count { it.verdict == DraftVerdict.PROMOTE }
        val kept = decisions.count { it.verdict == DraftVerdict.KEEP_FREE_ONLY }
        val rejected = decisions.count { it.verdict == DraftVerdict.REJECT }
        val summary = "Hakem ($judgeModel): $promoted yükseltildi · $kept free-only · $rejected reddedildi."
        return DraftJudgeReport(
            judgeModel = judgeModel,
            decisions = decisions,
            promoted = promoted,
            keptFreeOnly = kept,
            rejected = rejected,
            costUsd = completion?.costUsd ?: 0.0,
            summary = summary,
        )
    }

    /** Applies [decisions] to [ruleStore] after enforcing the ProofCarryingPatchGate invariant guard. */
    fun applyDecisions(decisions: List<DraftDecision>, ruleStore: ScopedRuleStore?) {
        requireNotDeletingCoreInvariants(decisions)
        if (ruleStore == null) return
        for (d in decisions) {
            if (d.item.kind != DraftKind.RULE) continue
            when (d.verdict) {
                DraftVerdict.PROMOTE -> ruleStore.restore(d.item.id)
                DraftVerdict.KEEP_FREE_ONLY -> Unit
                DraftVerdict.REJECT -> ruleStore.archive(d.item.id)
            }
        }
    }

    private fun extractJsonArray(raw: String): String? {
        val trimmed = raw.trim()
        val start = trimmed.indexOf('[')
        val end = trimmed.lastIndexOf(']')
        if (start < 0 || end <= start) return null
        return trimmed.substring(start, end + 1)
    }
}
