package com.suarez.coder.handoff

/** Deterministic, human/model-readable rendering of a [ModelHandoffPacket]. LF line endings only. */
object HandoffRenderer {

    const val HEADER = "=== MODEL HANDOFF PACKET ==="

    const val SECTION_GOAL = "Goal:"
    const val SECTION_LOCKED_CONSTRAINTS = "Locked constraints (do not change):"
    const val SECTION_TOUCHED_FILES = "Touched files:"
    const val SECTION_VERIFIED_FACTS = "Verified facts (do not re-discover):"
    const val SECTION_OPEN_FAILURES = "Open failures (exact lines):"
    const val SECTION_NEXT_ACTION = "Next action:"

    private const val NONE = "- (none)"

    /** Renders the packet as-is; callers wanting redaction/capping use [ModelHandoffPacket.renderSummary]. */
    fun render(packet: ModelHandoffPacket): String = buildString {
        append(HEADER).append('\n')
        append(SECTION_GOAL).append(' ').append(packet.goal).append('\n')
        appendList(SECTION_LOCKED_CONSTRAINTS, packet.lockedConstraints)
        appendList(SECTION_TOUCHED_FILES, packet.touchedFiles.map { f ->
            if (f.summary.isEmpty()) f.path else "${f.path} — ${f.summary}"
        })
        appendList(SECTION_VERIFIED_FACTS, packet.verifiedFacts)
        appendList(SECTION_OPEN_FAILURES, packet.openFailures.map { "[${it.source}] ${it.exactLine}" })
        append(SECTION_NEXT_ACTION).append(' ').append(packet.nextAction)
    }.replace("\r\n", "\n").replace('\r', '\n')

    private fun StringBuilder.appendList(title: String, items: List<String>) {
        append(title).append('\n')
        if (items.isEmpty()) {
            append(NONE).append('\n')
        } else {
            items.forEach { append("- ").append(it).append('\n') }
        }
    }
}
