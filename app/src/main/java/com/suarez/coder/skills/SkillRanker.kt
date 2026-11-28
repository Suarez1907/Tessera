package com.suarez.coder.skills

import kotlin.math.ln
import kotlin.math.roundToInt

data class RankedSkill(
    val skill: Skill,
    val category: SkillCategory,
    val score: Int,
    val summary: String,
)

/**
 * Computes a 0..100 composite score for each skill combining:
 * - Shapley marginal value (0..25)
 * - Session/CI success & usage history (0..30)
 * - Recency factor (0..15)
 * - Active repo technology stack relevance (0..30)
 */
object SkillRanker {

    fun score(
        skill: Skill,
        category: SkillCategory = SkillCategorizer.categorize(skill),
        repoCategories: Set<SkillCategory> = emptySet(),
        shapleyValue: Double = 0.0,
        recencyFactor: Double = 0.5,
    ): Int {
        // 1) Shapley marginal utility (0..25)
        val shapleyPts = (shapleyValue.coerceIn(-1.0, 1.0) * 12.5 + 12.5).coerceIn(0.0, 25.0)

        // 2) Usage & CI success history (0..30)
        val ciRate = skill.postLoadCiSuccessRate ?: 0.55
        val usageBoost = (ln(skill.usageCount.coerceAtLeast(0) + 1.0) * 3.0).coerceAtMost(8.0)
        val failPenalty = (skill.consecutiveCiFailures * 4.0).coerceAtMost(12.0)
        val historyPts = (ciRate * 22.0 + usageBoost - failPenalty).coerceIn(0.0, 30.0)

        // 3) Recency multiplier (0..15)
        val recencyPts = (recencyFactor.coerceIn(0.0, 1.0) * 15.0)

        // 4) Repo stack relevance (0..30)
        val relevancePts = when {
            repoCategories.isEmpty() -> if (category == SkillCategory.GENERAL) 15.0 else 18.0
            category in repoCategories -> 30.0
            category == SkillCategory.ARCHITECTURE_TESTING -> 16.0
            category == SkillCategory.GENERAL -> 10.0
            else -> 4.0
        }

        val statusAdjust = when (skill.status) {
            Skill.Status.ACTIVE -> 0.0
            Skill.Status.DRAFT -> -6.0
            Skill.Status.REVIEW_REQUIRED -> -12.0
        }

        return (shapleyPts + historyPts + recencyPts + relevancePts + statusAdjust)
            .roundToInt()
            .coerceIn(0, 100)
    }

    fun rank(
        skills: List<Skill>,
        repoCategories: Set<SkillCategory> = emptySet(),
        shapleyBySkill: Map<String, Double> = emptyMap(),
        recencyBySkill: Map<String, Double> = emptyMap(),
    ): List<RankedSkill> = skills.map { s ->
        val cat = SkillCategorizer.categorize(s)
        val sc = score(
            skill = s,
            category = cat,
            repoCategories = repoCategories,
            shapleyValue = shapleyBySkill[s.name] ?: 0.0,
            recencyFactor = recencyBySkill[s.name] ?: 0.5,
        )
        RankedSkill(
            skill = s,
            category = cat,
            score = sc,
            summary = SkillCategorizer.shortSummary(s),
        )
    }.sortedWith(compareByDescending<RankedSkill> { it.score }.thenBy { it.skill.name })

    fun topForContext(
        skills: List<Skill>,
        repoName: String = "",
        files: List<String> = emptyList(),
        dependencies: List<String> = emptyList(),
        limit: Int = 8,
        shapleyBySkill: Map<String, Double> = emptyMap(),
    ): List<RankedSkill> {
        val enabled = skills.filter { it.enabled }
        val repoCats = SkillCategorizer.inferRepoCategories(repoName, files, dependencies)
        return rank(enabled, repoCats, shapleyBySkill).take(limit.coerceIn(1, 8))
    }

    /**
     * Formats the top 5-8 stack-relevant skills for the dynamic user/session context block
     * without mutating the static cached system prompt prefix.
     */
    fun formatPrioritizedCatalog(ranked: List<RankedSkill>, limit: Int = 8): String? {
        val top = ranked.take(limit.coerceIn(1, 8))
        if (top.isEmpty()) return null
        return buildString {
            appendLine("ÖNCELİKLİ YETENEK KATALOĞU (aktif repo teknoloji yığınına göre en yüksek puanlılar; diğer tüm yetenekler de load_skill ile çağrılabilir):")
            for (r in top) {
                appendLine("- ${r.skill.name} [${r.category.label} · ${r.score}/100]: ${r.summary}")
            }
        }.trimEnd()
    }
}
