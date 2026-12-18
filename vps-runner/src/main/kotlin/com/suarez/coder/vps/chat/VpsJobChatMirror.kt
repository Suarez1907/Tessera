package com.suarez.coder.vps.chat

import java.util.Locale

/**
 * Lifecycle facts of one VPS job, as the chat mirror and the lesson extractor read them. Holds no secrets: the prompt
 * is already a redacted preview and [lastError] is already redacted by the runner.
 */
data class VpsJobLifecycle(
    val jobId: String,
    val repo: String,
    val baseBranch: String,
    val branch: String,
    val status: String,
    val terminal: Boolean,
    val promptPreview: String = "",
    val prUrl: String = "",
    val model: String = "",
    val costUsd: Double = 0.0,
    val cacheHitPct: Int = 0,
    val lastError: String = "",
    val createdAtMs: Long = 0L,
    val finishedAtMs: Long = 0L,
)

/**
 * Projects VPS job lifecycle state into a dedicated chat session, `job-<jobId>`, so every job is its own thread in the
 * Sohbet tab. The session is bound to the job's repo and base branch, so a follow-up turn works on that repo.
 *
 * The projection is deterministic and idempotent. The session holds one assistant message, the status card, whose id
 * depends only on the job id. Syncing the same lifecycle again writes nothing, and a later state replaces the card in
 * place. Messages the user or the chat engine added to the thread are never touched.
 */
class VpsJobChatMirror(
    private val store: ConversationalChatStore,
    private val redact: (String) -> String = { it },
) {
    /** Session id for [jobId]: `job-` followed by the job id, without a second `job-` when the id already has one. */
    fun sessionIdFor(jobId: String): String = "job-" + jobId.removePrefix("job-")

    /** Writes the session metadata and the status card for [lifecycle]. Returns the session id. */
    @Synchronized
    fun sync(lifecycle: VpsJobLifecycle): String {
        val sessionId = sessionIdFor(lifecycle.jobId)
        val cardId = cardIdFor(lifecycle.jobId)
        store.upsertSession(
            id = sessionId,
            createdAtMs = lifecycle.createdAtMs,
            repo = lifecycle.repo,
            baseBranch = lifecycle.baseBranch,
        )
        val session = store.getSession(sessionId)
        val existing = session?.messages?.firstOrNull { it.id == cardId }
        store.upsertMessage(
            sessionId,
            ChatMessage(
                id = cardId,
                role = "assistant",
                content = redact(render(lifecycle)),
                createdAtMs = existing?.createdAtMs ?: lifecycle.createdAtMs,
            ),
        )
        return sessionId
    }

    /** Deterministic card text: the same lifecycle always renders the same text, with no clock reads. */
    internal fun render(lifecycle: VpsJobLifecycle): String =
        buildList {
            add("Job ${lifecycle.jobId}: ${lifecycle.status}")
            add("Repo: ${lifecycle.repo} (branch ${lifecycle.branch}, base ${lifecycle.baseBranch})")
            if (lifecycle.promptPreview.isNotBlank()) add("Prompt: ${lifecycle.promptPreview}")
            if (lifecycle.model.isNotBlank()) add("Model: ${lifecycle.model}")
            val cost = lifecycle.costUsd.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
            add("Cost: \$${String.format(Locale.ROOT, "%.4f", cost)} · KV cache: ${lifecycle.cacheHitPct.coerceIn(0, 100)}%")
            if (lifecycle.prUrl.isNotBlank()) add("PR: ${lifecycle.prUrl}")
            if (lifecycle.lastError.isNotBlank()) add("Last error: ${lifecycle.lastError}")
        }.joinToString("\n")

    private fun cardIdFor(jobId: String): String = "job-status-" + jobId.removePrefix("job-")
}
