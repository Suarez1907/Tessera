package com.suarez.coder.llm

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkStepTest {
    private fun saved(m: ChatMessage): ChatMessage = MessageJson.fromJson(MessageJson.toJson(listOf(m))).single()

    @Test
    fun aStepIsSavedWithTheChat() {
        val step = WorkStep(3, "edit_file", "src/A.kt", WorkStep.State.DONE, added = 3, removed = 1, durationMs = 12)
        val shown = ChatMessage.Notice(step.title(), detail = "@@ -1 +1 @@", code = NoticeCode.VPS_STEP, step = step)

        assertEquals(shown, saved(shown))
        assertEquals("Düzenleme: src/A.kt (+3 −1)", shown.text)

        val red = WorkStep(4, "run_shell", "./gradlew test", WorkStep.State.FAILED, exitCode = 1, durationMs = 90_000)
        assertEquals(red, (saved(ChatMessage.Notice(red.title(), step = red)) as ChatMessage.Notice).step)
        assertEquals("Komut: ./gradlew test · başarısız", red.title())
        assertEquals("Colab: t4 · python train.py", WorkStep(6, WorkStep.COLAB, "t4 · python train.py").title())
        assertEquals("Servis: takvim.list_events", WorkStep(5, WorkStep.SERVICE, "takvim.list_events").title())
        assertEquals("Bitirmeden önce eksik bulundu: test yok", WorkStep(0, WorkStep.GAP, "test yok", WorkStep.State.FAILED).title())
    }

    @Test
    fun whatAJobDeliveredIsSavedWithItsAnswer() {
        val delivery =
            Delivery(
                prUrl = "https://github.com/o/r/pull/12",
                branch = "feat/x",
                ci = "FAILED",
                failingChecks = listOf("test-app"),
                files = listOf(Delivery.ChangedFile("src/A.kt", 3, 1)),
                checks = listOf(Delivery.Check("./gradlew test", true)),
                durationMs = 61_000,
                costUsd = 0.12,
            )
        val answer = ChatMessage.Assistant("Hazır.", delivery = delivery)

        assertEquals(answer, saved(answer))
        assertEquals(12, delivery.prNumber)
        assertNull(Delivery("").prNumber)
    }

    @Test
    fun theTimeOfAJobIsSavedWithItsCost() {
        val job = ChatMessage.UsageRecord(model = "m", role = "vps", usage = Usage(10, 2), actualUsd = 0.06, elapsedMs = 49_000)
        assertEquals(49_000L, (saved(job) as ChatMessage.UsageRecord).elapsedMs)
        assertEquals(0L, (saved(job.copy(elapsedMs = 0)) as ChatMessage.UsageRecord).elapsedMs)
    }

    @Test
    fun chatsOfOlderVersionsStillOpen() {
        val answer = MessageJson.decode(JSONObject("""{"t":"assistant","text":"Selam","model":"m","calls":[]}""")) as ChatMessage.Assistant
        val notice = MessageJson.decode(JSONObject("""{"t":"notice","text":"Adım 1","err":false}""")) as ChatMessage.Notice

        assertNull(answer.delivery)
        assertNull(notice.step)
        assertEquals("a step this version does not know the state of has ended", WorkStep.State.DONE, WorkStep.from(JSONObject("""{"n":1,"tool":"x","target":"","state":"NEW"}""")).state)
    }
}
