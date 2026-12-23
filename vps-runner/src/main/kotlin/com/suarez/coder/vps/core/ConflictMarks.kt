package com.suarez.coder.vps.core

import java.io.File

/** Finds the marks that git puts around the two sides of a conflict. */
internal object ConflictMarks {
    private val REPORTED = Regex("""(.+):(\d+): leftover conflict marker""")

    /** Files with marks in lines that none of the commits [since] has. A file that is about such marks keeps its own. */
    fun filesIn(
        root: File,
        since: List<String>,
        git: (List<String>) -> TreeState.Result,
    ): List<String> =
        since
            .map { commit ->
                git(listOf("git", "-c", "core.quotePath=false", "diff", "--check", commit, "--")).output.lineSequence().mapNotNull { REPORTED.matchEntire(it) }.mapTo(LinkedHashSet()) { it.groupValues[1] to it.groupValues[2].toInt() }
            }.reduce { seen, more -> seen.apply { retainAll(more) } }
            .groupBy({ it.first }, { it.second })
            // A row of equals signs also underlines a heading, so the other marks have to be there too.
            .filter { (path, numbers) -> File(root, path).takeIf { it.isFile }?.readLines().orEmpty().let { lines -> numbers.any { n -> lines.getOrNull(n - 1)?.let { it.startsWith("<<<<<<<") || it.startsWith(">>>>>>>") } == true } } }
            .keys
            .sorted()
}
