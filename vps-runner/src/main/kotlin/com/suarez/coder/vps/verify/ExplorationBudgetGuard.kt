package com.suarez.coder.vps.verify

import com.suarez.coder.policy.HarnessThresholds
import org.json.JSONObject

/**
 * Guards against unproductive exploration loops (e.g. 80-110 consecutive `read_file` / `list_files`
 * calls without a single edit) and redundant re-reads of line ranges already covered by earlier unedited reads.
 *
 * Thread-safe: parallel read-only tool batches in `VpsWheelJobRunner` may invoke [evaluate] concurrently.
 */
class ExplorationBudgetGuard(
    private val warnThreshold: Int = DEFAULT_WARN_THRESHOLD,
    private val blockThreshold: Int = DEFAULT_BLOCK_THRESHOLD,
    private val blockDuplicateReads: Boolean = true,
) {
    init {
        require(warnThreshold >= 1) { "warnThreshold must be >= 1" }
        require(blockThreshold >= warnThreshold) { "blockThreshold ($blockThreshold) must be >= warnThreshold ($warnThreshold)" }
    }

    /** A requested `read_file` range. Missing bounds mean line 1 or end of file, as in `readFile`. */
    data class ReadSignature(
        val path: String,
        val startLine: Int?,
        val endLine: Int?,
    ) {
        fun format(): String =
            when {
                startLine != null && endLine != null -> "$path:$startLine-$endLine"
                startLine != null -> "$path:$startLine-EOF"
                endLine != null -> "$path:1-$endLine"
                else -> path
            }

        /** First requested line, inclusive. */
        internal fun firstLine(): Int = startLine ?: 1

        /** Last requested line, inclusive. Open-ended ranges end at [Int.MAX_VALUE]. */
        internal fun lastLine(): Int = endLine?.coerceAtLeast(firstLine()) ?: Int.MAX_VALUE
    }

    enum class Action(
        val wireName: String,
    ) {
        ALLOW("allow"),
        WARN_THRESHOLD("warn"),
        BLOCKED_DUPLICATE_READ("blocked_duplicate_read"),
        BLOCKED_BUDGET_EXHAUSTED("blocked_budget_exhausted"),
        EDIT_RESET("edit_reset"),
    }

    data class Decision(
        val allowed: Boolean,
        val action: Action,
        val consecutiveExplorationCalls: Int,
        val warnThreshold: Int,
        val blockThreshold: Int,
        val duplicateRead: Boolean = false,
        val normalizedPath: String = "",
        val warning: String? = null,
        val directive: String? = null,
        val shouldEmitSse: Boolean = false,
    ) {
        fun toSsePayload(tool: String): JSONObject {
            val msg =
                directive?.takeIf { it.isNotBlank() }
                    ?: warning?.takeIf { it.isNotBlank() }
                    ?: "ExplorationBudgetGuard · ${action.wireName} ($tool, adım=$consecutiveExplorationCalls)"
            return JSONObject()
                .put("tool", tool)
                .put("action", action.wireName)
                .put("allowed", allowed)
                .put("duplicateRead", duplicateRead)
                .put("consecutiveExplorationCalls", consecutiveExplorationCalls)
                .put("warnThreshold", warnThreshold)
                .put("blockThreshold", blockThreshold)
                .put("path", normalizedPath)
                .put("message", msg)
        }
    }

    private val lock = Any()
    private val seenReads = HashSet<ReadSignature>()

    /** Files this job has written. Reading one back is checking its own work, not exploration. */
    private val editedPaths = HashSet<String>()
    private var consecutiveExplorationCalls = 0
    private var warnTriggered = false

    /**
     * Evaluates a tool invocation against the exploration budget and duplicate-read guard.
     *
     * - Mutating edit tools ([MUTATING_EDIT_TOOLS]) reset the consecutive exploration counter to 0
     *   and invalidate cached read signatures for the edited path.
     * - Exploration tools ([EXPLORATION_TOOLS]) advance the consecutive exploration counter:
     *   - A `read_file` whose line range was already fully read from the same file without an intervening edit
     *     returns [Action.BLOCKED_DUPLICATE_READ] when [blockDuplicateReads] is enabled. A new, shifted or partly
     *     uncovered range is allowed. Failed reads are forgotten through [forgetRead].
     *   - At [warnThreshold] (default 20), a steering warning is returned and flagged for SSE emission.
     *   - At [blockThreshold] (default 40), `read_file` and `list_files` are blocked while targeted `rg_search`
     *     and mutating edit tools remain allowed.
     *   - Blocked calls ([Action.BLOCKED_DUPLICATE_READ], [Action.BLOCKED_BUDGET_EXHAUSTED]) do not advance the counter.
     *   - [targetedReadExempt] lets a `read_file` through the duplicate and budget blocks when the edit guard
     *     rejected an edit on that exact path and needs the read to unblock it. The exempt read does not advance the counter.
     */
    fun evaluate(
        toolName: String,
        args: JSONObject = JSONObject(),
        targetedReadExempt: Boolean = false,
    ): Decision {
        val normTool = toolName.trim()
        synchronized(lock) {
            if (normTool in MUTATING_EDIT_TOOLS) {
                val path = args.optString("path").takeIf { it.isNotBlank() }
                recordEditLocked(path)
                return Decision(
                    allowed = true,
                    action = Action.EDIT_RESET,
                    consecutiveExplorationCalls = 0,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    normalizedPath = path?.let(::normalizePath).orEmpty(),
                )
            }
            if (normTool !in EXPLORATION_TOOLS) {
                return Decision(
                    allowed = true,
                    action = Action.ALLOW,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                )
            }

            val signature = if (normTool == "read_file") extractReadSignature(args) else null
            val normPath = signature?.path ?: normalizePath(args.optString("path"))
            val nextCount = consecutiveExplorationCalls + 1

            if (targetedReadExempt && normTool == "read_file" && signature != null) {
                seenReads += signature
                return Decision(
                    allowed = true,
                    action = Action.ALLOW,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    normalizedPath = normPath,
                )
            }

            // Reading a file this job already edited is verification of its own work. It neither counts toward the
            // budget nor gets blocked by it: after context compaction the worker can no longer see what it wrote,
            // and blocking that read sent Ergo pilot workers into shell `sed` loops that ended in a hard stop.
            if (normTool == "read_file" && signature != null && signature.path in editedPaths &&
                !(blockDuplicateReads && isCovered(signature))
            ) {
                seenReads += signature
                return Decision(
                    allowed = true,
                    action = Action.ALLOW,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    normalizedPath = normPath,
                )
            }

            if (nextCount >= blockThreshold && normTool in BLOCKED_AT_CAP_TOOLS) {
                return Decision(
                    allowed = false,
                    action = Action.BLOCKED_BUDGET_EXHAUSTED,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    normalizedPath = normPath,
                    directive =
                        "Art arda $consecutiveExplorationCalls keşif adımı düzenleme yapmadan geçti; $normTool engellendi. " +
                            "Hedefli rg_search kullan veya hemen ilk somut dosya düzenlemeni (patch_file/write_file) yap.",
                    shouldEmitSse = true,
                )
            }

            if (normTool == "read_file" && blockDuplicateReads && signature != null && isCovered(signature)) {
                return Decision(
                    allowed = false,
                    action = Action.BLOCKED_DUPLICATE_READ,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    duplicateRead = true,
                    normalizedPath = normPath,
                    directive =
                        "Bu dosya aralığını (${signature.format()}) düzenleme yapmadan zaten okudun; " +
                            "tekrar okuma, elindeki bilgilerle planını netleştir ve düzenlemeye geç.",
                    shouldEmitSse = true,
                )
            }

            consecutiveExplorationCalls = nextCount
            if (signature != null) {
                seenReads += signature
            }

            if (consecutiveExplorationCalls >= warnThreshold && !warnTriggered) {
                warnTriggered = true
                return Decision(
                    allowed = true,
                    action = Action.WARN_THRESHOLD,
                    consecutiveExplorationCalls = consecutiveExplorationCalls,
                    warnThreshold = warnThreshold,
                    blockThreshold = blockThreshold,
                    normalizedPath = normPath,
                    warning =
                        "Art arda $consecutiveExplorationCalls keşif adımı düzenleme yapmadan geçti; " +
                            "elindeki bilgilerle hemen planını netleştir ve düzenlemeye başla",
                    shouldEmitSse = true,
                )
            }

            return Decision(
                allowed = true,
                action = Action.ALLOW,
                consecutiveExplorationCalls = consecutiveExplorationCalls,
                warnThreshold = warnThreshold,
                blockThreshold = blockThreshold,
                normalizedPath = normPath,
            )
        }
    }

    /**
     * Records a successful file mutation: resets the consecutive exploration counter to 0, re-arms the
     * warning threshold, and invalidates cached read signatures for [path] (or all paths when [path] is blank).
     */
    fun recordEdit(path: String? = null) {
        synchronized(lock) {
            recordEditLocked(path)
        }
    }

    /**
     * Narrows the read signature that [evaluate] recorded for [args] to the lines actually delivered.
     * Call it after `tool_output_budget` truncates a `read_file` result. [evaluate] records an open-ended
     * read as covering line 1 to end of file, but the model only sees the head. [deliveredLastLine] is the
     * last line the model received, or null when unknown. The read is then forgotten, so a later read of
     * the same range is allowed rather than wrongly blocked. A signature that was never recorded is left alone.
     */
    fun narrowRead(
        args: JSONObject,
        deliveredLastLine: Int?,
    ) {
        val signature = extractReadSignature(args) ?: return
        synchronized(lock) {
            if (!seenReads.remove(signature)) return
            if (deliveredLastLine == null || deliveredLastLine < signature.firstLine()) return
            seenReads += ReadSignature(signature.path, signature.firstLine(), deliveredLastLine)
        }
    }

    /** Removes a recorded read signature when the underlying `read_file` call returned an error. */
    fun forgetRead(args: JSONObject) {
        val signature = extractReadSignature(args) ?: return
        synchronized(lock) {
            seenReads.remove(signature)
        }
    }

    /**
     * Clears recorded read signatures after context/tool-result compaction removes earlier file contents
     * from the prompt, so the worker is never blocked from re-reading a range it can no longer see.
     */
    fun clearReadHistory() {
        synchronized(lock) {
            seenReads.clear()
        }
    }

    /**
     * Records a Gradle build or test run. Running the checks is progress, not exploration, so the consecutive
     * exploration counter starts over and the warning re-arms. Read history is kept: a run changes no file.
     */
    fun recordVerification() {
        synchronized(lock) {
            consecutiveExplorationCalls = 0
            warnTriggered = false
        }
    }

    fun consecutiveCount(): Int = synchronized(lock) { consecutiveExplorationCalls }

    fun trackedReadCount(): Int = synchronized(lock) { seenReads.size }

    fun reset() {
        synchronized(lock) {
            consecutiveExplorationCalls = 0
            warnTriggered = false
            seenReads.clear()
            editedPaths.clear()
        }
    }

    /**
     * True when every line of [signature] was already requested from the same file since the last edit to it.
     * Several earlier reads can cover the range together. A new, shifted or partly uncovered range is not covered.
     */
    private fun isCovered(signature: ReadSignature): Boolean {
        val priorRanges =
            seenReads
                .asSequence()
                .filter { it.path == signature.path }
                .map { it.firstLine() to it.lastLine() }
                .sortedBy { it.first }
                .toList()
        // `next` is the first line of the requested range not yet known to be covered.
        var next = signature.firstLine()
        for ((from, to) in priorRanges) {
            if (from > next) return false
            if (to >= next) {
                if (to >= signature.lastLine()) return true
                next = to + 1
            }
        }
        return false
    }

    private fun recordEditLocked(path: String?) {
        consecutiveExplorationCalls = 0
        warnTriggered = false
        val norm = path?.let(::normalizePath).orEmpty()
        if (norm.isNotBlank()) editedPaths += norm
        if (norm.isBlank()) {
            seenReads.clear()
        } else {
            seenReads.removeAll { it.path == norm }
        }
    }

    companion object {
        val DEFAULT_WARN_THRESHOLD = HarnessThresholds.DEFAULT.explorationWarnSteps
        val DEFAULT_BLOCK_THRESHOLD = HarnessThresholds.DEFAULT.explorationBlockSteps

        val EXPLORATION_TOOLS: Set<String> =
            setOf("read_file", "list_files", "rg_search", "find_files", "glob")

        val BLOCKED_AT_CAP_TOOLS: Set<String> =
            setOf("read_file", "list_files")

        val MUTATING_EDIT_TOOLS: Set<String> =
            setOf("write_file", "edit_file", "patch_file", "replace_in_file", "apply_patch", "delete_file")

        fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

        fun extractReadSignature(args: JSONObject): ReadSignature? {
            val normPath = normalizePath(args.optString("path"))
            if (normPath.isBlank()) return null
            val start = args.optInt("start_line", args.optInt("startLine", -1)).takeIf { it > 0 }
            val end = args.optInt("end_line", args.optInt("endLine", -1)).takeIf { it > 0 }
            return ReadSignature(normPath, start, end)
        }
    }
}
