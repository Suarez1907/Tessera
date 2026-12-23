package com.suarez.coder.ui.vps

import com.suarez.coder.data.SessionMeta
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.ui.readableSessionTitle
import com.suarez.coder.vps.VpsJobStatus

/** Sohbet ekranındaki birleşik liste filtresi: Tümü / Sohbetler / VPS İşleri. */
enum class UnifiedThreadFilter(
    val label: String,
) {
    ALL("Tümü"),
    CHATS("Sohbetler"),
    VPS_JOBS("Sunucu işleri"),
}

enum class UnifiedThreadKind {
    /** Yerel sohbet oturumu. Bir VPS işine bağlıysa [UnifiedThread.jobId] dolu olur. */
    CHAT,

    /** Sohbete bağlı olmayan, doğrudan VPS koşucusundaki iş (telefon dışı / MCP dahil). */
    VPS_JOB,
}

/** Satır rozeti. [label] boşsa rozet çizilmez. */
enum class UnifiedThreadBadge(
    val label: String,
) {
    RUNNING("Çalışıyor"),
    COMPLETED("Tamamlandı"),
    FAILED("Hata"),
    CANCELLED("İptal edildi"),
    NONE(""),
}

/**
 * Birleşik listenin tek satırı. Sohbet ve VPS işi aynı şekilde görünür; [kind] yalnızca
 * tıklamada hangi akışın açılacağını belirler.
 */
data class UnifiedThread(
    val kind: UnifiedThreadKind,
    /** Sohbet için oturum kimliği, VPS işi için iş kimliği. */
    val id: String,
    val title: String,
    /** Dal adı (varsa), yoksa repo adı. */
    val subtitle: String,
    val badge: UnifiedThreadBadge,
    val sortAtMs: Long,
    /** Sohbetin bağlı olduğu VPS işi; VPS işi satırında her zaman `id` ile aynıdır. */
    val jobId: String?,
)

/**
 * Sohbet oturumlarını ve VPS işlerini tek, en yeniden eskiye sıralı listeye çevirir.
 *
 * Bir VPS işi bir sohbet oturumuna bağlıysa ayrı satır olarak tekrarlanmaz: sohbet satırı,
 * işin durum rozetini taşır. Bağlı olmayan işler "VPS İşi" satırı olur.
 */
fun buildUnifiedThreads(
    sessions: List<SessionMeta>,
    jobs: List<PersistentVpsRunnerClient.JobSummary>,
): List<UnifiedThread> {
    val jobsById = jobs.associateBy { it.jobId }
    val linkedJobIds = sessions.mapNotNullTo(mutableSetOf()) { it.vpsJobId?.takeIf(String::isNotBlank) }

    val chatThreads =
        sessions.map { session ->
            val job = session.vpsJobId?.let { jobsById[it] }
            UnifiedThread(
                kind = UnifiedThreadKind.CHAT,
                id = session.id,
                title = readableSessionTitle(session.title),
                subtitle = session.branch.ifBlank { repoShortName(session.repo) },
                badge = job?.let(::badgeFor) ?: UnifiedThreadBadge.NONE,
                sortAtMs = session.updatedAt,
                jobId = session.vpsJobId?.takeIf(String::isNotBlank),
            )
        }

    val jobThreads =
        jobs
            .filter { it.jobId !in linkedJobIds }
            .map { job ->
                UnifiedThread(
                    kind = UnifiedThreadKind.VPS_JOB,
                    id = job.jobId,
                    title = repoShortName(job.repo).ifBlank { "Sunucu işi" },
                    subtitle = job.newBranch.ifBlank { job.baseBranch }.ifBlank { job.jobId },
                    badge = badgeFor(job),
                    sortAtMs = maxOf(job.createdAtMs, job.startedAtMs, job.finishedAtMs),
                    jobId = job.jobId,
                )
            }

    return (chatThreads + jobThreads).sortedByDescending { it.sortAtMs }
}

/**
 * Filtre ve arama uygular.
 *
 * "VPS İşleri" filtresi VPS işi satırlarını ve bir VPS işine bağlı sohbetleri gösterir.
 *
 * [query] yalnızca VPS işi satırlarına uygulanır (başlık, dal, rozet metninde, büyük/küçük harf
 * duyarsız). Sohbet satırları çağıranın verdiği listeden gelir; sohbet araması zaten
 * `searchSessions` ile yapılır ve burada ikinci kez daraltılmaz.
 */
fun filterUnifiedThreads(
    threads: List<UnifiedThread>,
    filter: UnifiedThreadFilter,
    query: String = "",
): List<UnifiedThread> {
    val needle = query.trim()
    return threads.filter { thread ->
        val kindMatches =
            when (filter) {
                UnifiedThreadFilter.ALL -> true
                UnifiedThreadFilter.CHATS -> thread.kind == UnifiedThreadKind.CHAT
                UnifiedThreadFilter.VPS_JOBS -> thread.kind == UnifiedThreadKind.VPS_JOB || thread.jobId != null
            }
        val queryMatches =
            needle.isBlank() ||
                thread.kind == UnifiedThreadKind.CHAT ||
                thread.title.contains(needle, ignoreCase = true) ||
                thread.subtitle.contains(needle, ignoreCase = true) ||
                thread.badge.label.contains(needle, ignoreCase = true)
        kindMatches && queryMatches
    }
}

/** Ham VPS iş durumunu satır rozetine çevirir. */
internal fun badgeFor(job: PersistentVpsRunnerClient.JobSummary): UnifiedThreadBadge =
    when (VpsJobStatus.from(job.status, job.isTerminalState)) {
        VpsJobStatus.COMPLETED -> UnifiedThreadBadge.COMPLETED
        VpsJobStatus.FAILED -> UnifiedThreadBadge.FAILED
        VpsJobStatus.CANCELLED -> UnifiedThreadBadge.CANCELLED
        VpsJobStatus.QUEUED, VpsJobStatus.RUNNING, VpsJobStatus.PAUSED -> UnifiedThreadBadge.RUNNING
        VpsJobStatus.UNKNOWN -> UnifiedThreadBadge.NONE
    }

private fun repoShortName(repo: String): String = repo.substringAfterLast('/').trim()
