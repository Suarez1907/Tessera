package com.suarez.coder.evolution

import com.suarez.coder.llm.ChatMessage
import java.util.UUID

/**
 * Turns the messages of one finished run into a [SessionTrace]. Pure: reads only what the run already produced
 * (usage records, notices, tool results, route info), so recording costs nothing.
 */
object SessionTraceRecorder {
    private val CORRECTION = Regex(
        "(?i)\\b(hayır|yanlış|olmadı|olmamış|çalışmıyor|bozuldu|bozdun|geri al|revert|hala|hâlâ|tekrar dene|düzelmedi|wrong|broken|doesn'?t work|undo)\\b",
    )

    /** A follow-up message that says the previous result was wrong. */
    fun isCorrection(text: String) = CORRECTION.containsMatchIn(text)

    /**
     * Returns null for evolution runs (they are never evaluated, so they can never start another evolution)
     * and for runs without any coding/tool step.
     */
    fun record(
        run: List<ChatMessage>,
        request: String,
        sessionId: String,
        repo: String,
        isEvolutionSession: Boolean,
        costOf: (ChatMessage.UsageRecord) -> Double,
        now: Long = System.currentTimeMillis(),
        oscillationEscalations: Int = 0,
    ): SessionTrace? {
        val usage = run.filterIsInstance<ChatMessage.UsageRecord>()
        val tools = run.filterIsInstance<ChatMessage.ToolResult>()
        val workRoles = setOf("agent", "editor", "escalation", "architect", "planner", "reviewer")
        val hadWork = tools.isNotEmpty() || usage.any { it.role in workRoles }
        if (!EvolutionGuard.mayRecord(isEvolutionSession, hadWork)) return null

        val notices = run.filterIsInstance<ChatMessage.Notice>()
        val calls = usage.filter { it.role != "cache" && it.role != "decision" }
        val input = calls.sumOf { it.usage.input }
        val cache = if (input > 0) (calls.sumOf { it.usage.cached } * 100 / input).toInt() else null

        val editorProblems = notices.filter { it.isError && it.text.startsWith("✏️") }
        val patchErrors = tools.filter { it.isError && it.name in setOf("github_apply_diff", "github_write_files") }
        val ci = tools.filter { it.name == "ci_wait" }
        val ciFailed = ci.filter { it.content.contains("\nHatalar (") }
        fun marker(label: String) = notices.sumOf { n ->
            Regex("${Regex.escape(label)}:\\s*(\\d+)").find(n.text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }
        val fin = finOps(run)
        val routes = run.filterIsInstance<ChatMessage.RouteInfo>()
        val stopped = notices.any { n ->
            com.suarez.coder.llm.NoticeCode.of(n) in setOf(
                com.suarez.coder.llm.NoticeCode.STOPPED,
                com.suarez.coder.llm.NoticeCode.BUDGET_STOP,
                com.suarez.coder.llm.NoticeCode.ERROR,
                com.suarez.coder.llm.NoticeCode.HARD_STOP,
                com.suarez.coder.llm.NoticeCode.WATCHDOG_L3,
            )
        } ||
            run.any { it is ChatMessage.Assistant && (it.text.startsWith("⚠️") || it.text.startsWith("⏸")) }

        return SessionTrace(
            id = UUID.randomUUID().toString().take(10),
            sessionId = sessionId,
            repo = repo,
            at = now,
            request = request.take(600),
            modelsUsed = calls.map { it.model }.distinct(),
            turnCount = run.count { it is ChatMessage.Assistant },
            cacheHitPercent = cache,
            totalCostUsd = usage.sumOf(costOf),
            diffErrorCount = editorProblems.size + patchErrors.size,
            diffErrorSamples = (editorProblems.map { it.text } + patchErrors.map { it.content.lines().first() }).map { it.take(200) }.take(5),
            ciFailureCount = ciFailed.size,
            ciSignatures = ciFailed.map { signature(it.content) }.take(3),
            escalations = notices.filter { it.text.startsWith("⤴️") }.map { it.text.take(160) },
            routing = routes.lastOrNull()?.let { "${it.route}: ${it.text.take(160)}" },
            upgradedToArchitect = routes.any { it.text.contains("yükseltildi") || it.text.contains("geçersiz kıldı") },
            stopped = stopped,
            ciRuns = ci.size,
            steps = ProcedureMiner.steps(run),
            preflightBlocksCount = marker("ön kontrol"),
            searchReplaceTier2Count = marker("SEARCH kademe 2"),
            searchReplaceTier3Count = marker("SEARCH kademe 3"),
            oscillationEscalationsCount = oscillationEscalations,
            prePushGateWarningsCount = marker("push öncesi"),
            failureWindows = FailureWindows.from(run, request, routes.any { it.text.contains("yükseltildi") || it.text.contains("geçersiz kıldı") }),
            turn0PackUsed = fin.turn0,
            turn0CharsPacked = fin.turn0Chars,
            firstTurnEditSuccess = fin.firstEdit,
            watchdogCuts = fin.cuts,
            estimatedSavedOutputTokens = fin.savedTokens,
            watchdogSavedUsd = fin.watchUsd,
            codeModFilesTouched = fin.codeFiles,
            codeModSavedTokens = fin.codeTokens,
            flexSavedUsd = usage.filter { it.label == "flex" }.sumOf(costOf),
        )
    }

    private data class Fin(
        val turn0: Boolean,
        val turn0Chars: Int,
        val firstEdit: Boolean,
        val cuts: Int,
        val savedTokens: Long,
        val watchUsd: Double,
        val codeFiles: Int,
        val codeTokens: Long,
    )

    private fun finOps(run: List<ChatMessage>): Fin {
        val block = run.filterIsInstance<ChatMessage.ContextBlock>().firstOrNull {
            it.label.contains("TURN-0") || it.text.contains("[TURN-0 BAĞLAM PAKETİ]")
        }
        val inUser = run.filterIsInstance<ChatMessage.User>().any { it.text.contains("[TURN-0 BAĞLAM PAKETİ]") }
        val notices = run.filterIsInstance<ChatMessage.Notice>()
        val cutNotes = notices.filter { it.text.startsWith("Akış devre kesicisi") }
        var saved = 0L
        var usd = 0.0
        for (n in cutNotes) {
            saved += Regex("kurtarılanToken=(\\d+)").find(n.text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            usd += Regex("kurtarılanUsd=([0-9.]+)").find(n.text)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        }
        var files = 0
        var codeTokens = 0L
        for (t in run.filterIsInstance<ChatMessage.ToolResult>()) {
            if (t.isError || !t.name.startsWith("code_mod_")) continue
            val f = Regex("files=(\\d+)").find(t.content)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val tok = Regex("savedTokens=(\\d+)").find(t.content)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            files += f
            codeTokens += tok
        }
        return Fin(
            turn0 = block != null || inUser,
            turn0Chars = block?.text?.length ?: if (inUser) run.filterIsInstance<ChatMessage.User>()
                .first { it.text.contains("[TURN-0 BAĞLAM PAKETİ]") }.text.substringAfter("[TURN-0 BAĞLAM PAKETİ]").length + "[TURN-0 BAĞLAM PAKETİ]".length else 0,
            firstEdit = firstEdit(run),
            cuts = cutNotes.size,
            savedTokens = saved,
            watchUsd = usd,
            codeFiles = files,
            codeTokens = codeTokens,
        )
    }

    private val EDIT_TOOLS = setOf(
        "github_apply_diff", "github_write_files", "codemod",
        "code_mod_rename_symbol", "code_mod_update_imports", "code_mod_move_file",
    )

    /** True when the first assistant turn's edit tool succeeded. */
    fun firstEdit(run: List<ChatMessage>): Boolean {
        val assistant = run.firstOrNull { it is ChatMessage.Assistant } as? ChatMessage.Assistant ?: return false
        val writes = assistant.toolCalls.filter { it.name in EDIT_TOOLS }
        if (writes.isEmpty()) return false
        val idx = run.indexOf(assistant)
        val results = run.drop(idx + 1).filterIsInstance<ChatMessage.ToolResult>()
        return writes.any { c -> results.any { it.callId == c.id && !it.isError } }
    }

    /** First meaningful error lines of a CI report (the same short form the agent already sees). */
    fun signature(ciReport: String): String =
        ciReport.substringAfter("\nHatalar (").lines().drop(1)
            .filter { l -> l.isNotBlank() && !l.startsWith("##") && !l.startsWith("…") }
            .take(4).joinToString(" | ").take(300)
}
