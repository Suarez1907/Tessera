package com.suarez.coder.session

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Usage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskStateAndOutcomeTest {
    @get:Rule val tmp = TemporaryFolder()

    private val task = "Aşağıdaki 3 hatayı düzelt, sürümü v1.4.2 yap ve PR aç: buildTopicPageUrl q parametresini siliyor."

    @Test
    fun followUpsBelongToTheOpenTask() {
        val s = TaskState.from(
            listOf(
                ChatMessage.User(task),
                ChatMessage.Assistant("İnceliyorum"),
                ChatMessage.User("durum ne"),
                ChatMessage.User("niye duruyorsun"),
            ),
        )
        assertTrue(s.open)
        assertEquals(task, s.request)
        assertEquals(listOf("durum ne", "niye duruyorsun"), s.followUps)
        assertEquals(TaskState.Kind.BUGFIX, s.kind)
    }

    @Test
    fun deliveredPrClosesTheTask() {
        val s = TaskState.from(
            listOf(ChatMessage.User(task), ChatMessage.Assistant("Teslimat tamamlandı\nPR: https://github.com/a/b/pull/9")),
        )
        assertFalse(s.open)
        assertEquals("", s.request)
    }

    @Test
    fun questionIsNotAnOpenTask() {
        val s = TaskState.from(listOf(ChatMessage.User("bu fonksiyon ne yapıyor")))
        assertFalse(s.open)
        assertEquals(TaskState.Kind.QUESTION, s.kind)
    }

    @Test
    fun outcomeOfAnEmptyVpsDelivery() {
        val before = listOf<ChatMessage>(ChatMessage.User(task))
        val run = listOf(
            ChatMessage.User("PR açma iznini veriyorum"),
            ChatMessage.Notice("VPS Persistent görev başlatıldı (job-1)"),
            ChatMessage.UsageRecord("muse-ember-1.1", "vps", Usage(input = 1000, output = 100)),
            ChatMessage.Assistant("Teslimat yok — değişiklik yapılmadı, PR açılmadı\nPR: yok\nGitHub CI: SKIPPED"),
        )
        val row = TaskOutcomeLog.measure(before + run, before.size, "s1", "o/r", 1_000, 61_000) { 0.05 }
        assertEquals(TaskOutcomeLog.Outcome.EMPTY_DELIVERY, row.outcome)
        assertEquals("vps", row.execution)
        assertEquals(60_000, row.durationMs)
        assertEquals(1, row.followUps)
        assertEquals(mapOf("vps:muse-ember-1.1" to 1), row.calls)
        assertEquals(0.05, row.costUsd, 1e-9)

        val log = TaskOutcomeLog.forFilesDir(tmp.root)
        log.append(row)
        assertEquals("empty_delivery", log.rows().single().getString("outcome"))
    }

    @Test
    fun outcomeOfAGreenPr() {
        val h = listOf(
            ChatMessage.User(task),
            ChatMessage.Assistant("Teslimat tamamlandı\nPR: https://github.com/a/b/pull/27\nGitHub CI: GREEN"),
        )
        assertEquals(TaskOutcomeLog.Outcome.PR_GREEN, TaskOutcomeLog.measure(h, 1, "s", "a/b", 0, 1) { 0.0 }.outcome)
    }
}
