package com.suarez.coder.session

import com.suarez.coder.bots.VpsDeliveryReport
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.NoticeCode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One row per finished run: what the task was, which layers and models handled it, how long it took, what it
 * cost and whether it delivered. This is the measurement the multi-model design is judged by (and what the
 * learned router and evolution read); it lands in the diagnostics bundle as `tasks/outcomes.jsonl`.
 */
class TaskOutcomeLog(private val file: File) {
    enum class Outcome(val wire: String) {
        PR_GREEN("pr_green"), PR_RED("pr_red"), PR_PENDING("pr_pending"), EMPTY_DELIVERY("empty_delivery"),
        ANSWERED("answered"), ERROR("error"), STOPPED("stopped"),
    }

    data class Row(
        val ts: Long,
        val session: String,
        val repo: String,
        val kind: String,
        val taskOpen: Boolean,
        val followUps: Int,
        val durationMs: Long,
        val costUsd: Double,
        val execution: String,
        val outcome: Outcome,
        val ci: String,
        val pr: String,
        val calls: Map<String, Int>,
        val routes: List<String>,
        val errors: List<String>,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("ts", ts).put("session", session).put("repo", repo).put("kind", kind)
            .put("taskOpen", taskOpen).put("followUps", followUps).put("durationMs", durationMs)
            .put("costUsd", Math.round(costUsd * 10_000.0) / 10_000.0).put("execution", execution)
            .put("outcome", outcome.wire).put("ci", ci).put("pr", pr)
            .put("calls", JSONObject(calls as Map<*, *>)).put("routes", JSONArray(routes)).put("errors", JSONArray(errors))
    }

    @Synchronized
    fun append(row: Row) {
        file.parentFile?.mkdirs()
        val kept = if (file.isFile) file.readLines().takeLast(MAX_ROWS - 1) else emptyList()
        file.writeText((kept + row.toJson().toString()).joinToString("\n", postfix = "\n"))
    }

    fun rows(): List<JSONObject> =
        if (!file.isFile) emptyList() else file.readLines().mapNotNull { runCatching { JSONObject(it) }.getOrNull() }

    companion object {
        const val MAX_ROWS = 500
        private val PR_URL = Regex("https?://\\S+/pull/\\d+")
        private val CI = Regex("GitHub CI:\\s*([A-Z_]+)")

        fun forFilesDir(filesDir: File) = TaskOutcomeLog(File(filesDir, "tasks/outcomes.jsonl"))

        /** Builds the row for the run that added `history[runStart..]`. */
        fun measure(
            history: List<ChatMessage>,
            runStart: Int,
            session: String,
            repo: String,
            startedAtMs: Long,
            endedAtMs: Long,
            costOf: (ChatMessage.UsageRecord) -> Double,
        ): Row {
            val run = history.drop(runStart.coerceIn(0, history.size))
            val state = TaskState.from(history.take(runStart.coerceIn(0, history.size)) + run.filterIsInstance<ChatMessage.User>())
            val usage = run.filterIsInstance<ChatMessage.UsageRecord>()
            val calls = LinkedHashMap<String, Int>()
            usage.forEach { u -> val k = "${u.role}:${u.model}"; calls[k] = (calls[k] ?: 0) + 1 }
            val texts = run.mapNotNull {
                when (it) {
                    is ChatMessage.Assistant -> it.text
                    is ChatMessage.Notice -> it.text
                    else -> null
                }
            }
            val delivery = run.mapNotNull { (it as? ChatMessage.Assistant)?.delivery }.lastOrNull()
            val card = texts.lastOrNull { VpsDeliveryReport.isCard(it) }
            val prUrl = (delivery?.prUrl?.ifEmpty { null } ?: card?.let { PR_URL.find(it)?.value } ?: texts.lastOrNull { PR_URL.containsMatchIn(it) }?.let { PR_URL.find(it)?.value })
                .orEmpty()
            val ci = delivery?.ci ?: card?.let { CI.find(it)?.groupValues?.get(1) }.orEmpty()
            val notices = run.filterIsInstance<ChatMessage.Notice>()
            val errors = notices.filter { it.isError }.map { it.text.take(160) }
            val vps = usage.any { it.role == "vps" } || notices.any { it.step != null || it.text.startsWith("VPS Persistent görev başlatıldı") }
            val outcome = when {
                card != null && VpsDeliveryReport.isEmptyDelivery(card) -> Outcome.EMPTY_DELIVERY
                prUrl.isNotBlank() && ci == "GREEN" -> Outcome.PR_GREEN
                prUrl.isNotBlank() && ci in setOf("RED", "FAILED", "FAILURE") -> Outcome.PR_RED
                prUrl.isNotBlank() -> Outcome.PR_PENDING
                delivery != null && delivery.files.isNotEmpty() -> Outcome.PR_PENDING
                notices.any { it.code == NoticeCode.STOPPED || it.code == NoticeCode.HARD_STOP } -> Outcome.STOPPED
                errors.isNotEmpty() -> Outcome.ERROR
                state.open -> Outcome.EMPTY_DELIVERY
                else -> Outcome.ANSWERED
            }
            return Row(
                ts = endedAtMs,
                session = session,
                repo = repo,
                kind = state.kind.wire,
                taskOpen = state.open,
                followUps = state.followUps.size,
                durationMs = (endedAtMs - startedAtMs).coerceAtLeast(0),
                costUsd = usage.sumOf(costOf),
                execution = if (vps) "vps" else "phone",
                outcome = outcome,
                ci = ci,
                pr = prUrl,
                calls = calls,
                routes = run.filterIsInstance<ChatMessage.RouteInfo>().map { it.text.take(120) },
                errors = errors.take(5),
            )
        }
    }
}
