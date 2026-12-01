package com.suarez.coder.mesh

import java.util.concurrent.ConcurrentHashMap

/**
 * 5. ParallelMergeArbitrator (Paralel Bot / DAG Çakışma Hakemi & FileOwnershipLock).
 *
 * - Paralel botlar (`BotRunnerPool`) ve `ContractDagRunner` düğümleri arasında dosya/satır sahiplik kilidi sağlar.
 * - İki düğüm aynı dosyaya farklı satır bölgelerinde dokunduğunda temiz 3-yollu satır birleştirmesi yapar.
 * - Gerçek çakışma oluşursa yalnızca çakışan hunk'ı [MicroConsultChannel] hakemliğine (Kilitli Mimar) sunar.
 */
class ParallelMergeArbitrator {

    data class OwnershipKey(val path: String, val startLine: Int?, val endLine: Int?)

    private val locks = ConcurrentHashMap<String, MutableList<Pair<String, OwnershipKey>>>()

    @Synchronized
    fun acquire(ownerId: String, path: String, startLine: Int? = null, endLine: Int? = null): Boolean {
        val norm = path.trim().removePrefix("./")
        val existing = locks.getOrPut(norm) { ArrayList() }
        val conflict = existing.any { (otherOwner, range) ->
            otherOwner != ownerId && overlaps(range, startLine, endLine)
        }
        if (conflict) return false
        existing.add(ownerId to OwnershipKey(norm, startLine, endLine))
        return true
    }

    @Synchronized
    fun releaseOwner(ownerId: String) {
        val emptyKeys = ArrayList<String>()
        locks.forEach { (path, entries) ->
            entries.removeAll { it.first == ownerId }
            if (entries.isEmpty()) emptyKeys += path
        }
        emptyKeys.forEach { locks.remove(it) }
    }

    @Synchronized
    fun ownerOf(path: String): String? = locks[path.trim().removePrefix("./")]?.firstOrNull()?.first

    private fun overlaps(a: OwnershipKey, startB: Int?, endB: Int?): Boolean {
        if (a.startLine == null || a.endLine == null || startB == null || endB == null) return true
        return a.startLine <= endB && startB <= a.endLine
    }

    data class ConflictHunk(
        val path: String,
        val startLine: Int,
        val endLine: Int,
        val conflictBlock: String,
    )

    data class MergeResult(
        val merged: Boolean,
        val content: String,
        val conflictHunk: ConflictHunk? = null,
    )

    /**
     * Satır tabanlı deterministik 3-yollu birleştirme.
     * [left] ve [right] aynı taban [base]'in ayrık bölgelerini değiştirdiyse otomatik birleştirir;
     * aynı satır bölgesini farklı şekilde değiştirdiyse yalnızca çakışan hunk'ı döner.
     */
    fun mergeThreeWay(path: String, base: String, left: String, right: String): MergeResult {
        if (left == right) return MergeResult(true, left)
        if (left == base) return MergeResult(true, right)
        if (right == base) return MergeResult(true, left)

        val b = base.lines()
        val l = left.lines()
        val r = right.lines()

        val lRange = diffSpan(b, l)
        val rRange = diffSpan(b, r)

        if (lRange.second < rRange.first) {
            // Left değişimi tamamen Right değişiminin üstünde -> temiz birleştirme
            val combined = l.subList(0, lRange.third) +
                b.subList(lRange.second, rRange.first) +
                r.subList(rRange.first, r.size)
            return MergeResult(true, combined.joinToString("\n"))
        }
        if (rRange.second < lRange.first) {
            val combined = r.subList(0, rRange.third) +
                b.subList(rRange.second, lRange.first) +
                l.subList(lRange.first, l.size)
            return MergeResult(true, combined.joinToString("\n"))
        }

        val s = minOf(lRange.first, rRange.first)
        val lEnd = lRange.third.coerceIn(s, l.size)
        val rEnd = rRange.third.coerceIn(s, r.size)
        val hunkText = buildString {
            appendLine("<<<<<<< LEFT ($path:${s + 1})")
            l.subList(s, lEnd).forEach { appendLine(it) }
            appendLine("=======")
            r.subList(s, rEnd).forEach { appendLine(it) }
            appendLine(">>>>>>> RIGHT")
        }.trimEnd()
        return MergeResult(
            merged = false,
            content = hunkText,
            conflictHunk = ConflictHunk(path, s + 1, maxOf(lEnd, rEnd), hunkText),
        )
    }

    /**
     * Kilitli Mimar hakemliğinde çakışan hunk'ı [MicroConsultChannel] ile çözmeyi dener.
     */
    suspend fun resolveConflictWithArchitect(
        conflict: ConflictHunk,
        lockedArchitectId: String,
        consultChannel: MicroConsultChannel,
        packet: HandoffPacket,
    ): String {
        val consultPacket = packet.copy(
            targetFiles = listOf(TargetRange(conflict.path, conflict.startLine, conflict.endLine)),
            rootCauseDigest = "Paralel birleştirme çakışması:\n${conflict.conflictBlock}",
        )
        val res = consultChannel.requestSurgicalGuidance(
            lockedArchitectId = lockedArchitectId,
            packet = consultPacket,
            relevantFiles = mapOf(conflict.path to conflict.conflictBlock),
            focusLineHint = conflict.startLine,
        )
        return res.guidance
    }

    /** (prefixUnchangedCount, baseSuffixStartIdx, modifiedSpanEndIdx) döner. */
    private fun diffSpan(base: List<String>, mod: List<String>): Triple<Int, Int, Int> {
        var pre = 0
        val minLen = minOf(base.size, mod.size)
        while (pre < minLen && base[pre] == mod[pre]) pre++
        var suf = 0
        while (suf < minLen - pre && base[base.size - 1 - suf] == mod[mod.size - 1 - suf]) suf++
        return Triple(pre, base.size - suf, mod.size - suf)
    }
}
