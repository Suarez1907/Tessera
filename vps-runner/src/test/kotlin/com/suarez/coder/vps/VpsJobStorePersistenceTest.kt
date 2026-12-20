package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * P6 kalıcı iş geçmişi deposu: reload sonrası hayatta kalma, >3 iş, newest-first sıralama,
 * bozuk satır toleransı, "son satır kazanır" ve yarım kalan RUNNING kayıtlarının
 * "interrupted" olarak işaretlenmesi.
 */
class VpsJobStorePersistenceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun record(
        id: String,
        created: Long,
        status: String = "completed",
        terminal: Boolean = true,
    ) = VpsJobStore.Record(
        jobId = id,
        repo = "Suarez1907/coder",
        baseBranch = "main",
        newBranch = "feat/$id",
        status = status,
        terminal = terminal,
        createdAtMs = created,
        startedAtMs = created,
        finishedAtMs = created + 60_000L,
        durationMs = 60_000L,
        promptPreview = "önizleme $id",
        summary = "Özet rapor $id",
        whatWasDone = "Ne yapıldı: $id",
        changedFiles = listOf("a.kt", "b.kt"),
        prNumber = 42,
        prUrl = "https://github.com/Suarez1907/coder/pull/42",
        ciStatus = "success",
        localTest = "BUILD SUCCESSFUL",
        costUsd = 0.42,
        model = "test-model",
        turns = 7,
        inputTokens = 1_000L,
        outputTokens = 200L,
        cachedTokens = 370L,
        rateLimits429 = 1,
        errorsCount = 2,
    )

    @Test
    fun history_persists_across_reloads_with_more_than_3_jobs_newest_first() {
        val dir = tmp.newFolder("job-history")
        val store = VpsJobStore(dir)
        store.load()
        (1..12).forEach { i -> store.upsert(record("job-%02d".format(i), created = 1_000L * i)) }
        store.saveEvents("job-12", listOf(VpsJobStore.StoredEvent(1L, "completed", "İş bitti", 5L)))

        // Reload: yeni store örneği aynı dizinden okur.
        val reloaded = VpsJobStore(dir)
        assertEquals(12, reloaded.load())
        val all = reloaded.all()
        assertEquals(12, all.size)
        assertTrue("3'ten fazla iş dönmeli", all.size > 3)
        assertEquals("job-12", all.first().jobId)
        assertEquals("job-01", all.last().jobId)
        assertEquals((12 downTo 1).map { "job-%02d".format(it) }, all.map { it.jobId })

        val rec = reloaded.get("job-12")
        assertNotNull(rec)
        assertEquals(0.42, rec!!.costUsd, 1e-9)
        assertEquals(7, rec.turns)
        assertEquals(37, rec.effectiveCacheHitPct) // 370/1000
        assertEquals(60_000L, rec.effectiveDurationMs)
        assertEquals(listOf("a.kt", "b.kt"), rec.changedFiles)
        assertEquals("https://github.com/Suarez1907/coder/pull/42", rec.prUrl)
        assertEquals(1, reloaded.eventsOf("job-12").size)
        assertEquals("İş bitti", reloaded.eventsOf("job-12").single().message)
    }

    @Test
    fun corrupt_index_lines_are_skipped_without_losing_valid_records() {
        val dir = tmp.newFolder("job-history")
        val store = VpsJobStore(dir)
        store.load()
        store.upsert(record("job-a", created = 1L))
        File(dir, "index.jsonl").appendText("{{{ bozuk satır \u0000\n")
        File(dir, "index.jsonl").appendText("\n")
        store.upsert(record("job-b", created = 2L))

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        assertEquals(setOf("job-a", "job-b"), reloaded.all().map { it.jobId }.toSet())
    }

    @Test
    fun last_line_wins_for_same_jobId() {
        val dir = tmp.newFolder("job-history")
        val store = VpsJobStore(dir)
        store.load()
        store.upsert(record("job-x", created = 1L, status = "running", terminal = false))
        store.upsert(record("job-x", created = 1L, status = "completed", terminal = true))

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        assertEquals(1, reloaded.all().size)
        assertEquals("completed", reloaded.get("job-x")!!.status)
    }

    @Test
    fun updates_append_to_the_existing_index_file() {
        val dir = tmp.newFolder("append")
        val store = VpsJobStore(dir)
        store.upsert(record("job-a", created = 1L))
        val index = File(dir, "index.jsonl")
        val original = index.readText()

        index.inputStream().use { existingFile ->
            store.upsert(record("job-b", created = 2L))
            val appended = index.readText()
            assertTrue(appended.startsWith(original))
            assertEquals(appended, existingFile.bufferedReader().readText())
            assertEquals(2, appended.lines().count { it.isNotBlank() })
        }
    }

    @Test
    fun load_compacts_index_and_persists_interrupted_records() {
        val dir = tmp.newFolder("compact")
        val store = VpsJobStore(dir)
        store.upsert(record("job-a", created = 1L))
        store.upsert(record("job-b", created = 2L, status = "running", terminal = false))
        store.upsert(record("job-a", created = 1L, status = "done"))
        File(dir, "index.jsonl").appendText("corrupt\n")

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        val index = File(dir, "index.jsonl")
        assertEquals(2, index.readLines().size)
        assertEquals("done", reloaded.get("job-a")!!.status)
        val interrupted = reloaded.get("job-b")!!
        assertEquals("interrupted", interrupted.status)

        val secondReload = VpsJobStore(dir)
        secondReload.load()
        assertEquals(interrupted, secondReload.get("job-b"))
    }

    @Test
    fun append_after_incomplete_line_keeps_the_new_record_readable() {
        val dir = tmp.newFolder("incomplete")
        val store = VpsJobStore(dir)
        store.upsert(record("job-a", created = 1L))
        File(dir, "index.jsonl").appendText("{incomplete")
        store.upsert(record("job-b", created = 2L))

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        assertEquals(setOf("job-a", "job-b"), reloaded.all().map { it.jobId }.toSet())
    }

    @Test
    fun failed_compaction_preserves_the_original_index() {
        val dir = tmp.newFolder("failed-compact")
        val store = VpsJobStore(dir)
        store.upsert(record("job-a", created = 1L))
        store.upsert(record("job-a", created = 1L, status = "done"))
        val index = File(dir, "index.jsonl")
        val original = index.readText()
        val blockedTemp = File(dir, "index.jsonl.tmp")
        assertTrue(blockedTemp.mkdir())

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        assertEquals(original, index.readText())
        assertEquals("done", reloaded.get("job-a")!!.status)

        assertTrue(blockedTemp.delete())
        VpsJobStore(dir).load()
        assertEquals(1, index.readLines().size)
    }

    @Test
    fun event_snapshots_are_replaced_without_deleting_a_failed_destination() {
        val dir = tmp.newFolder("events")
        val store = VpsJobStore(dir)
        store.saveEvents("job-a", listOf(VpsJobStore.StoredEvent(1L, "start", "first", 1L)))
        store.saveEvents("job-a", listOf(VpsJobStore.StoredEvent(2L, "done", "second", 2L)))
        assertEquals("second", store.eventsOf("job-a").single().message)

        val destination = File(dir, "events/job-b.jsonl")
        assertTrue(destination.mkdir())
        store.saveEvents("job-b", listOf(VpsJobStore.StoredEvent(3L, "done", "third", 3L)))
        assertTrue(destination.isDirectory)
    }

    @Test
    fun stale_running_records_become_interrupted_on_load() {
        val dir = tmp.newFolder("job-history")
        val store = VpsJobStore(dir)
        store.load()
        store.upsert(record("job-live", created = 1L, status = "running", terminal = false))
        store.upsert(record("job-done", created = 2L))

        val reloaded = VpsJobStore(dir)
        reloaded.load()
        val live = reloaded.get("job-live")!!
        assertEquals("interrupted", live.status)
        assertTrue(live.terminal)
        assertTrue(live.finishedAtMs > 0L)
        // Terminal kayıt dokunulmadan kalır.
        assertEquals("completed", reloaded.get("job-done")!!.status)
    }

    @Test
    fun duration_and_cache_fallbacks_are_computed() {
        val rec =
            VpsJobStore.Record(
                jobId = "j",
                startedAtMs = 10_000L,
                finishedAtMs = 70_000L,
                inputTokens = 800L,
                cachedTokens = 200L,
            )
        assertEquals(60_000L, rec.effectiveDurationMs)
        assertEquals(25, rec.effectiveCacheHitPct)
    }
}
