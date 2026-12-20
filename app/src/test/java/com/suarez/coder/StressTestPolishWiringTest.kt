package com.suarez.coder

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Canlı stres testi cilası (3 cerrahi düzeltme) için sıfır-yetim kablolama denetimi:
 * 1) SSE `onReconnected` durum etiketi + bayat soket temizliği,
 * 2) Watchdog Mimar devri +180 sn nefes payı,
 * 3) Hibrit `github_write_files` kesik dosya kurtarma yönlendirmesi.
 */
class StressTestPolishWiringTest {
    private fun repoRoot(): File {
        var cur: File? = File(".").canonicalFile
        while (cur != null) {
            if (File(cur, "app/src/main/java/com/suarez/coder/agent/Agent.kt").exists()) return cur
            cur = cur.parentFile
        }
        error("Repo root bulunamadı: ${File(".").canonicalPath}")
    }

    @Test
    fun `sse onReconnected status label and stale socket eviction are wired`() {
        val src = File(repoRoot(), "app/src/main/java/com/suarez/coder")
        val clientKt = File(src, "execution/PersistentVpsRunnerClient.kt").readText()
        val chatVmKt = (java.io.File(File(src, "ui/ChatViewModel.kt").path).parentFile.listFiles { f -> (f.name.startsWith("ChatViewModel") || f.name.endsWith("Controller.kt")) && f.name.endsWith(".kt") }!!.sortedBy { it.name }.joinToString("\n") { it.readText() })

        assertTrue(clientKt.contains("onReconnected: (suspend (lastEventId: String?) -> Unit)? = null"))
        assertTrue(clientKt.contains("streamHttp.connectionPool.evictAll()"))
        assertTrue(clientKt.contains("line.startsWith(\":\") -> {"))
        assertTrue(chatVmKt.contains("onReconnected = {"))
        assertTrue(chatVmKt.contains("VPS'e yeniden bağlandı · çalışıyor"))
    }

    @Test
    fun `watchdog architect grace and truncation recovery hint are wired`() {
        val src = File(repoRoot(), "app/src/main/java/com/suarez/coder")
        // ExecutionWatchdog core modülüne taşındı (refactor/extract-jvm-core); kablolama denetimi yeni yolu izler.
        val watchdogKt = File(repoRoot(), "core/src/main/java/com/suarez/coder/agent/ExecutionWatchdog.kt").readText()
        val guardsKt = File(src, "agent/CommitGuards.kt").readText()
        val smartsKt = File(src, "agent/Smarts.kt").readText()

        assertTrue(watchdogKt.contains("ARCHITECT_HANDOFF_GRACE_MS = HarnessThresholds.DEFAULT.watchdogArchitectGraceMs"))
        assertTrue(watchdogKt.contains("hardStopStagnationMs + if (architectGraceApplied) architectGraceMs else 0L"))
        assertTrue(smartsKt.contains("fun truncationRecoveryHint"))
        assertTrue(guardsKt.contains("SelfReview.truncationRecoveryHint(v.problems)"))
    }
}
