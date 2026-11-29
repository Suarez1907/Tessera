package com.suarez.coder

import com.suarez.coder.memory.HybridMemorySearch
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.MemoryEntry
import com.suarez.coder.memory.MemoryKind
import com.suarez.coder.memory.MemoryStatus
import com.suarez.coder.memory.SessionMemoryCrystallizer
import com.suarez.coder.memory.SessionMemoryCrystallizer.Session
import com.suarez.coder.memory.SessionMemoryCrystallizer.Turn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionMemoryCrystallizerTest {

    private val path = "app/src/main/java/com/suarez/coder/context/Turn0ContextPacker.kt"

    private val longTask =
        "Lütfen bu oturumda Turn-0 hafıza enjeksiyonunu ve statik önek korumasını birlikte ele al, " +
            "ardından testleri çalıştır ve CI sonucunu doğrula. ".repeat(3)

    private val decision = "Karar: Turn-0 hafıza bloğu yalnızca dinamik göreve eklenir, " +
        "statik sistem öneki bayt bazında sabit kalır; bu yüzden önbellek anahtarı değişmez."

    private fun store() = HybridMemoryStore(dir = null, now = { 1_000L })

    private fun row(title: String) = MemoryEntry(
        id = "",
        repoKey = "owner/one",
        kind = MemoryKind.ARCHITECTURAL_DECISION,
        title = title,
        summary = title,
        relatedFiles = listOf(path),
        confidence = 0.8,
        sourceSessionId = "s1",
        createdAt = 1_000L,
    )

    private fun session(id: String, succeeded: Boolean = true) = Session(
        sessionId = id,
        repoKey = "owner/one",
        task = longTask,
        messages = listOf(Turn("user", longTask), Turn("assistant", decision)),
        files = listOf(path),
        succeeded = succeeded,
    )

    @Test
    fun storeLevelSupersedeKeepsTheOldRowOnlyForAudit() {
        val store = store()
        val oldRow = store.upsertWithSupersede(row("Karar: statik önek sabit kalır" + " (v1)")).entry
        val newRow = store.upsertWithSupersede(row("Karar: statik önek sabit kalır" + " (v2)")).entry

        val reloaded = store.byId(oldRow.id)
        assertNotNull("eski kayıt denetim için silinmemeli", reloaded)
        assertEquals(MemoryStatus.SUPERSEDED, reloaded!!.status)
        assertEquals(newRow.id, reloaded.supersededById)
        assertEquals(1, store.active("owner/one").size)
        assertEquals(2, store.entries("owner/one").size)
        val hits = HybridMemorySearch.search(store.entries("owner/one"), "owner/one", "hafıza statik önek")
        assertTrue(hits.none { it.entry.id == oldRow.id })

        store.restore(oldRow.id)
        assertEquals(MemoryStatus.ACTIVE, store.byId(oldRow.id)!!.status)
        assertEquals(MemoryStatus.ARCHIVED, store.byId(newRow.id)!!.status)
    }

    @Test
    fun repeatedTrapIsCrystallisedAsRootCauseAndSupersedesThePrevious() {
        val store = store()
        val crystallizer = SessionMemoryCrystallizer(store) { 1_000L }
        val trap = "QuickCheck geçmeden diff gönderildiği için tip hatası CI'da tekrarladı."

        val first = crystallizer.crystallizeTrap("owner/one", "s1", trap)
        assertNotNull(first)
        val second = crystallizer.crystallizeTrap("owner/one", "s2", trap)
        assertNotNull(second)

        assertEquals(MemoryKind.BUG_TRAP_ROOT_CAUSE, second!!.kind)
        assertEquals(MemoryStatus.SUPERSEDED, store.byId(first!!.id)!!.status)
        assertEquals(second.id, store.byId(first.id)!!.supersededById)
    }

    @Test
    fun shortChatAndFailedHalfTurnsProduceNoMemory() {
        val store = store()
        val crystallizer = SessionMemoryCrystallizer(store) { 1_000L }

        val smallTalk = Session(
            sessionId = "s1",
            repoKey = "owner/one",
            messages = listOf(Turn("user", "selam"), Turn("assistant", "merhaba, nasıl yardımcı olabilirim?")),
        )
        assertTrue(crystallizer.crystallize(smallTalk).isEmpty())
        assertTrue(crystallizer.crystallize(session("s2", succeeded = false)).isEmpty())
        assertTrue(crystallizer.crystallize(Session("s3", "owner/one")).isEmpty())
        assertEquals(0, store.entries().size)
    }

    @Test
    fun rootCauseRulesAndDecisionAreCrystallisedWithRepoIsolation() {
        val store = store()
        val crystallizer = SessionMemoryCrystallizer(store) { 1_000L }

        val rows = crystallizer.crystallize(
            Session(
                sessionId = "s1",
                repoKey = "owner/one",
                task = longTask,
                messages = listOf(Turn("user", longTask), Turn("assistant", decision)),
                files = listOf(path),
                rules = listOf("Yeni ayar alanları Settings.kt ile SettingsScreen.kt içinde birlikte eklenir."),
                rootCause = "QuickCheck geçmeden diff gönderilmediği için CI dört turda kaldı.",
            ),
        )
        assertTrue(rows.size in 1..SessionMemoryCrystallizer.MAX_ENTRIES)
        assertTrue(rows.any { it.kind == MemoryKind.BUG_TRAP_ROOT_CAUSE })
        assertTrue(rows.any { it.kind == MemoryKind.REPO_CONVENTION })
        assertTrue(rows.all { it.summary.length <= MemoryEntry.MAX_SUMMARY })
        assertTrue(store.entries("owner/two").isEmpty())
    }
}
