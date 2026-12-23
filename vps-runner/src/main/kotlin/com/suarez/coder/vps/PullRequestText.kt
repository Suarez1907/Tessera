package com.suarez.coder.vps

/** The text of a pull request that a chat adds to message by message. */
internal object PullRequestText {
    const val DIFF_STAT = "## git diff --stat"
    const val SUMMARY = "## Self-Review"
    const val CRITIC = "## Adversarial Critic Review"
    const val RULES = "allowAutoMerge="
    private const val PROOF = "Değişmez Kanıtı:"
    private const val STEP = "#### "
    private const val FOLD = "<details>\n<summary>Earlier in this pull request</summary>\n\n"
    private const val END = "\n\n</details>"
    private const val MAX_CHARS = 24_000

    /** A line that no reader sees. It names the [commit] with which the pull request had a step in it, so that [backTo] finds the step. */
    fun mark(commit: String): String = "<!-- tessera:commit $commit -->"

    /** [newest] tells of the work that was just added. The steps [before] it are folded below, in the order they were made. */
    fun withEarlierWork(
        newest: String,
        before: String,
    ): String = if (before.isBlank()) newest else withFold(newest, stepsIn(before))

    /** What the [text] said when the pull request ended with the commit [then]. The commit [now] has the same work. Null when no step names [then]. */
    fun backTo(
        then: String,
        now: String,
        text: String,
    ): String? {
        val steps = stepsIn(text)
        val at = steps.indexOfLast { mark(then) in it }
        return if (at < 0) null else withFold(steps[at].replace(mark(then), mark(now)), steps.take(at))
    }

    private fun withFold(
        newest: String,
        earlier: List<String>,
    ): String {
        if (earlier.isEmpty()) return newest
        val steps = ArrayDeque(earlier)
        while (steps.size > 1 && steps.sumOf { it.length } > MAX_CHARS) steps.removeFirst()
        return newest.trimEnd() + "\n\n" + FOLD + steps.joinToString("\n\n").take(MAX_CHARS) + END
    }

    /** All steps that a pull request tells of, oldest first. */
    private fun stepsIn(body: String): List<String> {
        // Text that was edited in the browser comes back with other line endings. The mark speaks for the newest commit alone.
        val text = body.replace("\r\n", "\n").replace(CiParityLedger.LOCAL_VERIFIED_MARKER, "")
        val folded = text.substringAfter(FOLD, "").substringBeforeLast(END)
        val last = if (FOLD in text) text.substringBefore(FOLD) + text.substringAfterLast(END, "") else text
        return folded.split("\n\n$STEP").mapIndexed { i, step -> if (i == 0) step else STEP + step }.filter { it.isNotBlank() } + step(last)
    }

    /** What was asked and what came of it. The checks of a step say nothing any more once there is a newer one. Text of another make stays whole. */
    private fun step(text: String): String {
        val lines = text.trim().lines()
        val stat = lines.indexOf(DIFF_STAT)
        val summary = lines.indexOf(SUMMARY)
        val critic = lines.indexOfLast { it == CRITIC }
        val rules = lines.indexOfLast { it.startsWith(RULES) }
        if (stat < 0 || summary < stat || critic < summary || rules < critic) return text.trim()
        val asked = lines.take(stat).filterNot { it.startsWith(PROOF) }
        return listOf(asked, lines.subList(summary + 1, critic), lines.drop(rules + 1))
            .map { it.joinToString("\n").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n\n", prefix = STEP)
    }
}
