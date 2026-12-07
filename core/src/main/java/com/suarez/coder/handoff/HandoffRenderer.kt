package com.suarez.coder.handoff

/**
 * ModelHandoffPacket'in insan/model okunur özeti. Aynı [HandoffBudget.MAX_CHARS] bütçesi
 * içinde kalır ve sır maskelemesinden geçirilir. Downstream prompt'a blok olarak enjekte edilir.
 */
object HandoffRenderer {
    const val HEADER = "[MODEL HANDOFF]"

    fun render(
        packet: ModelHandoffPacket,
        maxChars: Int = HandoffBudget.MAX_CHARS,
    ): String {
        val p = HandoffBudget.fit(packet.sanitized(), maxChars)
        val text =
            buildString {
                appendLine(HEADER)
                appendLine("GOAL: ${p.goal}")
                if (p.lockedConstraints.isNotEmpty()) {
                    appendLine("LOCKED: " + p.lockedConstraints.joinToString(" | "))
                }
                if (p.touchedFiles.isNotEmpty()) {
                    appendLine("TOUCHED:")
                    p.touchedFiles.forEach { appendLine("- ${it.path} — ${it.summary}") }
                }
                if (p.verifiedFacts.isNotEmpty()) {
                    appendLine("VERIFIED:")
                    p.verifiedFacts.forEach { appendLine("- $it") }
                }
                if (p.openFailures.isNotEmpty()) {
                    appendLine("OPEN FAILURES (tekrar deneme):")
                    p.openFailures.forEach { appendLine("- [${it.source}] ${it.exactLine}") }
                }
                append("NEXT: ${p.nextAction}")
            }
        return if (text.length <= maxChars) text else with(HandoffBudget) { text.takeSafe(maxChars) }
    }
}
