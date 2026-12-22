package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BoundedOutputTest {
    private fun collect(
        text: String,
        max: Int,
        headShare: Double,
        chunk: Int = 7,
    ): String {
        val out = BoundedOutput(max, headShare)
        text.chunked(chunk).forEach { out.append(it.toCharArray(), it.length) }
        return out.toString()
    }

    @Test
    fun shortOutputIsUnchanged() {
        assertEquals("hello world", collect("hello world", 100, 0.25))
        assertEquals("hello world", collect("hello world", 11, 0.25))
    }

    @Test
    fun longOutputLosesItsMiddle() {
        val text = (1..1_000).joinToString("\n")
        val out = collect(text, 200, 0.25)
        assertTrue(out.startsWith("1\n2\n3\n"))
        assertTrue(out.endsWith("\n999\n1000"))
        assertTrue(out.contains("[${text.length - 200} chars left out here]"))
        assertEquals("the size of the chunks does not matter", out, collect(text, 200, 0.25, chunk = 2_000))
    }

    @Test
    fun aFullHeadShareKeepsOnlyTheStart() {
        assertEquals("abcde", collect("abcdefghij", 5, 1.0))
    }
}
