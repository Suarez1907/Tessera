package com.suarez.coder

import com.suarez.coder.evolution.PinnedGoalAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinnedGoalAnchorTest {

    private val anchor = PinnedGoalAnchor()

    @Test
    fun anchorAppliedOnlyForFreeModes() {
        assertTrue(anchor.applies(PinnedGoalAnchor.Mode.FREE_AGENT))
        assertTrue(anchor.applies(PinnedGoalAnchor.Mode.FAST_SMALL))
        assertFalse(anchor.applies(PinnedGoalAnchor.Mode.OTHER))
    }

    @Test
    fun anchorHasThreeLines() {
        val text = PinnedGoalAnchor.Anchor("hedef", "adım 1", "adım 2").render()
        val lines = text.lines()
        assertEquals(3, lines.size)
        assertTrue(lines[0].startsWith("[HEDEF]"))
        assertTrue(lines[1].startsWith("[TAMAMLANAN]"))
        assertTrue(lines[2].startsWith("[ŞİMDİKİ TEK ADIM]"))
    }

    @Test
    fun injectAppendsToDynamicMessageOnly() {
        val out = anchor.apply("kullanıcı mesajı", PinnedGoalAnchor.Mode.FREE_AGENT, "hedef", "yok", "tek adım")
        assertTrue(out.startsWith("kullanıcı mesajı"))
        assertTrue(out.contains("[HEDEF] hedef"))
    }

    @Test
    fun otherModeLeavesMessageUntouched() {
        val msg = "kullanıcı mesajı"
        assertEquals(msg, anchor.apply(msg, PinnedGoalAnchor.Mode.OTHER, "hedef", "yok", "tek adım"))
    }

    @Test
    fun anchorNotDuplicatedWhenAlreadyPresent() {
        val once = anchor.apply("mesaj", PinnedGoalAnchor.Mode.FAST_SMALL, "hedef", "yok", "adım")
        val twice = anchor.apply(once, PinnedGoalAnchor.Mode.FAST_SMALL, "hedef", "yok", "adım")
        assertEquals(once, twice)
    }
}
