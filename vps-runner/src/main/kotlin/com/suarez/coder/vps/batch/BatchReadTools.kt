package com.suarez.coder.vps.batch

import com.suarez.coder.vps.VpsLocalTools
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Batch read-only tools (`batch_read_files`, `batch_grep`). One tool call covers several files or
 * queries, so a worker gathers context in a single LLM turn.
 *
 * Each target runs as an ordinary `read_file` or `rg_search` call through the caller's invoke
 * function. Every target therefore keeps the existing guards (read dedup, loop breaker,
 * ExplorationBudgetGuard), and each file counts against the exploration budget once. Duplicate
 * targets inside one batch are merged before dispatch, so parallel execution cannot double-count them.
 *
 * Output is compact and capped: a per-file line window, a per-query hit cap, and a total character
 * budget split across targets. A target that fails returns its own `ARAÇ HATASI` line and does not
 * affect the other targets.
 */
object BatchReadTools {
    const val READ_FILES = "batch_read_files"
    const val GREP = "batch_grep"
    val NAMES: Set<String> = setOf(READ_FILES, GREP)

    const val MAX_FILES_PER_CALL = 10
    const val MAX_QUERIES_PER_CALL = 8
    const val DEFAULT_LINES_PER_FILE = 120
    const val MAX_LINES_PER_FILE = 300
    const val DEFAULT_HITS_PER_QUERY = 30
    const val MAX_HITS_PER_QUERY = 100

    /** Concurrent targets per batch call. */
    const val MAX_PARALLEL_TARGETS = 4

    /** Total output budget for one batch call, in characters. */
    const val MAX_OUTPUT_CHARS = 32_000
    private const val MIN_CHARS_PER_TARGET = 2_000

    const val ERROR_PREFIX = "ARAÇ HATASI"
    private const val NO_MATCH_PREFIX = "Eşleşme bulunamadı"
    private const val NO_DIR_PREFIX = "Dizin bulunamadı"
    private val NUMBERED_LINE = Regex("^(\\d+): ")

    /** One unit of work. A target with [error] is never invoked; its [error] becomes the output. */
    class Target(
        val label: String,
        val toolName: String,
        val args: JSONObject,
        val error: String? = null,
        /** Last line number a read target may show; null for search targets. */
        val windowEnd: Int? = null,
        /** True when the per-file line cap, not the caller, chose [windowEnd]. */
        val capped: Boolean = false,
    )

    class Plan(
        val toolName: String,
        val targets: List<Target>,
        val notes: List<String>,
        val maxHitsPerQuery: Int,
        /** Set when the whole call is invalid; the caller returns it unchanged. */
        val fatalError: String? = null,
    )

    fun plan(
        toolName: String,
        args: JSONObject,
    ): Plan =
        when (toolName.trim()) {
            READ_FILES -> planRead(args)
            GREP -> planGrep(args)
            else -> fatal(toolName.trim(), "bilinmeyen toplu araç")
        }

    private fun fatal(
        toolName: String,
        message: String,
    ): Plan = Plan(toolName, emptyList(), emptyList(), 0, fatalError = "$ERROR_PREFIX ($toolName): $message")

    private fun planRead(args: JSONObject): Plan {
        val files = args.optJSONArray("files")
        if (files == null || files.length() == 0) {
            return fatal(READ_FILES, "'files' dizisi gerekli (1-$MAX_FILES_PER_CALL öğe)")
        }
        val cap = args.optInt("max_lines_per_file", DEFAULT_LINES_PER_FILE).coerceIn(1, MAX_LINES_PER_FILE)
        val notes = mutableListOf<String>()
        if (files.length() > MAX_FILES_PER_CALL) {
            notes += "En fazla $MAX_FILES_PER_CALL dosya okunur; ${files.length()} istenen dosyanın kalanı atlandı."
        }
        val targets = mutableListOf<Target>()
        val seen = HashSet<String>()
        for (i in 0 until minOf(files.length(), MAX_FILES_PER_CALL)) {
            val item = files.opt(i)
            val (path, start, end) =
                when (item) {
                    is JSONObject -> {
                        Triple(
                            item.optString("path").trim(),
                            item.optInt("start_line", -1).takeIf { it > 0 },
                            item.optInt("end_line", -1).takeIf { it > 0 },
                        )
                    }

                    is String -> {
                        Triple(item.trim(), null, null)
                    }

                    else -> {
                        targets += errorTarget("#${i + 1}", "read_file", "dosya öğesi nesne veya metin olmalı")
                        continue
                    }
                }
            if (path.isBlank()) {
                targets += errorTarget("#${i + 1}", "read_file", "'path' boş olamaz")
                continue
            }
            val from = start ?: 1
            if (end != null && end < from) {
                targets += errorTarget(path, "read_file", "end_line ($end), start_line ($from) değerinden küçük olamaz")
                continue
            }
            val limit = from.toLong() + cap - 1
            val windowEndLong = if (end == null) limit else minOf(end.toLong(), limit)
            val windowEnd = windowEndLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val capped = end == null || end.toLong() > limit
            val key = "$path|$from|$windowEnd"
            if (!seen.add(key)) {
                notes += "Aynı dosya aralığı bu çağrıda zaten var, tekrar okunmadı: $path:$from-$windowEnd."
                continue
            }
            targets +=
                Target(
                    label = "$path:$from-$windowEnd",
                    toolName = "read_file",
                    args =
                        JSONObject()
                            .put("path", path)
                            .put("start_line", from)
                            .put("end_line", windowEnd),
                    windowEnd = windowEnd,
                    capped = capped,
                )
        }
        return Plan(READ_FILES, targets, notes, maxHitsPerQuery = 0)
    }

