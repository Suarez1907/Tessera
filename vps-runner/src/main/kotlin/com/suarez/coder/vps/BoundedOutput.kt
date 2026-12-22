package com.suarez.coder.vps

/**
 * Collects process output up to [maxChars] characters. When there is more, it keeps the start ([headShare] of the
 * limit) and the newest text, and says how much was left out in between. With a [headShare] of 1 only the start is kept.
 */
internal class BoundedOutput(
    private val maxChars: Int,
    headShare: Double,
) {
    private val headLimit = (maxChars * headShare).toInt().coerceIn(0, maxChars)
    private val tailLimit = maxChars - headLimit
    private val head = StringBuilder()
    private val tail = StringBuilder()
    private var dropped = 0L

    fun append(
        chars: CharArray,
        count: Int,
    ) {
        val toHead = minOf(count, headLimit - head.length)
        if (toHead > 0) head.append(chars, 0, toHead)
        if (toHead >= count || tailLimit == 0) return
        val from = maxOf(toHead, 0)
        tail.append(chars, from, count - from)
        // Trimmed in steps, so a long output does not move the whole tail on every read.
        if (tail.length > tailLimit * 2) trimTail()
    }

    private fun trimTail() {
        val extra = tail.length - tailLimit
        if (extra <= 0) return
        tail.delete(0, extra)
        dropped += extra
    }

    override fun toString(): String {
        trimTail()
        return if (dropped == 0L) "$head$tail" else "$head\n... [$dropped chars left out here] ...\n$tail"
    }
}
