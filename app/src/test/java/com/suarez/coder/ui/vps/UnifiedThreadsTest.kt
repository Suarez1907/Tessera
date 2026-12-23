package com.suarez.coder.ui.vps

import com.suarez.coder.data.SessionMeta
import com.suarez.coder.execution.PersistentVpsRunnerClient.JobSummary
import org.junit.Assert.assertEquals
import org.junit.Test

class UnifiedThreadsTest {
    private fun session(
        id: String,
        title: String = "Sohbet $id",
        updatedAt: Long,
        repo: String = "Suarez1907/Tessera",
        branch: String = "",
        vpsJobId: String? = null,
    ) = SessionMeta(
        id = id,
        title = title,
        repo = repo,
        createdAt = updatedAt - 1_000L,
        updatedAt = updatedAt,
        costUsd = 0.0,
        vpsJobId = vpsJobId,
        branch = branch,
    )

    private fun job(
        jobId: String,
        status: String,
        terminal: Boolean = false,
        repo: String = "Suarez1907/Tessera",
        newBranch: String = "feat/$jobId",
        createdAt: Long = 1_000L,
        finishedAt: Long = 0L,
    ) = JobSummary(
        jobId = jobId,
        repo = repo,
        baseBranch = "main",
        newBranch = newBranch,
        status = status,
        terminal = terminal,
        createdAtMs = createdAt,
        finishedAtMs = finishedAt,
    )

    @Test
    fun mergesChatsAndUnlinkedJobsNewestFirst() {
        val sessions = listOf(session("s1", updatedAt = 5_000L), session("s2", updatedAt = 1_000L))
        val jobs = listOf(job("j-run", status = "running", createdAt = 3_000L))

        val threads = buildUnifiedThreads(sessions, jobs)

        assertEquals(listOf("s1", "j-run", "s2"), threads.map { it.id })
        assertEquals(listOf(UnifiedThreadKind.CHAT, UnifiedThreadKind.VPS_JOB, UnifiedThreadKind.CHAT), threads.map { it.kind })
    }

    @Test
    fun linkedJobIsNotRepeatedAndDecoratesChatBadge() {
        val sessions = listOf(session("s1", updatedAt = 5_000L, vpsJobId = "j1"))
        val jobs = listOf(job("j1", status = "running"))

        val threads = buildUnifiedThreads(sessions, jobs)

        assertEquals(1, threads.size)
        val chat = threads.single()
        assertEquals(UnifiedThreadKind.CHAT, chat.kind)
        assertEquals("j1", chat.jobId)
        assertEquals(UnifiedThreadBadge.RUNNING, chat.badge)
        assertEquals("Çalışıyor", chat.badge.label)
    }

    @Test
    fun unlinkedJobUsesBranchSubtitleAndRepoTitle() {
        val threads = buildUnifiedThreads(emptyList(), listOf(job("j2", status = "completed", terminal = true, newBranch = "evo/p18a")))

        val row = threads.single()
        assertEquals(UnifiedThreadKind.VPS_JOB, row.kind)
        assertEquals("Tessera", row.title)
        assertEquals("evo/p18a", row.subtitle)
        assertEquals(UnifiedThreadBadge.COMPLETED, row.badge)
        assertEquals("Tamamlandı", row.badge.label)
        assertEquals("j2", row.jobId)
    }

    @Test
    fun jobWithoutRepoOrBranchFallsBackToReadableDefaults() {
        val row =
            buildUnifiedThreads(
                emptyList(),
                listOf(job("j3", status = "queued", repo = "", newBranch = "")),
            ).single()

        assertEquals("Sunucu işi", row.title)
        assertEquals("main", row.subtitle)
    }

    @Test
    fun badgeMapsTerminalAndUnknownStatuses() {
        val cases =
            mapOf(
                "error" to UnifiedThreadBadge.FAILED,
                "hard_stop" to UnifiedThreadBadge.FAILED,
                "cancelled" to UnifiedThreadBadge.CANCELLED,
                "paused" to UnifiedThreadBadge.RUNNING,
                "something_new" to UnifiedThreadBadge.NONE,
            )
        cases.forEach { (status, expected) ->
            val row = buildUnifiedThreads(emptyList(), listOf(job("j-$status", status = status))).single()
            assertEquals("status=$status", expected, row.badge)
        }
    }

    @Test
    fun chatTitleStripsTechnicalPrefix() {
        val row = buildUnifiedThreads(listOf(session("s9", title = "feat/p18a: Hata ekranı", updatedAt = 1L)), emptyList()).single()

        assertEquals("Hata ekranı", row.title)
    }

    @Test
    fun filterSelectsKindsWithChatsAndVpsJobsTabs() {
        val threads =
            buildUnifiedThreads(
                sessions = listOf(session("s1", updatedAt = 3_000L), session("s2", updatedAt = 2_000L, vpsJobId = "j1")),
                jobs = listOf(job("j1", status = "running"), job("j2", status = "completed", terminal = true)),
            )

        assertEquals(listOf("s1", "s2", "j2"), filterUnifiedThreads(threads, UnifiedThreadFilter.ALL).map { it.id })
        assertEquals(listOf("s1", "s2"), filterUnifiedThreads(threads, UnifiedThreadFilter.CHATS).map { it.id })
        // "VPS İşleri": bağımsız VPS işi + VPS işine bağlı sohbet.
        assertEquals(listOf("s2", "j2"), filterUnifiedThreads(threads, UnifiedThreadFilter.VPS_JOBS).map { it.id })
    }

    @Test
    fun queryFiltersVpsRowsCaseInsensitivelyAndLeavesChatsAlone() {
        val threads =
            buildUnifiedThreads(
                sessions = listOf(session("s1", title = "Ana sohbet", updatedAt = 500L)),
                jobs =
                    listOf(
                        job("j-a", status = "completed", terminal = true, repo = "org/alpha", newBranch = "feat/Login-Fix"),
                        job("j-b", status = "error", terminal = true, repo = "org/beta", newBranch = "feat/other"),
                    ),
            )

        val byBranch = filterUnifiedThreads(threads, UnifiedThreadFilter.ALL, query = "login").map { it.id }
        // Sıralama: j-a ve j-b createdAt=1000 ile önce, s1 updatedAt=500 ile sonra gelir.
        assertEquals(listOf("j-a", "s1"), byBranch)

        val byBadge = filterUnifiedThreads(threads, UnifiedThreadFilter.VPS_JOBS, query = "HATA").map { it.id }
        assertEquals(listOf("j-b"), byBadge)

        val blank = filterUnifiedThreads(threads, UnifiedThreadFilter.ALL, query = "   ").size
        assertEquals(3, blank)
    }

    @Test
    fun emptyInputsProduceEmptyList() {
        assertEquals(emptyList<UnifiedThread>(), buildUnifiedThreads(emptyList(), emptyList()))
    }
}
