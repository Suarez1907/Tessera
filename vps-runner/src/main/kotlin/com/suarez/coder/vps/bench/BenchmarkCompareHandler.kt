package com.suarez.coder.vps.bench

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale

/**
 * Read-only handler for inspecting and A/B-comparing benchmark JSONL files via [VpsHttpServer].
 *
 * Supports both the canonical [BenchmarkRunRecord] JSONL schema and the `bench/run.py` JSONL schema,
 * enforces strict path containment within [allowedRoots], and delegates metric aggregation to
 * [BenchmarkComparator].
 */
class BenchmarkCompareHandler(
    private val allowedRoots: List<File> = DEFAULT_ALLOWED_ROOTS,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
) {
    data class HttpResult(
        val statusCode: Int,
        val body: JSONObject,
    )

    data class ParseResult(
        val records: List<BenchmarkRunRecord>,
        val skippedLines: Int,
    )

    private class RequestError(
        val statusCode: Int,
        override val message: String,
    ) : RuntimeException(message)

    fun handle(body: JSONObject): HttpResult =
        try {
            val rawCandidate = body.opt("candidatePath")
            if (rawCandidate !is String || rawCandidate.isBlank()) {
                throw RequestError(400, "candidatePath is required")
            }

            val rawBaseline =
                when (val raw = body.opt("baselinePath")) {
                    null, JSONObject.NULL -> null
                    is String -> raw.trim().takeIf { it.isNotEmpty() }
                    else -> throw RequestError(400, "baselinePath must be a string")
                }

            val candidatePath = validatePath(rawCandidate)
            val candidateParsed = parseJsonlFlexible(Files.readString(candidatePath, Charsets.UTF_8))

            if (rawBaseline == null) {
                val summary = BenchmarkComparator.summarize(candidateParsed.records)
                val markdown = formatSummaryMarkdown(summary, candidatePath.fileName.toString())
                HttpResult(
                    statusCode = 200,
                    body =
                        JSONObject()
                            .put("ok", true)
                            .put("mode", "summary")
                            .put("candidatePath", candidatePath.toString())
                            .put("candidateRecords", candidateParsed.records.size)
                            .put("candidateSkippedLines", candidateParsed.skippedLines)
                            .put("candidate", summaryToJson(summary))
                            .put("markdown", markdown),
                )
            } else {
                val baselinePath = validatePath(rawBaseline)
                val baselineParsed = parseJsonlFlexible(Files.readString(baselinePath, Charsets.UTF_8))
                val delta = BenchmarkComparator.computeDelta(baselineParsed.records, candidateParsed.records)
                val markdown = BenchmarkComparator.formatMarkdown(delta)
                HttpResult(
                    statusCode = 200,
                    body =
                        JSONObject()
                            .put("ok", true)
                            .put("mode", "compare")
                            .put("baselinePath", baselinePath.toString())
                            .put("candidatePath", candidatePath.toString())
                            .put("baselineRecords", baselineParsed.records.size)
                            .put("baselineSkippedLines", baselineParsed.skippedLines)
                            .put("candidateRecords", candidateParsed.records.size)
                            .put("candidateSkippedLines", candidateParsed.skippedLines)
                            .put("baseline", summaryToJson(delta.baseline))
                            .put("candidate", summaryToJson(delta.candidate))
                            .put("delta", deltaToJson(delta))
                            .put("markdown", markdown),
                )
            }
        } catch (e: RequestError) {
            HttpResult(e.statusCode, JSONObject().put("ok", false).put("error", e.message))
        }

    /**
     * Validates that [rawPath] is an absolute path resolving (including symlinks) to an existing
     * regular `.jsonl` file inside one of [allowedRoots] and within [maxFileBytes].
     */
    fun validatePath(rawPath: String): Path {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || trimmed.indexOf('\u0000') >= 0) {
            throw RequestError(400, "Invalid benchmark path")
        }
        val parsed =
            runCatching { Paths.get(trimmed) }.getOrElse {
                throw RequestError(400, "Invalid benchmark path")
            }
        if (!parsed.isAbsolute) {
            throw RequestError(400, "Benchmark path must be absolute")
        }

        val normalized = parsed.toAbsolutePath().normalize()
        val lexicalRoots = allowedRoots.map { it.toPath().toAbsolutePath().normalize() }
        val realRoots =
            allowedRoots.mapNotNull { root ->
                val p = root.toPath()
                if (Files.exists(p)) runCatching { p.toRealPath() }.getOrNull() else null
            }

        val lexicallyAllowed =
            lexicalRoots.any { normalized.startsWith(it) } ||
                realRoots.any { normalized.startsWith(it) }
        if (!lexicallyAllowed) {
            throw RequestError(403, "Path is outside allowed benchmark directories")
        }
        if (!normalized.fileName.toString().endsWith(".jsonl")) {
            throw RequestError(400, "Benchmark path must end with .jsonl")
        }
        if (!Files.exists(normalized)) {
            throw RequestError(404, "Benchmark file not found")
        }

        val realPath =
            runCatching { normalized.toRealPath() }.getOrElse {
                throw RequestError(404, "Benchmark file not found")
            }
        if (realRoots.none { realPath.startsWith(it) }) {
            throw RequestError(403, "Path is outside allowed benchmark directories")
        }
        if (!realPath.fileName.toString().endsWith(".jsonl")) {
            throw RequestError(400, "Benchmark path must end with .jsonl")
        }
        if (!Files.isRegularFile(realPath)) {
            throw RequestError(400, "Benchmark path must be a regular file")
        }
        if (Files.size(realPath) > maxFileBytes) {
            throw RequestError(413, "Benchmark file exceeds maximum allowed size")
        }
        return realPath
    }

    companion object {
        val DEFAULT_ALLOWED_ROOTS: List<File> =
            listOf(
                File("/opt/bench-claude"),
                File("/opt/workspaces"),
            )

        const val DEFAULT_MAX_FILE_BYTES: Long = 50L * 1024L * 1024L

        /**
         * Parses newline-delimited JSON accepting both standard [BenchmarkRunRecord] lines and
         * `bench/run.py` JSONL lines. Blank lines are ignored; malformed non-blank lines are skipped
         * and counted in [ParseResult.skippedLines].
         */
        fun parseJsonlFlexible(text: String): ParseResult {
            val records = mutableListOf<BenchmarkRunRecord>()
            var skipped = 0
            for (line in text.lineSequence()) {
                if (line.isBlank()) continue
                val record = parseLine(line)
                if (record != null) {
                    records += record
                } else {
                    skipped += 1
                }
            }
            return ParseResult(records = records, skippedLines = skipped)
        }

        private fun parseLine(line: String): BenchmarkRunRecord? {
            val json = runCatching { JSONObject(line) }.getOrNull() ?: return null
            if (json.has("taskId")) {
                return parseJsonl(line).firstOrNull()
            }
            if (json.has("task") && json.has("passed")) {
                return parseBenchRunPyRecord(json)
            }
            return null
        }

        private fun parseBenchRunPyRecord(json: JSONObject): BenchmarkRunRecord? =
            runCatching {
                val taskId = (json.opt("task") as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val passed = json.opt("passed") as? Boolean ?: return null
                val durationSec = json.optionalFiniteDouble("seconds") ?: 0.0
                val costUsd = json.optionalFiniteDouble("cost_usd") ?: 0.0
                val turns = json.optionalIntegralInt("turns") ?: 0
                val inputTokens = json.optionalFiniteDouble("input_tokens")
                val cachedTokens = json.optionalFiniteDouble("cached_tokens")
                val cacheHitPct =
                    if (inputTokens != null && inputTokens > 0.0 && cachedTokens != null && cachedTokens >= 0.0) {
                        (cachedTokens * 100.0 / inputTokens).coerceIn(0.0, 100.0)
                    } else {
                        0.0
                    }
                val repo = json.optionalNonBlankString("repo") ?: "unknown"
                val modeTag = json.optionalNonBlankString("agent")
                val failureCategory = if (passed) null else extractFailureCategory(json)

                BenchmarkRunRecord(
                    taskId = taskId,
                    repo = repo,
                    passed = passed,
                    durationSec = durationSec,
                    costUsd = costUsd,
                    turns = turns,
                    cacheHitPct = cacheHitPct,
                    failureCategory = failureCategory,
                    modeTag = modeTag,
                )
            }.getOrNull()

        private fun extractFailureCategory(json: JSONObject): String? {
            json.optionalNonBlankString("failureCategory")?.let { return it }
            json.optionalNonBlankString("failure_category")?.let { return it }
            val agentExit = json.opt("agent_exit")
            when (agentExit) {
                is Number -> {
                    val code = agentExit.toInt()
                    return if (code == 0) "verify_failed" else "exit_$code"
                }

                is String -> {
                    val trimmed = agentExit.trim()
                    if (trimmed.isNotEmpty()) {
                        return when (trimmed.lowercase(Locale.ROOT)) {
                            "completed", "done", "0" -> "verify_failed"
                            else -> trimmed
                        }
                    }
                }
            }
            if (json.optionalNonBlankString("error") != null) {
                return "error"
            }
            return null
        }

        private fun JSONObject.optionalNonBlankString(name: String): String? {
            if (!has(name) || isNull(name)) return null
            val value = opt(name) as? String ?: throw IllegalArgumentException("$name must be a string")
            return value.trim().takeIf { it.isNotEmpty() }
        }

        private fun JSONObject.optionalFiniteDouble(name: String): Double? {
            if (!has(name) || isNull(name)) return null
            val value = (opt(name) as? Number)?.toDouble() ?: throw IllegalArgumentException("$name must be numeric")
            require(value.isFinite()) { "$name must be finite" }
            return value
        }

        private fun JSONObject.optionalIntegralInt(name: String): Int? {
            if (!has(name) || isNull(name)) return null
            val value = opt(name) as? Number ?: throw IllegalArgumentException("$name must be an integer")
            val asDouble = value.toDouble()
            require(asDouble.isFinite() && asDouble % 1.0 == 0.0) { "$name must be an integer" }
            return value.toInt()
        }

        fun summaryToJson(summary: BenchmarkSummary): JSONObject {
            val failures = JSONObject()
            summary.failureBreakdown.forEach { (category, count) ->
                failures.put(category, count)
            }
            return JSONObject()
                .put("total", summary.total)
                .put("passed", summary.passed)
                .put("passRatePct", summary.passRatePct)
                .put("medianDurationSec", summary.medianDurationSec)
                .put("p90DurationSec", summary.p90DurationSec)
                .put("avgCostUsd", summary.avgCostUsd)
                .put("avgTurns", summary.avgTurns)
                .put("failureBreakdown", failures)
        }

        fun deltaToJson(delta: BenchmarkDelta): JSONObject =
            JSONObject()
                .put("passRateDeltaPct", delta.passRateDeltaPct)
                .put("medianDurationDeltaSec", delta.medianDurationDeltaSec)
                .put("speedImprovementPct", delta.speedImprovementPct)
                .put("avgCostDeltaUsd", delta.avgCostDeltaUsd)
                .put("avgTurnsDelta", delta.candidate.avgTurns - delta.baseline.avgTurns)
                .put("newlyPassedTasks", JSONArray(delta.newlyPassedTasks))
                .put("regressedTasks", JSONArray(delta.regressedTasks))

        fun formatSummaryMarkdown(
            summary: BenchmarkSummary,
            label: String,
        ): String =
            buildString {
                appendLine("## Benchmark Summary: $label")
                appendLine()
                appendLine("| Metric | Value |")
                appendLine("|---|---:|")
                appendLine("| Tasks passed | ${summary.passed}/${summary.total} |")
                appendLine("| Pass rate | ${String.format(Locale.ROOT, "%.2f%%", summary.passRatePct)} |")
                appendLine("| Median duration | ${String.format(Locale.ROOT, "%.2f s", summary.medianDurationSec)} |")
                appendLine("| P90 duration | ${String.format(Locale.ROOT, "%.2f s", summary.p90DurationSec)} |")
                appendLine("| Average cost | ${String.format(Locale.ROOT, "$%.4f", summary.avgCostUsd)} |")
                appendLine("| Average turns | ${String.format(Locale.ROOT, "%.2f", summary.avgTurns)} |")
                if (summary.failureBreakdown.isNotEmpty()) {
                    appendLine()
                    val breakdown =
                        summary.failureBreakdown.entries.joinToString(", ") { (k, v) -> "`$k`: $v" }
                    append("Failure breakdown: $breakdown")
                }
            }.trimEnd()
    }
}
