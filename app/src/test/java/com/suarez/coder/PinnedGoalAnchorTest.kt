package com.suarez.coder

import com.suarez.coder.evolution.PinnedGoalAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedGoalAnchorTest {

    private val anchor = PinnedGoalAnchor()

    @Test
    fun freeAgentTurnsGetThreeFixedLines() {
        val out = anchor.apply(
            userMessage = "continue",
            mode = PinnedGoalAnchor.Mode.FREE_AGENT,
            goal = "Katman 9-15 kur",
            completed = "CheckpointStack yazıldı",
            nextStep = "ImpactRadiusGuard testini yaz",
        )
        val lines = out.lines()
        assertTrue(lines.contains("[HEDEF] Katman 9-15 kur"))
        assertTrue(lines.contains("[TAMAMLANAN] CheckpointStack yazıldı"))
        assertTrue(lines.contains("[ŞİMDİKİ TEK ADIM] ImpactRadiusGuard testini yaz"))
        assertTrue(out.startsWith("continue"))
    }

    @Test
    fun fastSmallAlsoApplies() {
        assertTrue(anchor.applies(PinnedGoalAnchor.Mode.FAST_SMALL))
        val out = anchor.apply("step", PinnedGoalAnchor.Mode.FAST_SMALL, "g", "c", "n")
        PinnedGoalAnchor.HEADERS.forEach { assertTrue(out.contains(it)) }
    }

    @Test
    fun otherModesAreUntouched() {
        val msg = "plain message"
        assertEquals(msg, anchor.apply(msg, PinnedGoalAnchor.Mode.OTHER, "g", "c", "n"))
        assertFalse(anchor.applies(PinnedGoalAnchor.Mode.OTHER))
    }

    @Test
    fun anchorIsNotDuplicated() {
        val once = anchor.apply("m", PinnedGoalAnchor.Mode.FREE_AGENT, "g", "c", "n")
        val twice = anchor.apply(once, PinnedGoalAnchor.Mode.FREE_AGENT, "g", "c", "n")
        assertEquals(once, twice)
        assertEquals(1, twice.split("[HEDEF]").size - 1)
    }

    @Test
    fun blankFieldsFallBackToDash() {
        val out = anchor.apply("", PinnedGoalAnchor.Mode.FREE_AGENT, " ", "", " ")
        assertEquals("[HEDEF] -\n[TAMAMLANAN] -\n[ŞİMDİKİ TEK ADIM] -", out)
    }
}
