package com.suarez.coder.vps.checklist

import com.suarez.coder.agent.RequirementChecklistGate.EvaluationResult
import com.suarez.coder.agent.RequirementChecklistGate.RequirementItem
import java.util.Locale

/**
 * Decides which numbered requirements a job covers, from the code: the changed paths and the diff against the base
 * branch. The worker's summary is not an input, so wording alone never covers an item.
 *
 * An item is covered when a file it names (a path hint) or a symbol it names (a backticked identifier or CamelCase
 * name) appears as a whole word in a changed path or in the diff. An item that names neither cannot be checked
 * against the code, so it is not reported as missing.
 */
object ChecklistCoverage {
    fun evaluate(
        items: List<RequirementItem>,
        changedPaths: Collection<String>,
        diff: String,
    ): EvaluationResult {
        val paths = changedPaths.map { normalizePath(it) }.filter { it.isNotEmpty() }
        val diffLower = diff.lowercase(Locale.ROOT)
        val missing = items.filterNot { isCovered(it, paths, diffLower) }
        val missingNumbers = missing.map { it.number }.toSet()
        return EvaluationResult(
            totalItems = items.size,
            addressedNumbers = items.map { it.number }.filterNot { it in missingNumbers },
            missingItems = missing,
        )
    }

    private fun isCovered(
        item: RequirementItem,
        paths: List<String>,
        diffLower: String,
    ): Boolean {
        if (item.pathHints.isEmpty() && item.symbolHints.isEmpty()) return true
        return (item.pathHints + item.symbolHints).any { name ->
            val word = wordRegex(name)
            word.containsMatchIn(diffLower) || paths.any { word.containsMatchIn(it) }
        }
    }

    /** Matches [name] only where it is not part of a longer identifier or file name. */
    private fun wordRegex(name: String): Regex =
        Regex("""(?<![\p{L}0-9_])${Regex.escape(name.lowercase(Locale.ROOT))}(?![\p{L}0-9_])""")

    private fun normalizePath(raw: String): String =
        raw
            .trim()
            .replace('\\', '/')
            .removePrefix("./")
            .lowercase(Locale.ROOT)
}
