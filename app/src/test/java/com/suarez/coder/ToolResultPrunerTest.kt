package com.suarez.coder

import com.suarez.coder.context.ToolResultPruner
import com.suarez.coder.llm.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolResultPrunerTest {

    private fun history(turns: Int, resultChars: Int = 3000, tool: String = "gradle"): MutableList<ChatMessage> {
        val list = ArrayList<ChatMessage>()
        for (t in 1..turns) {
            list.add(ChatMessage.User("soru $t"))
            list.add(ChatMessage.Assistant("cevap $t"))
            list.add(ChatMessage.ToolResult("call$t", tool, "y".repeat(resultChars), false))
        }
        return list
    }

    // (a) old heavy tool result is pruned and the placeholder format is correct
    @Test
    fun oldHeavyResultIsPrunedWithPlaceholder() {
        val h = history(5)
        val report = ToolResultPruner.prune(h)
        assertTrue(report.prunedCount >= 1)
        val first = (h[2] as ChatMessage.ToolResult).content
        assertTrue(first.startsWith("[Budandı: gradle"))
        assertTrue(first.contains("3000 krk]"))
        assertTrue(first.endsWith("krk]"))
    }

    // (b) recent turns' tool results are preserved
    @Test
    fun recentResultsArePreserved() {
        val h = history(5)
        ToolResultPruner.prune(h)
        for (i in intArrayOf(8, 11, 14)) {
            val content = (h[i] as ChatMessage.ToolResult).content
            assertEquals(3000, content.length)
        }
    }

    // (c) user and assistant messages are never changed
    @Test
    fun userAndAssistantMessagesAreUntouched() {
        val h = history(5)
        val userBefore = h.filterIsInstance<ChatMessage.User>().map { it.text }
        val asstBefore = h.filterIsInstance<ChatMessage.Assistant>().map { it.text }
        ToolResultPruner.prune(h)
        val userAfter = h.filterIsInstance<ChatMessage.User>().map { it.text }
        val asstAfter = h.filterIsInstance<ChatMessage.Assistant>().map { it.text }
        assertEquals(userBefore, userAfter)
        assertEquals(asstBefore, asstAfter)
        assertEquals(15, h.size)
    }

    // (d) outputs below minChars are never pruned
    @Test
    fun shortResultsAreNotPruned() {
        val h = history(6, resultChars = 2000)
        val report = ToolResultPruner.prune(h)
        assertEquals(0, report.prunedCount)
        assertEquals(2000, (h[2] as ChatMessage.ToolResult).content.length)
    }

    // (e) report numbers are consistent with the actual in-place mutations
    @Test
    fun reportNumbersAreConsistent() {
        val h = history(5)
        val before = h.map { (it as? ChatMessage.ToolResult)?.content }
        val report = ToolResultPruner.prune(h)

        var changed = 0
        var savedChars = 0
        val touched = LinkedHashSet<String>()
        h.forEachIndexed { i, m ->
            if (m is ChatMessage.ToolResult) {
                val original = before[i] ?: m.content
                if (m.content != original) {
                    changed++
                    savedChars += original.length - m.content.length
                    touched.add(m.name)
                }
            }
        }

        assertTrue(report.prunedCount >= 1)
        assertEquals(changed, report.prunedCount)
        assertEquals(savedChars, report.savedChars)
        assertEquals(savedChars / 4, report.savedTokensEstimate)
        assertEquals(touched.toList(), report.touchedTools)
    }

    // (f) a second pass changes nothing (idempotent)
    @Test
    fun pruneIsIdempotent() {
        val h = history(5)
        ToolResultPruner.prune(h)
        val snapshot = h.map { (it as? ChatMessage.ToolResult)?.content ?: "" }
        val second = ToolResultPruner.prune(h)
        assertEquals(0, second.prunedCount)
        val after = h.map { (it as? ChatMessage.ToolResult)?.content ?: "" }
        assertEquals(snapshot, after)
    }
}
