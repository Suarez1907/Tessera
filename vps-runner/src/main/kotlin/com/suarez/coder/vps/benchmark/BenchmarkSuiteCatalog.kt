package com.suarez.coder.vps.benchmark

import org.json.JSONArray
import org.json.JSONObject

/** One immutable, deterministic task from the eval-only benchmark catalog. */
data class BenchmarkTask(
    val id: String,
    val repo: String,
    val category: String,
    val difficulty: String,
    val title: String,
    val prompt: String,
    val verifyCommand: String,
    val maxBudgetUsd: Double,
    val expectedMaxDurationSec: Long,
) {
    fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("repo", repo)
            .put("category", category)
            .put("difficulty", difficulty)
            .put("title", title)
            .put("prompt", prompt)
            .put("verifyCommand", verifyCommand)
            .put("maxBudgetUsd", maxBudgetUsd)
            .put("expectedMaxDurationSec", expectedMaxDurationSec)
            .put("evalOnly", true)

    /** A job request that can evaluate the task but can never merge or publish a WIP checkpoint. */
    fun toEvalOnlyRequestJson(): JSONObject =
        JSONObject()
            .put("benchmarkTaskId", id)
            .put("repo", repo)
            .put("prompt", prompt)
            .put("verifyCommand", verifyCommand)
            .put("maxBudgetUsd", maxBudgetUsd)
            .put("expectedMaxDurationSec", expectedMaxDurationSec)
            .put("evalOnly", true)
            .put("allowAutoMerge", false)
            .put("pushWipCheckpoint", false)
}

/** Validated classpath catalog. Construction fails fast with a useful [IllegalArgumentException]. */
class BenchmarkSuiteCatalog(
    val version: String,
    val suiteId: String,
    val tasks: List<BenchmarkTask>,
) {
    init {
        require(version.isNotBlank()) { "Benchmark catalog version is required" }
        require(suiteId.isNotBlank()) { "Benchmark catalog suiteId is required" }
        val ids = HashSet<String>()
        tasks.forEach { task ->
            require(ids.add(task.id)) { "Duplicate benchmark task id: ${task.id}" }
        }
    }

    fun filter(
        repo: String? = null,
        category: String? = null,
        difficulty: String? = null,
        limit: Int? = null,
    ): List<BenchmarkTask> {
        require(limit == null || limit > 0) { "Benchmark limit must be greater than zero" }
        category?.let { require(it in CATEGORIES) { "Unknown benchmark category: $it" } }
        difficulty?.let { require(it in DIFFICULTIES) { "Unknown benchmark difficulty: $it" } }
        val filtered =
            tasks.filter { task ->
                (repo == null || task.repo == repo) &&
                    (category == null || task.category == category) &&
                    (difficulty == null || task.difficulty == difficulty)
            }
        return if (limit == null) filtered else filtered.take(limit)
    }

    fun task(taskId: String): BenchmarkTask =
        tasks.firstOrNull { it.id == taskId }
            ?: throw IllegalArgumentException("Unknown benchmark task id: $taskId")

    fun evalOnlyRequestJson(taskId: String): JSONObject = task(taskId).toEvalOnlyRequestJson()

    fun categoryCounts(tasks: List<BenchmarkTask> = this.tasks): JSONObject {
        val counts = JSONObject()
        tasks.groupingBy { it.category }.eachCount().toSortedMap().forEach { (category, count) ->
            counts.put(category, count)
        }
        return counts
    }

    fun toJson(tasks: List<BenchmarkTask> = this.tasks): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("version", version)
            .put("suiteId", suiteId)
            .put("totalTasks", tasks.size)
            .put("categoryCounts", categoryCounts(tasks))
            .put("tasks", JSONArray(tasks.map(BenchmarkTask::toJson)))

    companion object {
        const val DEFAULT_RESOURCE = "/benchmarks/tessera_taktikx_suite_v1.json"
        val CATEGORIES = setOf("bugfix", "feature", "refactor", "security", "test", "ci_tooling")
        val DIFFICULTIES = setOf("easy", "medium", "hard")

        fun loadDefault(): BenchmarkSuiteCatalog {
            val stream =
                BenchmarkSuiteCatalog::class.java.getResourceAsStream(DEFAULT_RESOURCE)
                    ?: throw IllegalStateException("Benchmark catalog resource not found: $DEFAULT_RESOURCE")
            val json =
                stream.bufferedReader(Charsets.UTF_8).use { reader ->
                    try {
                        JSONObject(reader.readText())
                    } catch (e: Exception) {
                        throw IllegalStateException("Benchmark catalog is not valid JSON", e)
                    }
                }
            return fromJson(json)
        }

        fun fromJson(json: JSONObject): BenchmarkSuiteCatalog {
            try {
                val version = requiredString(json, "version")
                val suiteId = requiredString(json, "suiteId")
                val rawTasks = json.optJSONArray("tasks") ?: throw IllegalArgumentException("Benchmark tasks array is required")
                val tasks = (0 until rawTasks.length()).map { index -> parseTask(rawTasks.getJSONObject(index)) }
                return BenchmarkSuiteCatalog(version, suiteId, tasks)
            } catch (e: IllegalArgumentException) {
                throw e
            } catch (e: Exception) {
                throw IllegalArgumentException("Invalid benchmark catalog: ${e.message}", e)
            }
        }

        private fun parseTask(json: JSONObject): BenchmarkTask {
            val id = requiredString(json, "id")
            val category = requiredString(json, "category")
            val difficulty = requiredString(json, "difficulty")
            require(category in CATEGORIES) { "Invalid category for $id: $category" }
            require(difficulty in DIFFICULTIES) { "Invalid difficulty for $id: $difficulty" }
            val budget = requiredDouble(json, "maxBudgetUsd")
            val duration = requiredLong(json, "expectedMaxDurationSec")
            require(budget.isFinite() && budget > 0.0) { "maxBudgetUsd must be positive for $id" }
            require(duration > 0) { "expectedMaxDurationSec must be positive for $id" }
            return BenchmarkTask(
                id = id,
                repo = requiredString(json, "repo"),
                category = category,
                difficulty = difficulty,
                title = requiredString(json, "title"),
                prompt = requiredString(json, "prompt"),
                verifyCommand = requiredString(json, "verifyCommand"),
                maxBudgetUsd = budget,
                expectedMaxDurationSec = duration,
            )
        }

        private fun requiredString(
            json: JSONObject,
            key: String,
        ): String {
            val value = json.optString(key, "").trim()
            require(value.isNotEmpty()) { "Benchmark required field is missing or blank: $key" }
            return value
        }

        private fun requiredDouble(
            json: JSONObject,
            key: String,
        ): Double {
            require(json.has(key) && !json.isNull(key)) { "Benchmark required field is missing: $key" }
            return json.getDouble(key)
        }

        private fun requiredLong(
            json: JSONObject,
            key: String,
        ): Long {
            require(json.has(key) && !json.isNull(key)) { "Benchmark required field is missing: $key" }
            return json.getLong(key)
        }
    }
}
