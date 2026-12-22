package com.suarez.coder.vps.harness

import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Clean, single-loop ReAct coding harness ("Direct Mode").
 *
 * Designed as an opt-in A/B baseline free of artificial amnesia (`keptVerbatim: 4`),
 * early context compaction, exploration-budget read bans, aggressive shell loop-breakers,
 * and multi-layer orchestration ceremony. Keeps full message history for maximum KV-cache
 * hit rates until the real high-watermark token budget is reached.
 */
internal class MinimalCodingLoop(
    private val worktreeRoot: File,
    private val tools: VpsLocalTools,
    private val readOnly: Boolean = false,
    private val maxTurns: Int = DEFAULT_MAX_TURNS,
    private val maxBudgetUsd: Double = 0.0,
    private val compactTriggerTokens: Long = DEFAULT_COMPACT_TRIGGER_TOKENS,
    private val keepRecentMessages: Int = DEFAULT_KEEP_RECENT_MESSAGES,
    private val enablePromptContractCheck: Boolean = isPromptContractCheckEnabledFromEnv(),
    /** S3: the one-turn critic. Null (no critic binding) means finish is never reviewed. */
    private val finalDiffCritic: FinalDiffCritic.Llm? = null,
    /** S3: the final unified diff, read only when the worker first calls finish. */
    private val diffSnapshot: () -> String = { "" },
) {
    data class ToolCall(
        val id: String,
        val name: String,
        val args: JSONObject,
    )

    data class TurnResponse(
        val text: String,
        val rawMessage: JSONObject,
        val toolCalls: List<ToolCall>,
        val promptTokens: Long = 0L,
        val completionTokens: Long = 0L,
        val cachedTokens: Long = 0L,
        val costUsd: Double = 0.0,
    )

    data class Outcome(
        val summary: String,
        val turns: Int,
        val toolCalls: Int,
        val changedFiles: List<String>,
        val totalCostUsd: Double,
        val stopReason: String,
    )

    suspend fun run(
        prompt: String,
        repoRules: String = "",
        checkpoint: suspend () -> Unit = {},
        emit: (String, JSONObject) -> Unit = { _, _ -> },
        callLlm: suspend (messages: List<JSONObject>, toolDefs: JSONArray) -> TurnResponse,
    ): Outcome {
        val toolDefs = toolDefinitions(readOnly)
        val systemText =
            buildString {
                append(SYSTEM_PROMPT)
                if (repoRules.isNotBlank()) {
                    append("\n\nRepository instructions:\n")
                    append(repoRules.trim().take(8_000))
                }
            }
        val messages =
            mutableListOf(
                JSONObject().put("role", "system").put("content", systemText),
                JSONObject().put("role", "user").put("content", prompt),
            )
        var turns = 0
        var totalToolCalls = 0
        var totalCostUsd = 0.0
        var lastSummary = ""
        var stopReason = "completed"
        var consecutiveEmpty = 0
        var consecutiveToollessText = 0
        val promptContract =
            if (!readOnly && enablePromptContractCheck) PromptContractChecker.extract(prompt) else null
        var hasFileEdits = false
        val passedShellCommandsAfterLastEdit = mutableListOf<String>()
        var lastShellFailed = false
        var lastShellFailureCommand = ""
        var contractNudges = 0
        // S3: the critic runs at most once per job, on the first finish that gets past the contract check.
        var finalDiffCriticRan = false

        while (turns < maxTurns) {
            checkpoint()
            if (maxBudgetUsd > 0.0 && totalCostUsd >= maxBudgetUsd) {
                stopReason = "budget_limit"
                emit(
                    "status",
                    JSONObject()
                        .put("message", "Minimal harness bütçe sınırına ulaştı (${"%.4f".format(totalCostUsd)} / ${"%.4f".format(maxBudgetUsd)} USD)"),
                )
                break
            }

            maybeCompactHistory(messages, emit)
            turns++

            val response =
                try {
                    callLlm(messages.toList(), toolDefs)
                } catch (ioe: IOException) {
                    val msg = ioe.message.orEmpty()
                    val isEmptyErr = msg.contains("boş yanıt", ignoreCase = true) || msg.contains("empty", ignoreCase = true)
                    if (isEmptyErr && consecutiveEmpty < MAX_CONSECUTIVE_EMPTY_RETRIES) {
                        consecutiveEmpty++
                        emit(
                            "llm_retry",
                            JSONObject()
                                .put("turn", turns)
                                .put("attempt", consecutiveEmpty)
                                .put("reason", "minimal_empty_response")
                                .put("message", "Minimal harness boş yanıt aldı ($consecutiveEmpty/$MAX_CONSECUTIVE_EMPTY_RETRIES); devam ediliyor..."),
                        )
                        messages.add(
                            JSONObject()
                                .put("role", "user")
                                .put("content", "Your previous turn returned an empty response. Continue with your next tool call, or summarize your completed changes if all tests pass."),
                        )
                        continue
                    }
                    throw ioe
                }
            if (response.text.isBlank() && response.toolCalls.isEmpty()) {
                totalCostUsd += response.costUsd
                if (consecutiveEmpty < MAX_CONSECUTIVE_EMPTY_RETRIES) {
                    consecutiveEmpty++
                    emit(
                        "llm_retry",
                        JSONObject()
                            .put("turn", turns)
                            .put("attempt", consecutiveEmpty)
                            .put("reason", "minimal_empty_response")
                            .put("message", "Minimal harness boş/reasoning yanıt aldı ($consecutiveEmpty/$MAX_CONSECUTIVE_EMPTY_RETRIES); Continue gönderiliyor..."),
                    )
                    messages.add(response.rawMessage)
                    messages.add(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Continue"),
                    )
                    continue
                }
                stopReason = "empty_response"
                break
            }
            consecutiveEmpty = 0
            totalCostUsd += response.costUsd
            if (response.text.isNotBlank()) {
                lastSummary = response.text
            }

            messages.add(response.rawMessage)

            if (response.toolCalls.isEmpty()) {
                consecutiveToollessText++
                if (consecutiveToollessText <= MAX_TOOLLESS_TEXT_NUDGES) {
                    emit(
                        "llm_retry",
                        JSONObject()
                            .put("turn", turns)
                            .put("attempt", consecutiveToollessText)
                            .put("reason", "minimal_toolless_text_nudge")
                            .put("message", "Minimal harness araçsız metin yanıtı aldı; araç veya finish çağrısı isteniyor..."),
                    )
                    messages.add(
                        JSONObject()
                            .put("role", "user")
                            .put("content", "Call a tool (read_file, edit_file, write_file, rg_search, run_shell) to continue, or call the finish tool with your summary if all changes and tests are complete."),
                    )
                    continue
                }
                stopReason = "completed"
                break
            }
            consecutiveToollessText = 0

            var finishedByTool = false
            for (call in response.toolCalls) {
                if (call.name == "finish") {
                    totalToolCalls++
                    val finishSummary = call.args.optString("summary").trim().ifBlank { response.text.trim() }
                    if (finishSummary.isNotBlank()) {
                        lastSummary = finishSummary
                    }
                    emit(
                        "tool_call",
                        JSONObject()
                            .put("turn", turns)
                            .put("step", totalToolCalls)
                            .put("tool", "finish")
                            .put("argsPreview", finishSummary.take(300))
                            .put("message", "[$turns] finish"),
                    )
                    val contractEval =
                        if (promptContract != null && contractNudges < MAX_CONTRACT_NUDGES) {
                            PromptContractChecker.evaluate(
                                contract = promptContract,
                                worktreeRoot = worktreeRoot,
                                hasFileEdits = hasFileEdits,
                                passedShellCommandsAfterLastEdit = passedShellCommandsAfterLastEdit,
                                lastShellFailed = lastShellFailed,
                                lastShellFailureCommand = lastShellFailureCommand,
                            )
                        } else {
                            null
                        }
                    if (contractEval != null && !contractEval.passed) {
                        contractNudges++
                        val rejectionText =
                            buildString {
                                append("FINISH REJECTED (contract check $contractNudges/$MAX_CONTRACT_NUDGES): ")
                                append("Fix these gaps before calling finish again:\n")
                                contractEval.gaps.forEach { append("- ").append(it).append("\n") }
                            }.trim()
                        emit(
                            "contract_check",
                            JSONObject()
                                .put("turn", turns)
                                .put("nudge", contractNudges)
                                .put("maxNudges", MAX_CONTRACT_NUDGES)
                                .put("gapCount", contractEval.gaps.size)
                                .put("message", rejectionText.take(300)),
                        )
                        emit(
                            "tool_result",
                            JSONObject()
                                .put("turn", turns)
                                .put("step", totalToolCalls)
                                .put("tool", "finish")
                                .put("chars", rejectionText.length)
                                .put("preview", rejectionText.take(400)),
                        )
                        messages.add(
                            JSONObject()
                                .put("role", "tool")
                                .put("tool_call_id", call.id)
                                .put("name", "finish")
                                .put("content", rejectionText),
                        )
                        continue
                    }
                    // Reviewed only while the worker could still act on a nudge; otherwise a done job would end as
                    // max_turns or budget_limit.
                    val canContinue = turns < maxTurns && (maxBudgetUsd <= 0.0 || totalCostUsd < maxBudgetUsd)
                    if (finalDiffCritic != null && !finalDiffCriticRan && canContinue) {
                        finalDiffCriticRan = true
                        val diff = runCatching { diffSnapshot() }.getOrDefault("")
                        val review = FinalDiffCritic.review(prompt, diff, finalDiffCritic)
                        val reply = review.reply
                        if (review.verdict != FinalDiffCritic.Verdict.SKIPPED) {
                            reply?.let { totalCostUsd += it.costUsd }
                            emit(
                                "final_diff_critic",
                                JSONObject()
                                    .put("turn", turns)
                                    .put("role", "critic")
                                    .put("verdict", review.verdict.name)
                                    .put("defectPreview", review.defect.take(300))
                                    .put("costUsd", reply?.costUsd ?: 0.0)
                                    .put("promptTokens", reply?.promptTokens ?: 0L)
                                    .put("completionTokens", reply?.completionTokens ?: 0L)
                                    .put("cachedTokens", reply?.cachedTokens ?: 0L)
                                    .put("message", "Final diff critic · ${review.verdict.name}"),
                            )
                        }
                        val budgetLeft = maxBudgetUsd <= 0.0 || totalCostUsd < maxBudgetUsd
                        if (review.verdict == FinalDiffCritic.Verdict.DEFECT && budgetLeft) {
                            val nudge = FinalDiffCritic.nudgeText(review.defect)
                            emit(
                                "tool_result",
                                JSONObject()
                                    .put("turn", turns)
                                    .put("step", totalToolCalls)
                                    .put("tool", "finish")
                                    .put("chars", nudge.length)
                                    .put("preview", nudge.take(400)),
                            )
                            // Append-only, like the contract nudge: earlier messages stay byte-identical for the KV cache.
                            messages.add(
                                JSONObject()
                                    .put("role", "tool")
                                    .put("tool_call_id", call.id)
                                    .put("name", "finish")
                                    .put("content", nudge),
                            )
                            continue
                        }
                    }
                    emit(
                        "tool_result",
                        JSONObject()
                            .put("turn", turns)
                            .put("step", totalToolCalls)
                            .put("tool", "finish")
                            .put("chars", 13)
                            .put("preview", "OK: Finished."),
                    )
                    messages.add(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", call.id)
                            .put("name", "finish")
                            .put("content", "OK: Finished."),
                    )
                    stopReason = "completed"
                    finishedByTool = true
                    break
                }
                checkpoint()
                totalToolCalls++
                emit(
                    "tool_call",
                    JSONObject()
                        .put("turn", turns)
                        .put("step", totalToolCalls)
                        .put("tool", call.name)
                        .put("argsPreview", call.args.toString().take(300))
                        .put("message", "[$turns] ${call.name}"),
                )
                val output = executeTool(call.name, call.args)
                if ((call.name == "write_file" || call.name == "edit_file") && !output.startsWith("ERROR:")) {
                    hasFileEdits = true
                    passedShellCommandsAfterLastEdit.clear()
                    lastShellFailed = false
                    lastShellFailureCommand = ""
                } else if (call.name == "run_shell") {
                    val shellCmd = call.args.optString("command").trim()
                    if (output.startsWith("exit=0")) {
                        lastShellFailed = false
                        lastShellFailureCommand = ""
                        if (shellCmd.isNotBlank()) {
                            passedShellCommandsAfterLastEdit.add(shellCmd)
                        }
                    } else if (output.startsWith("exit=")) {
                        lastShellFailed = true
                        lastShellFailureCommand = shellCmd
                    }
                }
                emit(
                    "tool_result",
                    JSONObject()
                        .put("turn", turns)
                        .put("step", totalToolCalls)
                        .put("tool", call.name)
                        .put("chars", output.length)
                        .put("preview", output.take(400)),
                )
                messages.add(
                    JSONObject()
                        .put("role", "tool")
                        .put("tool_call_id", call.id)
                        .put("name", call.name)
                        .put("content", output),
                )
            }
            if (finishedByTool) {
                break
            }
        }

        if (turns >= maxTurns && stopReason == "completed") {
            stopReason = "max_turns"
        }

        val changed = runCatching { tools.changedPaths() }.getOrDefault(emptyList())
        return Outcome(
            summary = lastSummary.ifBlank { "Minimal coding loop finished ($stopReason, turns=$turns, toolCalls=$totalToolCalls)." },
            turns = turns,
            toolCalls = totalToolCalls,
            changedFiles = changed,
            totalCostUsd = totalCostUsd,
            stopReason = stopReason,
        )
    }

    internal fun executeTool(
        name: String,
        args: JSONObject,
    ): String {
        if (readOnly && name in WRITE_TOOLS) {
            return "ERROR: Tool '$name' is disabled in read-only mode."
        }
        return runCatching {
            when (name) {
                "read_file" -> executeReadFile(args)
                "edit_file" -> executeEditFile(args)
                "write_file" -> executeWriteFile(args)
                "rg_search" -> executeRgSearch(args)
                "run_shell" -> executeRunShell(args)
                else -> "ERROR: Unknown tool '$name'. Available tools: read_file, edit_file, write_file, rg_search, run_shell."
            }
        }.getOrElse { err ->
            "ERROR ($name): ${err.message ?: err.javaClass.simpleName}"
        }
    }

    private fun resolveInsideWorktree(rawPath: String): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        val root = worktreeRoot.canonicalFile
        val target =
            if (File(trimmed).isAbsolute) {
                File(trimmed).canonicalFile
            } else {
                File(root, trimmed).canonicalFile
            }
        val rootPrefix = root.path + File.separator
        return if (target == root || target.path.startsWith(rootPrefix)) target else null
    }

    private fun executeReadFile(args: JSONObject): String {
        val rawPath = args.optString("path").trim()
        val file = resolveInsideWorktree(rawPath) ?: return "ERROR: Path outside worktree or blank: '$rawPath'"
        if (!file.exists()) return "ERROR: File not found: $rawPath"
        if (file.isDirectory) {
            val entries =
                file.listFiles()
                    ?.sortedBy { it.name }
                    ?.take(200)
                    ?.joinToString("\n") { if (it.isDirectory) "${it.name}/" else it.name }
                    .orEmpty()
            return "DIRECTORY $rawPath:\n$entries"
        }
        val lines = file.readLines()
        if (lines.isEmpty()) return "FILE $rawPath (0 lines, empty)"
        val start = args.optInt("start_line", 1).coerceIn(1, lines.size)
        val requestedEnd =
            if (args.has("end_line") && !args.isNull("end_line")) {
                args.optInt("end_line", start + MAX_READ_LINES - 1)
            } else {
                start + MAX_READ_LINES - 1
            }
        val end = requestedEnd.coerceIn(start, (start + MAX_READ_LINES - 1).coerceAtMost(lines.size))
        val sb = StringBuilder()
        sb.append("FILE ").append(rawPath).append(" (lines ").append(start).append("-").append(end)
            .append(" of ").append(lines.size).append(")\n")
        for (i in start..end) {
            val lineText = "%5d | %s\n".format(i, lines[i - 1])
            if (sb.length + lineText.length > MAX_READ_CHARS) {
                sb.append("... [truncated at ").append(MAX_READ_CHARS).append(" chars; pass start_line=")
                    .append(i).append(" to continue]\n")
                break
            }
            sb.append(lineText)
        }
        if (end < lines.size && !sb.contains("[truncated at")) {
            sb.append("... [").append(lines.size - end).append(" more lines; pass start_line=")
                .append(end + 1).append(" to read further]\n")
        }
        return sb.toString()
    }

    private fun executeEditFile(args: JSONObject): String {
        val rawPath = args.optString("path").trim()
        val file = resolveInsideWorktree(rawPath) ?: return "ERROR: Path outside worktree or blank: '$rawPath'"
        if (!file.exists() || file.isDirectory) return "ERROR: File not found: $rawPath"
        val oldString = args.optString("old_string", "")
        val newString = args.optString("new_string", "")
        if (oldString.isEmpty()) return "ERROR: old_string must not be empty. Use write_file to create or replace an entire file."
        val content = file.readText()
        val occurrences = countOccurrences(content, oldString)
        if (occurrences == 0) {
            return "ERROR: old_string not found in $rawPath. Read the exact lines with read_file and match indentation/whitespace verbatim."
        }
        if (occurrences > 1) {
            return "ERROR: old_string matched $occurrences locations in $rawPath. Include more surrounding context lines so old_string is unique."
        }
        val updated = content.replaceFirst(oldString, newString)
        file.writeText(updated)
        return "OK: Edited $rawPath (${oldString.lines().size} lines -> ${newString.lines().size} lines)."
    }

    private fun executeWriteFile(args: JSONObject): String {
        val rawPath = args.optString("path").trim()
        val file = resolveInsideWorktree(rawPath) ?: return "ERROR: Path outside worktree or blank: '$rawPath'"
        val content = args.optString("content", "")
        file.parentFile?.mkdirs()
        val existed = file.exists()
        file.writeText(content)
        val lineCount = if (content.isEmpty()) 0 else content.lines().size
        return "OK: ${if (existed) "Updated" else "Created"} $rawPath ($lineCount lines, ${content.length} chars)."
    }

    private fun executeRgSearch(args: JSONObject): String {
        val pattern = args.optString("pattern").trim()
        if (pattern.isEmpty()) return "ERROR: pattern must not be empty."
        val rawPath = args.optString("path").trim()
        val target =
            if (rawPath.isBlank()) {
                worktreeRoot.canonicalFile
            } else {
                resolveInsideWorktree(rawPath) ?: return "ERROR: Path outside worktree: '$rawPath'"
            }
        val glob = args.optString("glob").trim()
        val cmd = mutableListOf("rg", "--line-number", "--no-heading", "--color=never", "--max-count", "80")
        if (glob.isNotEmpty()) {
            cmd.add("--glob")
            cmd.add(glob)
        }
        cmd.add("--")
        cmd.add(pattern)
        cmd.add(target.relativeTo(worktreeRoot.canonicalFile).path.ifBlank { "." })
        val res = tools.runCommand(cmd)
        val out = res.output.trim()
        return when {
            res.exitCode == 1 && out.isEmpty() -> "NO MATCHES for '$pattern'."
            res.exitCode > 1 -> "ERROR (rg exit=${res.exitCode}): ${out.take(2_000)}"
            out.length > MAX_SEARCH_CHARS -> out.take(MAX_SEARCH_CHARS) + "\n... [truncated; narrow path or glob]"
            else -> out
        }
    }

    private fun executeRunShell(args: JSONObject): String {
        val command = args.optString("command").trim()
        if (command.isEmpty()) return "ERROR: command must not be empty."
        val timeoutSec = args.optInt("timeout_sec", DEFAULT_SHELL_TIMEOUT_SEC).coerceIn(5, MAX_SHELL_TIMEOUT_SEC)
        VpsLocalTools.shellWorktreeBlockReason(command, worktreeRoot)?.let { reason ->
            return "exit=126\nBLOCKED: $reason"
        }
        val started = System.nanoTime()
        val raw = tools.runRawShell(command, timeoutSec)
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0L)
        val cleaned = capShellOutputPreservingTail(raw.output)
        return "exit=${raw.exitCode} duration_ms=$elapsedMs\n$cleaned"
    }

    internal fun maybeCompactHistory(
        messages: MutableList<JSONObject>,
        emit: (String, JSONObject) -> Unit = { _, _ -> },
    ): Boolean {
        val estimatedTokens = estimateMessageTokens(messages)
        if (estimatedTokens < compactTriggerTokens) return false
        val cutoff = (messages.size - keepRecentMessages).coerceAtLeast(2)
        if (cutoff <= 2) return false
        var compactedCount = 0
        var savedChars = 0
        for (i in 2 until cutoff) {
            val msg = messages[i]
            if (msg.optString("role") == "tool") {
                val content = msg.optString("content")
                if (content.length > COMPACTED_TOOL_KEEP_CHARS) {
                    val toolName = msg.optString("name", "tool")
                    val stub =
                        "[compacted $toolName output (${content.length} chars) — re-read if needed]\n" +
                            content.take(COMPACTED_TOOL_KEEP_CHARS)
                    savedChars += (content.length - stub.length).coerceAtLeast(0)
                    messages[i] = JSONObject(msg.toString()).put("content", stub)
                    compactedCount++
                }
            }
        }
        if (compactedCount > 0) {
            emit(
                "context_compacted",
                JSONObject()
                    .put("harness", "minimal")
                    .put("estimatedTokensBefore", estimatedTokens)
                    .put("compactedToolMessages", compactedCount)
                    .put("savedChars", savedChars)
                    .put("keptRecentMessages", keepRecentMessages)
                    .put("message", "Minimal context compaction: $compactedCount eski araç çıktısı özetlendi ($savedChars karakter tasarruf)"),
            )
        }
        return compactedCount > 0
    }

    companion object {
        const val ENV_FLAG = "TESSERA_MINIMAL_HARNESS"
        const val ENV_MODE = "TESSERA_HARNESS_MODE"
        const val DEFAULT_MAX_TURNS = 120
        const val MAX_CONSECUTIVE_EMPTY_RETRIES = 6
        internal const val MAX_CONTRACT_NUDGES = 2

        internal fun isPromptContractCheckEnabledFromEnv(): Boolean =
            System.getenv("TESSERA_MINIMAL_CONTRACT_CHECK")?.trim()?.lowercase() != "false"
        const val MAX_TOOLLESS_TEXT_NUDGES = 1
        const val DEFAULT_COMPACT_TRIGGER_TOKENS = 120_000L
        const val DEFAULT_KEEP_RECENT_MESSAGES = 24
        private const val COMPACTED_TOOL_KEEP_CHARS = 400
        private const val MAX_READ_LINES = 500
        private const val MAX_READ_CHARS = 28_000
        private const val MAX_SEARCH_CHARS = 12_000
        private const val SHELL_HEAD_CHARS = 2_000
        private const val SHELL_TAIL_CHARS = 14_000
        private const val DEFAULT_SHELL_TIMEOUT_SEC = 300
        private const val MAX_SHELL_TIMEOUT_SEC = 900

        private val WRITE_TOOLS = setOf("edit_file", "write_file", "run_shell")

        const val SYSTEM_PROMPT = """You are a focused, pragmatic senior software engineer working inside a local git worktree.

Workflow:
1. Understand the task carefully and inspect the relevant files with `rg_search` and `read_file`.
2. Make clean, minimal, well-structured edits with `edit_file` (or `write_file` for new files).
3. Verify your changes with `run_shell`. Run the narrowest relevant test task first (e.g. `./gradlew :core:test` or `./gradlew :vps-runner:test` rather than running unrelated Android modules unless `:app` changed), and read the full failure output if anything fails.
4. Keep iterating until compilation and tests are green and all requirements in the prompt are met.
5. When done and verified, call the `finish` tool with a concise summary of the changes and verification results. Do not stop with plain text alone."""

        fun isEnabled(
            spec: VpsJobSpec,
            envProvider: (String) -> String? = System::getenv,
        ): Boolean {
            if (spec.harness.trim().equals("minimal", ignoreCase = true)) return true
            if (spec.harness.trim().equals("wheel", ignoreCase = true)) return false
            val overrides = HarnessFlagOverrides(spec.harnessFlags)
            if (overrides.isEnabled(ENV_FLAG, envProvider, defaultValue = false)) return true
            if (overrides.isEnabled("minimal", envProvider, defaultValue = false)) return true
            return envProvider(ENV_MODE)?.trim().equals("minimal", ignoreCase = true)
        }

        fun estimateMessageTokens(messages: List<JSONObject>): Long {
            var chars = 0L
            for (m in messages) {
                chars += m.optString("content").length
                m.optJSONArray("tool_calls")?.let { chars += it.toString().length }
            }
            return (chars / 4L).coerceAtLeast(1L)
        }

        internal fun capShellOutputPreservingTail(output: String): String {
            val maxTotal = SHELL_HEAD_CHARS + SHELL_TAIL_CHARS
            if (output.length <= maxTotal) return output
            val omitted = output.length - maxTotal
            return output.take(SHELL_HEAD_CHARS) +
                "\n... [$omitted chars omitted; showing final $SHELL_TAIL_CHARS chars] ...\n" +
                output.takeLast(SHELL_TAIL_CHARS)
        }

        private fun countOccurrences(
            haystack: String,
            needle: String,
        ): Int {
            var count = 0
            var idx = 0
            while (true) {
                val found = haystack.indexOf(needle, idx)
                if (found < 0) break
                count++
                idx = found + needle.length
            }
            return count
        }

        fun toolDefinitions(readOnly: Boolean = false): JSONArray {
            val tools = JSONArray()
            tools.put(
                functionTool(
                    name = "read_file",
                    description = "Read a file (with 1-based line numbers) or list a directory inside the worktree.",
                    properties =
                        JSONObject()
                            .put("path", JSONObject().put("type", "string").put("description", "Relative path inside the worktree"))
                            .put("start_line", JSONObject().put("type", "integer").put("description", "1-based start line (default 1)"))
                            .put("end_line", JSONObject().put("type", "integer").put("description", "1-based inclusive end line (max 500 lines per call)")),
                    required = listOf("path"),
                ),
            )
            tools.put(
                functionTool(
                    name = "rg_search",
                    description = "Search repository files using ripgrep (regex supported). Returns matching file:line:text lines.",
                    properties =
                        JSONObject()
                            .put("pattern", JSONObject().put("type", "string").put("description", "Regex or literal search pattern"))
                            .put("path", JSONObject().put("type", "string").put("description", "Optional subdirectory or file path"))
                            .put("glob", JSONObject().put("type", "string").put("description", "Optional file glob filter, e.g. '*.kt'")),
                    required = listOf("pattern"),
                ),
            )
            if (!readOnly) {
                tools.put(
                    functionTool(
                        name = "edit_file",
                        description = "Replace an exact unique string in an existing file. Include enough surrounding lines so old_string matches exactly once.",
                        properties =
                            JSONObject()
                                .put("path", JSONObject().put("type", "string").put("description", "Relative path to the file"))
                                .put("old_string", JSONObject().put("type", "string").put("description", "Exact text to replace (must occur once)"))
                                .put("new_string", JSONObject().put("type", "string").put("description", "Replacement text")),
                        required = listOf("path", "old_string", "new_string"),
                    ),
                )
                tools.put(
                    functionTool(
                        name = "write_file",
                        description = "Create a new file or completely overwrite an existing file inside the worktree.",
                        properties =
                            JSONObject()
                                .put("path", JSONObject().put("type", "string").put("description", "Relative path to the file"))
                                .put("content", JSONObject().put("type", "string").put("description", "Full file contents")),
                        required = listOf("path", "content"),
                    ),
                )
                tools.put(
                    functionTool(
                        name = "run_shell",
                        description = "Run a shell command in the worktree root (e.g. ./gradlew :core:test, git diff, git status). Full error tail is preserved.",
                        properties =
                            JSONObject()
                                .put("command", JSONObject().put("type", "string").put("description", "Shell command to execute"))
                                .put("timeout_sec", JSONObject().put("type", "integer").put("description", "Timeout in seconds (default 300, max 900)")),
                        required = listOf("command"),
                    ),
                )
            }
            tools.put(
                functionTool(
                    name = "finish",
                    description = "Call this tool ONLY when all requested changes are complete and all relevant tests pass.",
                    properties =
                        JSONObject()
                            .put("summary", JSONObject().put("type", "string").put("description", "Concise summary of the changes and verification results")),
                    required = listOf("summary"),
                ),
            )
            return tools
        }

        private fun functionTool(
            name: String,
            description: String,
            properties: JSONObject,
            required: List<String>,
        ): JSONObject =
            JSONObject()
                .put("type", "function")
                .put(
                    "function",
                    JSONObject()
                        .put("name", name)
                        .put("description", description)
                        .put(
                            "parameters",
                            JSONObject()
                                .put("type", "object")
                                .put("properties", properties)
                                .put("required", JSONArray(required)),
                        ),
                )
    }
}
