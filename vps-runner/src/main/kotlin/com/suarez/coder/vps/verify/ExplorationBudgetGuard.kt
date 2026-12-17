package com.suarez.coder.vps.verify

import org.json.JSONObject

/**
 * Guards against unproductive exploration loops (e.g. 80-110 consecutive `read_file` / `list_files`
 * calls without a single edit) and redundant re-reads of identical unchanged `(path, startLine, endLine)` ranges.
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
    private var consecutiveExplorationCalls = 0
    private var warnTriggered = false

    /**
     * Evaluates a tool invocation against the exploration budget and duplicate-read guard.
     *
     * - Mutating edit tools ([MUTATING_EDIT_TOOLS]) reset the consecutive exploration counter to 0
     *   and invalidate cached read signatures for the edited path.
     * - Exploration tools ([EXPLORATION_TOOLS]) advance the consecutive exploration counter:
     *   - Identical unchanged `read_file` `(path, startLine, endLine)` calls are short-circuited on the 2nd attempt
     *     when [blockDuplicateReads] is enabled.
     *   - At [warnThreshold] (default 20), a steering warning is returned and flagged for SSE emission.
     *   - At [blockThreshold] (default 40), `read_file` and `list_files` are blocked while targeted `rg_search`
     *     and mutating edit tools remain allowed.
     */
    fun evaluate(
        toolName: String,
        args: JSONObject = JSONObject(),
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

            if (nextCount >= blockThreshold && normTool in BLOCKED_AT_CAP_TOOLS) {
                consecutiveExplorationCalls = nextCount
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

            if (normTool == "read_file" && blockDuplicateReads && signature != null && signature in seenReads) {
                consecutiveExplorationCalls = nextCount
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

    /** Removes a recorded read signature when the underlying `read_file` call returned an error. */
    fun forgetRead(args: JSONObject) {
        val signature = extractReadSignature(args) ?: return
        synchronized(lock) {
            seenReads.remove(signature)
        }
    }

    fun consecutiveCount(): Int = synchronized(lock) { consecutiveExplorationCalls }

    fun trackedReadCount(): Int = synchronized(lock) { seenReads.size }

    fun reset() {
        synchronized(lock) {
            consecutiveExplorationCalls = 0
            warnTriggered = false
            seenReads.clear()
        }
    }

    private fun recordEditLocked(path: String?) {
        consecutiveExplorationCalls = 0
        warnTriggered = false
        val norm = path?.let(::normalizePath).orEmpty()
        if (norm.isBlank()) {
            seenReads.clear()
        } else {
            seenReads.removeAll { it.path == norm }
        }
    }

    companion object {
        const val DEFAULT_WARN_THRESHOLD = 20
        const val DEFAULT_BLOCK_THRESHOLD = 40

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
