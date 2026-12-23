package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PullRequestTextTest {
    private fun text(
        asked: String,
        summary: String,
    ) = "$asked\n\nDeğişmez Kanıtı: 0/0 geçti\n\n## git diff --stat\nREADME.md | 1 +\n\n## Gradle\nBUILD SUCCESSFUL\n\n## Self-Review\n$summary\n\n" +
        "## Adversarial Critic Review\nSKIPPED\n\nallowAutoMerge=false · blockMain=true · Draft PR (merge edilmez)\n"

    @Test
    fun theStepsStandInTheirOrderInOneFold() {
        val second = PullRequestText.withEarlierWork(text("Second", "Two.\n\n- with a list"), text("First", "One."))
        val third = PullRequestText.withEarlierWork(text("Third", "Three."), second)

        assertTrue(third, third.startsWith(text("Third", "Three.").trimEnd() + "\n\n<details>"))
        val fold = third.substringAfter("</summary>\n\n")
        assertEquals("#### First\n\nOne.\n\n#### Second\n\nTwo.\n\n- with a list\n\n</details>", fold)
    }

    @Test
    fun whatSomeoneWroteIntoTheTextStays() {
        val edited = ("Merge on Friday.\n\n" + text("First", "One.") + "\nTested on my phone.").replace("\n", "\r\n")
        val second = PullRequestText.withEarlierWork(text("Second", "Two."), edited)
        assertTrue(second, second.endsWith("#### Merge on Friday.\n\nFirst\n\nOne.\n\nTested on my phone.\n\n</details>"))

        val third = PullRequestText.withEarlierWork(text("Third", "Three."), "$second\n\nSeen by a human.")
        assertTrue(third, third.endsWith("#### Second\n\nTwo.\n\nSeen by a human.\n\n</details>"))

        val foreign = PullRequestText.withEarlierWork(text("Second", "Two."), "Opened by hand.\n\n## Plan\nAll of it.")
        assertTrue(foreign, foreign.endsWith("</summary>\n\nOpened by hand.\n\n## Plan\nAll of it.\n\n</details>"))
    }

    @Test
    fun theMarkThatLetsCiSkipItsHeavyJobsIsNotInherited() {
        val mark = CiParityLedger.LOCAL_VERIFIED_MARKER
        for (before in listOf(text("First", "One.").replace("allowAutoMerge", "$mark\n\nallowAutoMerge"), "Edited by hand.\n$mark")) {
            assertFalse(mark in PullRequestText.withEarlierWork(text("Second", "Two."), before))
            assertTrue(mark in PullRequestText.withEarlierWork(text("Second", "Two.") + mark, before))
        }
    }

    @Test
    fun theTextGoesBackToWhatItSaidAtAnEarlierCommit() {
        fun marked(
            asked: String,
            summary: String,
            commit: String,
        ) = "${text(asked, summary)}\n${PullRequestText.mark(commit)}\n"
        val second = PullRequestText.withEarlierWork(marked("Second", "Two.", "c2"), marked("First", "One.", "c1"))
        val third = PullRequestText.withEarlierWork(marked("Third", "Three.", "c3"), second)

        val first = "#### First\n\nOne.\n\n"
        assertEquals(first + PullRequestText.mark("new"), PullRequestText.backTo("c1", "new", third))
        val back = PullRequestText.backTo("c2", "new", third)!!
        assertEquals("#### Second\n\nTwo.\n\n${PullRequestText.mark("new")}\n\n<details>\n<summary>Earlier in this pull request</summary>\n\n$first${PullRequestText.mark("c1")}\n\n</details>", back)
        assertNull(PullRequestText.backTo("unknown", "new", third))

        val another = PullRequestText.withEarlierWork(marked("Another", "Four.", "c4"), back)
        assertTrue(another, another.endsWith("$first${PullRequestText.mark("c1")}\n\n#### Second\n\nTwo.\n\n${PullRequestText.mark("new")}\n\n</details>"))
        assertEquals(back, PullRequestText.backTo("new", "new", another))
    }

    @Test
    fun theOldestStepsGoWhenThereIsNoRoom() {
        var all = text("Step 0", "x".repeat(4_000))
        for (i in 1..9) all = PullRequestText.withEarlierWork(text("Step $i", "x".repeat(4_000)), all)
        assertTrue(all.length < 30_000)
        assertFalse("#### Step 0\n" in all)
        assertTrue("#### Step 8\n" in all)
    }
}