    private fun planGrep(args: JSONObject): Plan {
        val queries = args.optJSONArray("queries")
        if (queries == null || queries.length() == 0) {
            return fatal(GREP, "'queries' dizisi gerekli (1-$MAX_QUERIES_PER_CALL öğe)")
        }
        val scope = args.optString("path").trim().ifBlank { "." }
        val maxHits = args.optInt("max_hits_per_query", DEFAULT_HITS_PER_QUERY).coerceIn(1, MAX_HITS_PER_QUERY)
        val notes = mutableListOf<String>()
        if (queries.length() > MAX_QUERIES_PER_CALL) {
            notes += "En fazla $MAX_QUERIES_PER_CALL sorgu çalışır; ${queries.length()} istenen sorgunun kalanı atlandı."
        }
        val targets = mutableListOf<Target>()
        val seen = HashSet<String>()
        for (i in 0 until minOf(queries.length(), MAX_QUERIES_PER_CALL)) {
            val item = queries.opt(i)
            val query =
                when (item) {
                    is JSONObject -> item.optString("query").trim()
                    is String -> item.trim()
                    else -> ""
                }
            if (query.isBlank()) {
                targets += errorTarget("#${i + 1}", "rg_search", "sorgu boş olamaz")
                continue
            }
            if (!seen.add(query)) {
                notes += "Aynı sorgu bu çağrıda zaten var, tekrar aranmadı: '$query'."
                continue
            }
            targets +=
                Target(
                    label = "'$query' @ $scope",
                    toolName = "rg_search",
                    args = JSONObject().put("query", query).put("path", scope),
                )
        }
        return Plan(GREP, targets, notes, maxHitsPerQuery = maxHits)
    }

    private fun errorTarget(
        label: String,
        toolName: String,
        message: String,
    ): Target = Target(label = label, toolName = toolName, args = JSONObject(), error = message)

    /** Runs all targets with at most [MAX_PARALLEL_TARGETS] in flight. Output order matches the plan. */
    suspend fun runParallel(
        plan: Plan,
        invoke: suspend (Target) -> String,
    ): String {
        plan.fatalError?.let { return it }
        val permits = Semaphore(MAX_PARALLEL_TARGETS)
        val outputs =
            coroutineScope {
                plan.targets
                    .map { target ->
                        async(Dispatchers.IO) {
                            permits.withPermit { runOne(target, invoke) }
                        }
                    }.awaitAll()
            }
        return compose(plan, outputs)
    }

    /** Same output as [runParallel], one target at a time. Used by swarm sub-workers. */
    fun runSequential(
        plan: Plan,
        invoke: (Target) -> String,
    ): String {
        plan.fatalError?.let { return it }
        val outputs =
            plan.targets.map { target ->
                target.error?.let { "$ERROR_PREFIX (${target.toolName}): $it" }
                    ?: try {
                        invoke(target)
                    } catch (t: Throwable) {
                        errorText(target, t)
                    }
            }
        return compose(plan, outputs)
    }

    private suspend fun runOne(
        target: Target,
        invoke: suspend (Target) -> String,
    ): String {
        target.error?.let { return "$ERROR_PREFIX (${target.toolName}): $it" }
        return try {
            invoke(target)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            errorText(target, t)
        }
    }

    private fun errorText(
        target: Target,
        t: Throwable,
    ): String = "$ERROR_PREFIX (${target.toolName}): ${t.message?.take(300) ?: t.javaClass.simpleName}"

