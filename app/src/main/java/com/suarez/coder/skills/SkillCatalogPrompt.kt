package com.suarez.coder.skills

/**
 * Builds a compact, alphabetically sorted, byte-for-byte deterministic (KV-cache friendly) skill
 * catalog summary for the stable context of every model (Architect, Executor, single agent, Free-Only).
 */
object SkillCatalogPrompt {
    const val DEFAULT_MAX_CHARS = 2000
    const val RULE = "Görevle ilgili yetenek varsa kendi kararınla load_skill çağırıp kullan; ilgisiz yetenekleri yükleme."

    fun build(skills: List<Skill>, maxChars: Int = DEFAULT_MAX_CHARS): String? {
        if (maxChars <= 0) return null
        val active = skills.filter { it.enabled }.sortedBy { it.name }
        if (active.isEmpty()) return null
        val header = "YETENEK KATALOGU\n$RULE"
        if (header.length >= maxChars) return header.take(maxChars)
        val sb = StringBuilder(minOf(maxChars, header.length + active.size * 80))
        sb.append(header)
        for (s in active) {
            val desc = s.description.replace('\r', ' ').replace('\n', ' ').trim().take(120)
            val line = "\n- ${s.name}: $desc"
            if (sb.length + line.length > maxChars) break
            sb.append(line)
        }
        return sb.toString()
    }
}
