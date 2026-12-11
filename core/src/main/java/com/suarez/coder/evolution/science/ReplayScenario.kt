package com.suarez.coder.evolution.science

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * A frozen real task that can be run again: the repository at the exact commit it started from, the request, the
 * files it touched and the command that decides success. Every real task that finishes becomes one; tasks that were
 * red first and fixed later are the most valuable (they separate a good configuration from a bad one).
 */
data class ReplayScenario(
    val id: String,
    val repo: String,
    val baseSha: String,
    val prompt: String,
    val targetFiles: List<String>,
    val verifyCommand: String,
    /** What a correct solution does: true = verify passes. */
    val expectPass: Boolean = true,
    /** Task type: bugfix, feature, refactor, test, ui, build, docs. */
    val category: String = "feature",
    /** 1..3 by size (files touched, turns needed). */
    val difficulty: Int = 1,
    val createdAt: Long = System.currentTimeMillis(),
    val sourceTaskId: String = "",
    /** The original run needed a repair round before green (red then fixed). */
    val redThenFixed: Boolean = false,
    /** Recent outcomes across evaluated configurations (most recent last), used to keep informative scenarios. */
    val outcomes: List<Boolean> = emptyList(),
    /** Ever used to pick a candidate (selection set). Fresh held-out scenarios never have been. */
    val usedForSelection: Boolean = false,
) {
    val runnable: Boolean get() =
        repo.matches(Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")) && baseSha.matches(Regex("^[0-9a-fA-F]{7,40}$")) &&
            prompt.isNotBlank() && verifyCommand.isNotBlank()

    val cell: String get() = "$category:$difficulty"

    /** p(1-p) of observed outcomes: 0 for scenarios every configuration passes or every one fails. */
    val informativeness: Double get() {
        if (outcomes.size < 2) return 0.25
        val p = outcomes.count { it }.toDouble() / outcomes.size
        return p * (1 - p)
    }

    val alwaysPasses: Boolean get() = outcomes.size >= 4 && outcomes.all { it }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("repo", repo).put("baseSha", baseSha).put("prompt", prompt)
        .put("targetFiles", JSONArray(targetFiles)).put("verifyCommand", verifyCommand).put("expectPass", expectPass)
        .put("category", category).put("difficulty", difficulty).put("createdAt", createdAt).put("sourceTaskId", sourceTaskId)
        .put("redThenFixed", redThenFixed).put("outcomes", JSONArray(outcomes)).put("usedForSelection", usedForSelection)

    companion object {
        fun fromJson(o: JSONObject): ReplayScenario? {
            val id = o.optString("id").trim().ifBlank { return null }
            val files = o.optJSONArray("targetFiles")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            val outs = o.optJSONArray("outcomes")?.let { a -> (0 until a.length()).map { a.optBoolean(it) } }.orEmpty()
            return ReplayScenario(
                id = id, repo = o.optString("repo"), baseSha = o.optString("baseSha"), prompt = o.optString("prompt"),
                targetFiles = files, verifyCommand = o.optString("verifyCommand"), expectPass = o.optBoolean("expectPass", true),
                category = o.optString("category", "feature"), difficulty = o.optInt("difficulty", 1).coerceIn(1, 3),
                createdAt = o.optLong("createdAt"), sourceTaskId = o.optString("sourceTaskId"),
                redThenFixed = o.optBoolean("redThenFixed"), outcomes = outs, usedForSelection = o.optBoolean("usedForSelection"),
            )
        }

        /** Coarse task type from the request and the touched paths. */
        fun classify(prompt: String, files: List<String>): String {
            val p = prompt.lowercase()
            return when {
                files.isNotEmpty() && files.all { it.contains("/test/") || it.contains("Test.") || it.contains(".test.") } -> "test"
                files.any { it.endsWith(".gradle.kts") || it.endsWith(".gradle") || it.contains(".github/workflows") } -> "build"
                Regex("\\b(hata|bug|fix|düzelt|crash|çök)").containsMatchIn(p) -> "bugfix"
                Regex("\\b(refactor|yeniden düzenle|sadeleştir|rename|taşı)").containsMatchIn(p) -> "refactor"
                Regex("\\b(ekran|ui|tasarım|buton|renk|layout|compose)").containsMatchIn(p) -> "ui"
                files.isNotEmpty() && files.all { it.endsWith(".md") } -> "docs"
                else -> "feature"
            }
        }

        fun difficultyOf(filesTouched: Int, turns: Int): Int = when {
            filesTouched >= 6 || turns >= 12 -> 3
            filesTouched >= 3 || turns >= 6 -> 2
            else -> 1
        }

        fun sha256(s: String): String =
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/**
 * The growing measurement set. Limits are per (task type × difficulty) cell, not global, so rare kinds of work are not
 * pushed out by common ones; the scenario dropped is the least informative (every configuration passes or fails it),
 * while a share of easy ones always stays to catch regressions. Scenarios newer than [FRESH_MS] that were never used
 * for selection form the fresh held-out slice: only improvement there counts for acceptance.
 */
class ReplayScenarioPool(private val file: File?) {
    private val lock = Any()
    private val items = LinkedHashMap<String, ReplayScenario>()
    private var loaded = false

    fun all(): List<ReplayScenario> = synchronized(lock) { load(); items.values.toList() }

    fun size(): Int = all().size

    /** Adds a scenario (one per source task); returns false for duplicates and non-runnable ones. */
    fun add(s: ReplayScenario): Boolean = synchronized(lock) {
        load()
        if (!s.runnable) return false
        if (items.containsKey(s.id) || (s.sourceTaskId.isNotBlank() && items.values.any { it.sourceTaskId == s.sourceTaskId })) return false
        items[s.id] = s
        enforceCellCaps()
        save()
        true
    }

    fun recordOutcome(id: String, passed: Boolean) = synchronized(lock) {
        load()
        val s = items[id] ?: return@synchronized
        items[id] = s.copy(outcomes = (s.outcomes + passed).takeLast(MAX_OUTCOMES))
        save()
    }

    fun markUsedForSelection(ids: Collection<String>) = synchronized(lock) {
        load()
        ids.forEach { id -> items[id]?.let { items[id] = it.copy(usedForSelection = true) } }
        save()
    }

    /** Never-selected scenarios from the last [FRESH_MS]: the only place an improvement counts for acceptance. */
    fun freshHeldOut(now: Long = System.currentTimeMillis()): List<ReplayScenario> =
        all().filter { !it.usedForSelection && now - it.createdAt <= FRESH_MS }

    /** Stable 70/30 split by SHA-256 of the id (memorizing the selection set does not help on the other 30%). */
    fun isSelectionSide(s: ReplayScenario): Boolean = ReplayScenario.sha256(s.id).take(2).toInt(16) % 10 < 7

    /**
     * A stratified sample of [n] scenarios: round-robin over cells so every kind of work is represented, most
     * informative first inside a cell. Deterministic for a given [seed].
     */
    fun stratifiedSample(n: Int, pool: List<ReplayScenario> = all(), seed: Long = 0L): List<ReplayScenario> {
        val byCell = pool.groupBy { it.cell }.toSortedMap()
            .mapValues { (_, v) -> v.sortedWith(compareByDescending<ReplayScenario> { it.informativeness }.thenBy { ReplayScenario.sha256(it.id + seed) }).toMutableList() }
        val out = ArrayList<ReplayScenario>()
        while (out.size < n && byCell.values.any { it.isNotEmpty() }) {
            for ((_, list) in byCell) { if (out.size >= n) break; if (list.isNotEmpty()) out += list.removeAt(0) }
        }
        return out
    }

    private fun enforceCellCaps() {
        for ((_, cell) in items.values.groupBy { it.cell }) {
            if (cell.size <= PER_CELL_CAP) continue
            val canaries = cell.filter { it.alwaysPasses }.sortedBy { it.createdAt }
            val keepCanaries = canaries.takeLast((PER_CELL_CAP * CANARY_SHARE).toInt()).map { it.id }.toSet()
            val victims = cell.filter { it.id !in keepCanaries && !it.redThenFixed }
                .sortedWith(compareBy<ReplayScenario> { it.informativeness }.thenBy { it.createdAt })
            victims.take(cell.size - PER_CELL_CAP).forEach { items.remove(it.id) }
        }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = file ?: return
        if (!f.isFile) return
        val parsed = runCatching { JSONObject(f.readText()).optJSONArray("scenarios") }.getOrNull()
        if (parsed == null) {
            // Never treat a damaged file as "empty" and overwrite it: keep it aside.
            runCatching { f.renameTo(File(f.parentFile, f.name + ".corrupt-" + System.currentTimeMillis())) }
            return
        }
        for (i in 0 until parsed.length()) parsed.optJSONObject(i)?.let(ReplayScenario::fromJson)?.let { items[it.id] = it }
    }

    private fun save() {
        val f = file ?: return
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(JSONObject().put("v", 1).put("scenarios", JSONArray(items.values.map { it.toJson() })).toString())
        if (!tmp.renameTo(f)) { f.writeText(tmp.readText()); tmp.delete() }
    }

    companion object {
        const val PER_CELL_CAP = 50
        const val CANARY_SHARE = 0.2
        const val MAX_OUTCOMES = 12
        const val FRESH_MS = 7L * 24 * 3_600_000L
    }
}