    /** Assembles the compact result: one header line, optional notes, then one section per target. */
    fun compose(
        plan: Plan,
        outputs: List<String>,
    ): String {
        plan.fatalError?.let { return it }
        val total = plan.targets.size
        val failed = outputs.count { it.startsWith(ERROR_PREFIX) }
        val perTarget = maxOf(MIN_CHARS_PER_TARGET, MAX_OUTPUT_CHARS / total.coerceAtLeast(1))
        val sb = StringBuilder()
        sb.append("${plan.toolName}: $total hedef, ${total - failed} tamam, $failed hata")
        plan.notes.forEach { sb.append('\n').append("[NOT] ").append(it) }
        plan.targets.forEachIndexed { index, target ->
            val shaped =
                if (plan.toolName == GREP) {
                    shapeSearch(outputs[index], plan.maxHitsPerQuery)
                } else {
                    shapeRead(target, outputs[index])
                }
            sb.append("\n=== ${target.label} ===\n").append(clip(shaped, perTarget))
        }
        return sb.toString()
    }

    /**
     * Trims a read window to its line bound. [VpsWheelJobRunner] widens reads shorter than 120 lines,
     * so the output can run past the requested end; lines beyond the bound are dropped here.
     */
    internal fun shapeRead(
        target: Target,
        output: String,
    ): String {
        val end = target.windowEnd ?: return output
        if (target.error != null || output.startsWith(ERROR_PREFIX)) return output
        val kept = ArrayList<String>()
        var cut = false
        var sawNumbered = false
        var sawEof = false
        for (line in output.lineSequence()) {
            val number =
                NUMBERED_LINE
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull()
            if (number != null) {
                if (number > end) {
                    cut = true
                    break
                }
                sawNumbered = true
            } else if (line.startsWith("[EOF")) {
                sawEof = true
            }
            kept += line
        }
        if (!sawNumbered) return output
        if (cut || (!sawEof && target.capped)) {
            kept += "[KESİLDİ: satır sınırı $end; devamı için start_line=${end.toLong() + 1}]"
        }
        return kept.joinToString("\n")
    }

    /** Keeps the first [maxHits] matches of one `rg_search` result and reports how many were dropped. */
    internal fun shapeSearch(
        output: String,
        maxHits: Int,
    ): String {
        if (output.startsWith(ERROR_PREFIX) || output.startsWith(NO_MATCH_PREFIX) || output.startsWith(NO_DIR_PREFIX)) {
            return output
        }
        val marker = VpsLocalTools.RG_SEARCH_TRUNCATED_MARKER
        val lines = output.lines()
        val hasMarker = lines.contains(marker)
        val hits = lines.filter { it.isNotBlank() && it != marker }
        if (hits.size <= maxHits && !hasMarker) return output
        val shown = hits.take(maxHits)
        val extra = hits.size - shown.size
        return buildString {
            shown.forEach { appendLine(it) }
            if (extra > 0) appendLine("[+$extra eşleşme daha; sorguyu veya path değerini daralt]")
            if (hasMarker) append(marker)
        }.trimEnd()
    }

    private fun clip(
        body: String,
        maxChars: Int,
    ): String {
        if (body.length <= maxChars) return body
        return body.take(maxChars).substringBeforeLast('\n') + "\n[KESİLDİ: hedef başına $maxChars karakter sınırı]"
    }

    /** Tool definition fragments for the worker tool list. */
    fun readFilesSchemaProperties(): JSONObject =
        JSONObject()
            .put(
                "files",
                JSONObject()
                    .put("type", "array")
                    .put("maxItems", MAX_FILES_PER_CALL)
                    .put(
                        "items",
                        JSONObject()
                            .put("type", "object")
                            .put(
                                "properties",
                                JSONObject()
                                    .put("path", JSONObject().put("type", "string"))
                                    .put("start_line", JSONObject().put("type", "integer"))
                                    .put("end_line", JSONObject().put("type", "integer")),
                            ).put("required", JSONArray(listOf("path"))),
                    ),
            ).put("max_lines_per_file", JSONObject().put("type", "integer"))

    fun grepSchemaProperties(): JSONObject =
        JSONObject()
            .put(
                "queries",
                JSONObject()
                    .put("type", "array")
                    .put("maxItems", MAX_QUERIES_PER_CALL)
                    .put("items", JSONObject().put("type", "string")),
            ).put("path", JSONObject().put("type", "string"))
            .put("max_hits_per_query", JSONObject().put("type", "integer"))
}
