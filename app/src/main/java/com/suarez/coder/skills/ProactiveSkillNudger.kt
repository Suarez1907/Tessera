package com.suarez.coder.skills

/**
 * Proaktif Beceri Diyeti & Kristalleştirme Dürtücüsü (`ProactiveSkillNudger`).
 *
 * - Her 10 başarılı turda bir veya kritik bir hata çözümünde tekrarlanabilir bir beceri (skill)
 *   kristalleştirme önerisi üretir.
 * - Gereksiz / mükerrer becerileri [SkillRanker] puanlamasına göre budayarak bağlam şişmesini önler.
 */
object ProactiveSkillNudger {

    const val NUDGE_EVERY_N_SUCCESS = 10

    data class NudgeDecision(
        val shouldSuggest: Boolean,
        val reason: String,
        val promptHint: String,
    )

    fun evaluateTurn(
        totalSuccessfulTurns: Int,
        resolvedCriticalFailure: Boolean,
        requestSummary: String,
    ): NudgeDecision {
        if (resolvedCriticalFailure && requestSummary.isNotBlank()) {
            return NudgeDecision(
                shouldSuggest = true,
                reason = "Kritik hata çözümü tamamlandı",
                promptHint = "Bu çözümü kalıcılaştırmak istersen `.coder/skills/` altına kısa bir skill olarak kaydetmemi isteyebilirsin.",
            )
        }
        if (totalSuccessfulTurns > 0 && totalSuccessfulTurns % NUDGE_EVERY_N_SUCCESS == 0) {
            return NudgeDecision(
                shouldSuggest = true,
                reason = "$totalSuccessfulTurns. başarılı tur eşiği",
                promptHint = "Son tekrarlayan iş akışını `.coder/skills/` altında yeniden kullanılabilir bir beceriye (skill) dönüştürebilirsin.",
            )
        }
        return NudgeDecision(false, "", "")
    }

    /**
     * Aynı ada veya çok yüksek içerik benzerliğine sahip mükerrer/düşük sinyalli becerileri eleyip
     * yalnızca en yüksek faydalı [maxCount] beceriyi tutar (Skill Diyeti).
     */
    fun pruneRedundantSkills(
        skills: List<Skill>,
        repoName: String = "",
        files: List<String> = emptyList(),
        dependencies: List<String> = emptyList(),
        maxCount: Int = 20,
    ): List<Skill> {
        if (skills.isEmpty()) return emptyList()
        val ranked = SkillRanker.topForContext(skills, repoName, files, dependencies, limit = skills.size)
        val seenFingerprints = HashSet<String>()
        val kept = ArrayList<Skill>()
        for (scored in ranked) {
            val s = scored.skill
            val fp = (s.name.lowercase().trim() + "|" + s.description.lowercase().replace(Regex("\\s+"), " ").take(80))
            if (seenFingerprints.add(fp)) {
                kept += s
                if (kept.size >= maxCount) break
            }
        }
        return kept
    }
}
