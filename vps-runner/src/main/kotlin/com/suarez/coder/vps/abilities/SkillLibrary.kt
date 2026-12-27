package com.suarez.coder.vps.abilities

import com.suarez.coder.vps.core.TreeState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.ln

/**
 * Hundreds of skills that a job can search with the command `skills` (runner/library). Too many to list for every job, so
 * the words of the request are looked up here, and only those that fit it well are offered. The search is the one of the
 * command.
 *
 * Measured with 1115 skills and Ergo as the judge of what helps: of 24 requests that the library has something for, such
 * as an investor deck or a slow query, 20 got an offer and 19 of these had a skill that helps; of 42 requests about this
 * repository, 3 got one.
 */
class SkillLibrary(
    private val dir: File,
) {
    class Entry(
        val name: String,
        val about: String,
        val group: String,
        val source: String,
        val bytes: Long,
    )

    private class Index(
        val readAt: Long,
        val entries: List<Entry>,
    ) {
        val texts: List<List<String>> by lazy { entries.map { wordsOf("${"${it.name.replace('-', ' ')} ".repeat(NAME_WEIGHT)}${it.about}") } }
        val mean: Double by lazy { texts.sumOf { it.size }.toDouble() / texts.size.coerceAtLeast(1) }
    }

    @Volatile private var index = Index(0, emptyList())

    private fun index(): Index {
        val file = File(dir, INDEX)
        val at = file.lastModified()
        if (at != index.readAt) {
            val all = runCatching { JSONArray(file.readText()) }.getOrDefault(JSONArray())
            index =
                Index(
                    at,
                    (0 until all.length()).mapNotNull { all.optJSONObject(it) }.map {
                        Entry(it.optString("name"), it.optString("about"), it.optString("group"), it.optString("source"), it.optLong("bytes"))
                    },
                )
        }
        return index
    }

    fun entries(): List<Entry> = index().entries

    /** The skills that fit [words], which are English, the best first. Empty when none fits well, as for most requests about code. */
    fun fitting(words: String): List<Entry> {
        val asked = wordsOf(words).distinct()
        val index = index()
        if (asked.size < MIN_WORDS || index.entries.isEmpty()) return emptyList()
        val rarity = asked.associateWith { word -> index.texts.count { word in it }.let { n -> ln(1 + (index.texts.size - n + 0.5) / (n + 0.5)) } }
        val all = rarity.values.sum()
        return index.entries
            .zip(index.texts)
            .map { (entry, text) ->
                entry to
                    asked.sumOf { word ->
                        val n = text.count { it == word }
                        if (n == 0) 0.0 else rarity.getValue(word) * n * (SATURATION + 1) / (n + SATURATION * (1 - LENGTH_SHARE + LENGTH_SHARE * text.size / index.mean))
                    }
            }.filter { (entry, score) -> score >= MIN_SCORE && score >= MIN_SHARE * all && entry.bytes <= MAX_BYTES }
            .sortedByDescending { it.second }
            .take(MAX_OFFERED)
            .map { it.first }
    }

    /** Puts [skills] where the tools of a job in [worktree] can read them, and says so. */
    fun offer(
        skills: List<Entry>,
        worktree: File,
    ): String {
        val lines =
            skills.mapNotNull { skill ->
                val from = File(dir, skill.name)
                val at = "${TreeState.LOG_DIR}/skills/${skill.name}"
                val isThere = File(from, Skill.MAIN).isFile && runCatching { from.copyRecursively(File(worktree, at), overwrite = true) }.getOrDefault(false)
                if (isThere) "- ${skill.name} ($at/${Skill.MAIN}): ${skill.about.take(MAX_ABOUT)}" else null
            }
        return if (lines.isEmpty()) "" else HEADER + lines.joinToString("") { "\n$it" }
    }

    fun toJson(): JSONObject =
        JSONObject().put("skills", JSONArray(entries().map { JSONObject().put("name", it.name).put("about", it.about).put("group", it.group).put("source", it.source) }))

    companion object {
        private const val INDEX = "index.json"
        private const val NAME_WEIGHT = 3
        private const val MIN_WORDS = 3
        private const val MIN_SCORE = 15.0

        /** How much of the weight of the asked words a skill has to have. */
        private const val MIN_SHARE = 0.25
        private const val MAX_OFFERED = 3
        private const val MAX_BYTES = 8_000_000L
        private const val MAX_ABOUT = 300
        private const val SATURATION = 1.2
        private const val LENGTH_SHARE = 0.75
        private const val HEADER =
            "[harness] The library of skills has these for the words of the request. When one of them is about this kind of work, read its file with read_file before you start; leave the others. " +
                "They were written for other agents: use your own tools for what they ask, and what the user and the repository say comes first."
        private val WORD = Regex("[a-z0-9+#]+")
        private val ENDINGS = listOf("ing", "ers", "er", "ed", "es", "s")
        private val SMALL_WORDS =
            (
                "a an and any are as at be by can do for from how i in into is it its make my new not of on or our should so that the this to use used user using want wants we what when with you your work skill"
            ).split(" ").toSet()

        /** The words of [text] without their endings, in the way of the command `skills`. */
        internal fun wordsOf(text: String): List<String> =
            WORD
                .findAll(text.lowercase())
                .map { it.value }
                .filter { it !in SMALL_WORDS && (it.length > 1 || it[0].isDigit()) }
                .map { word ->
                    val stem = ENDINGS.firstOrNull { word.endsWith(it) && word.length - it.length >= MIN_STEM }?.let { word.dropLast(it.length) } ?: word
                    if (stem.length > MIN_STEM) stem.trimEnd('e') else stem
                }.toList()

        private const val MIN_STEM = 4
    }
}
