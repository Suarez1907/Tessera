package com.suarez.coder.handoff

import com.suarez.coder.handoff.HandoffBudget.ellipsize

/** Paketin deterministik, LF satır sonlu metin özeti. */
object HandoffRenderer {
    const val HEADER: String = "=== MODEL HANDOFF PACKET ==="

    fun render(packet: ModelHandoffPacket, maxChars: Int = ModelHandoffPacket.MAX_CHARS): String {
        val sb = StringBuilder()
        sb.append(HEADER).append('\n')
        sb.append("GOAL: ").append(clean(packet.goal)).append('\n')
        sb.append("LOCKED:\n")
        bullets(sb, packet.lockedConstraints.map(::clean))
        sb.append("TOUCHED:\n")
        bullets(sb, packet.touchedFiles.map { "${clean(it.path)} — ${clean(it.summary)}" })
        sb.append("VERIFIED:\n")
        bullets(sb, packet.verifiedFacts.map(::clean))
        sb.append("OPEN FAILURES:\n")
        bullets(sb, packet.openFailures.map { "[${clean(it.source)}] ${clean(it.exactLine)}" })
        sb.append("NEXT: ").append(clean(packet.nextAction))
        return sb.toString().ellipsize(maxChars)
    }

    private fun bullets(sb: StringBuilder, items: List<String>) {
        if (items.isEmpty()) sb.append("- (none)\n")
        else items.forEach { sb.append("- ").append(it).append('\n') }
    }

    private fun clean(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n').replace("\n", " ⏎ ")
}
