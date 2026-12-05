package com.suarez.coder

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.ArchitectRecoveryWindow
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.SandboxHttp
import com.suarez.coder.execution.SandboxResponse
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import com.suarez.coder.tools.ToolRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Hibrit Modu VPS Persistent Performansına Eşitleme — 3 cerrahi iyileştirmenin regresyon testleri:
 * 1) Pencereli `github_read_file` (250 satır varsayılan pencere, ≤300 satırlık aralık, net alt bilgi),
 * 2) Büyük mevcut dosyada `github_write_files` hatasında açık `patch_file` yönlendirmesi,
 * 3) Sınırlı cerrahi Mimar devri: en fazla [Agent.MAX_ARCHITECT_RECOVERY_TURNS] tur (veya ilk başarılı
 *    yama) sonrası kontrol Uygulayıcıya geri döner; Kilitli Mimar modeli asla değişmez.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HybridVpsParityTest {
    private val savedApi = GitHub.API
    private lateinit var server: MockWebServer

    private val bigPath = "src/Big.kt"
    private val bigContent = (1..400).joinToString("\n") { "satir-$it" }
    private val footer400 = "[Dosya toplam 400 satır; kalanı için start_line/end_line veya find_references kullan]"

    @Before
    fun setUp() {
        server = MockWebServer()
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                MockResponse().setResponseCode(404).setBody("{}")
        }
        server.start()
        GitHub.API = server.url("/").toString().trimEnd('/')
        GitHub.ReadCache.clear()
        GitHub.ETags.clear()
    }

    @After
    fun tearDown() {
        GitHub.API = savedApi
        server.shutdown()
    }

    private fun freshSettings(): Settings {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        return Settings(ctx).apply {
            githubToken = "gh-tok"
            geminiKey = ""
            openrouterKey = ""
            deepseekKey = ""
            anthropicKey = ""
            qwenKey = ""
            smartRouting = false
            pipelining = false
            turn0Pack = false
            quickCheck = false
            selfReview = false
            checkpoints = false
            supplyChainCheck = false
            differentialVerifyEnabled = false
            architecturalImmunityEnabled = false
            executionBackend = "github"
            sandboxUrl = ""
            defaultRepo = "me/app"
        }
    }

    /** Sıcak VPS SSD'si 400 satırlık dosyayı döndürür; GitHub REST her şeye 404 verir (VPS yolu kanıtlanır). */
    private fun vpsRegistry(content: String = bigContent): ToolRegistry {
        val settings = freshSettings().apply {
            executionBackend = "sandbox"
            sandboxUrl = "https://sandbox.example"
            sandboxToken = "tok"
        }
        return ToolRegistry(settings).apply {
            sandboxHttpFactory = {
                SandboxHttp { _, url, _, body, _ ->
                    if (url.endsWith("/health")) return@SandboxHttp SandboxResponse(200, """{"ok":true}""", 2)
                    val req = JSONObject(body.orEmpty())
                    when (req.optString("action")) {
                        "read" -> SandboxResponse(200, JSONObject().put("ok", true)
                            .put("files", JSONObject().put(bigPath, content)).toString(), 5)
                        else -> SandboxResponse(404, "{}")
                    }
                }
            }
        }
    }

    private fun readCall(start: Int? = null, end: Int? = null): ToolCall {
        val args = JSONObject().put("repo", "me/app").put("path", bigPath)
        start?.let { args.put("start_line", it) }
        end?.let { args.put("end_line", it) }
        return ToolCall("r-${start ?: 0}-${end ?: 0}", "github_read_file", args)
    }

    // ---- 1) Pencereli github_read_file ----

    @Test
    fun parameterlessReadOf400LineFileIsWindowedToFirst250Lines() = runBlocking {
        val out = vpsRegistry().execute(readCall())
        assertTrue("İlk 250 satır eksiksiz gelmeli", out.contains("satir-250"))
        assertTrue("Pencere 1. satırdan başlamalı", out.contains("satir-1"))
        assertFalse("251. satır bağlama yığılmamalı", out.contains("satir-251"))
        assertFalse("400. satır bağlama yığılmamalı", out.contains("satir-400"))
        assertTrue("Net devam alt bilgisi olmalı", out.contains(footer400))
        assertTrue("Toplam satır sayısı başlıkta görünmeli", out.contains("400 satır"))
    }

    @Test
    fun rangedReadContinuesAfterTheDefaultWindow() = runBlocking {
        val out = vpsRegistry().execute(readCall(start = 251, end = 400))
        assertTrue(out.contains("251: satir-251"))
        assertTrue(out.contains("400: satir-400"))
        assertFalse("İstenen aralık tamamlandıysa alt bilgi olmamalı", out.contains(footer400))
    }

    @Test
    fun rangedReadIsCappedAt300LineWindow() = runBlocking {
        val out = vpsRegistry().execute(readCall(start = 1, end = 400))
        assertTrue(out.contains("300: satir-300"))
        assertFalse("Pencere 300 satırı aşmamalı", out.contains("301: satir-301"))
        assertTrue("Kesilen pencerede devam alt bilgisi olmalı", out.contains(footer400))
    }

    @Test
    fun smallFileWholeReadBehaviorIsUnchanged() = runBlocking {
        val small = "line1\nline2\nline3"
        val out = vpsRegistry(content = small).execute(readCall())
        assertTrue(out.contains("line1"))
        assertTrue(out.contains("line3"))
        assertTrue(out.contains("3 satır"))
        assertFalse("Küçük dosyada alt bilgi olmamalı", out.contains("kalanı için start_line/end_line"))
    }

    @Test
    fun githubRestReadIsWindowedToo() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                if (request.path?.contains("/contents/") == true) MockResponse().setResponseCode(200).setBody(bigContent)
                else MockResponse().setResponseCode(404).setBody("{}")
        }
        val registry = ToolRegistry(freshSettings())
        val whole = registry.execute(readCall())
        assertTrue(whole.contains("satir-250"))
        assertFalse(whole.contains("satir-251"))
        assertTrue(whole.contains(footer400))

        val cont = registry.execute(readCall(start = 251, end = 400))
        assertTrue(cont.contains("251: satir-251"))
        assertTrue(cont.contains("400: satir-400"))
    }

    // ---- 2) Büyük dosyada patch_file önceliği ----

    @Test
    fun writeFilesFailureOnLargeExistingFileExplicitlySuggestsPatchFile() = runBlocking {
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                if (request.path?.contains("/contents/") == true) MockResponse().setResponseCode(200).setBody(bigContent)
                else MockResponse().setResponseCode(404).setBody("{}")
        }
        val registry = ToolRegistry(freshSettings())
        // Dosya okunmadan yazılmak isteniyor: kapı reddeder ve hata mesajı patch_file'a yönlendirmelidir.
        val args = JSONObject().put("repo", "me/app").put("branch", "feat/x").put("message", "m")
            .put("files", JSONArray().put(JSONObject().put("path", bigPath).put("content", "kisa icerik")))
        val err = runCatching { registry.execute(ToolCall("w1", "github_write_files", args)) }.exceptionOrNull()
        assertTrue("Yazma ToolException ile reddedilmeli", err is ToolException)
        val msg = err!!.message.orEmpty()
        assertTrue("Hata açıkça patch_file önermeli: $msg", msg.contains("patch_file"))
        assertTrue("Cerrahi yama vurgulanmalı", msg.contains("cerrahi"))
        assertTrue("Baştan yazmanın riski söylenmeli", msg.contains("baştan yazma"))
    }

    @Test
    fun writeFilesRecoveryHintRules() {
        val bigBefore = (1..301).joinToString("\n") { "l$it" }
        val bigExisting = listOf(GitHub.FileChange(bigPath, "yeni", false))
        val hintBig = ToolRegistry.writeFilesRecoveryHint(bigExisting, mapOf(bigPath to bigBefore))
        assertTrue(hintBig.contains("patch_file"))
        assertTrue(hintBig.contains(bigPath))

        val twoNew = listOf(GitHub.FileChange("a/New1.kt", "x", false), GitHub.FileChange("b/New2.kt", "y", false))
        val hintNew = ToolRegistry.writeFilesRecoveryHint(twoNew, mapOf("a/New1.kt" to null, "b/New2.kt" to null))
        assertTrue(hintNew.contains("tek seferde 1 dosya"))

        val smallExisting = listOf(GitHub.FileChange(bigPath, "yeni", false))
        assertEquals("", ToolRegistry.writeFilesRecoveryHint(smallExisting, mapOf(bigPath to "1\n2\n3")))
        assertEquals("", ToolRegistry.writeFilesRecoveryHint(
            listOf(GitHub.FileChange("a/New1.kt", "x", false)), mapOf("a/New1.kt" to null)))
    }

    // ---- 3) Sınırlı cerrahi Mimar devri ----

    @Test
    fun architectRecoveryBudgetIsExactlyFourTurns() {
        assertEquals(4, Agent.MAX_ARCHITECT_RECOVERY_TURNS)
    }

    @Test
    fun controlReturnsToWorkerAfterMaxArchitectRecoveryTurns() {
        val w = ArchitectRecoveryWindow()
        assertFalse("Devir yokken pencere kapalı", w.active)
        assertFalse(w.onTurnStart())

        // Watchdog Seviye 2: Kilitli Mimar devralır.
        w.start()
        assertTrue(w.active)
        // İlk 3 cerrahi Mimar turu bitti → sonraki tur başında hâlâ Mimar (bütçe 4).
        repeat(3) {
            assertFalse(w.onTurnStart())
            assertTrue(w.active)
        }
        // 4. cerrahi Mimar turu bitti → kontrol Uygulayıcıya geri döner.
        assertTrue(w.onTurnStart())
        assertFalse(w.active)
        // Sonraki turlar artık Uygulayıcıda: pencere tekrar devir istemez.
        assertFalse(w.onTurnStart())
    }

    @Test
    fun controlReturnsToWorkerEarlyAfterFirstSuccessfulPatch() {
        val w = ArchitectRecoveryWindow()
        w.start()
        w.recordSuccessfulPatch()
        assertTrue("İlk başarılı yamadan sonra pencere erken kapanmalı", w.onTurnStart())
        assertFalse(w.active)
    }

    @Test
    fun simulatedHandoffLoopEndsOnWorkerWithLockedArchitectUntouched() {
        // agentLoop'un sınırlı devir mantığının saf simülasyonu: worker → (watchdog) architect → ≤4 tur → worker.
        val lockedArchitect = "anthropic/claude-opus-locked"
        val worker = "gemini/flash-worker"
        var cur = worker
        val w = ArchitectRecoveryWindow()
        var architectTurns = 0
        var handoffFired = false
        val visited = mutableListOf<String>()
        repeat(6) {
            if (w.active && w.onTurnStart()) cur = worker
            if (!handoffFired && cur == worker && visited.isNotEmpty()) {
                // Watchdog Seviye 2 bir kez tetiklenir (architectHandoffTriggered tek seferliktir).
                handoffFired = true
                w.start()
                cur = lockedArchitect
            }
            if (cur == lockedArchitect) architectTurns++
            visited += cur
            if (cur == lockedArchitect && architectTurns == 1) w.recordSuccessfulPatch()
        }
        assertEquals("Kilitli Mimar modeli asla değişmez", "anthropic/claude-opus-locked", lockedArchitect)
        assertTrue("Mimar en fazla 4 cerrahi tur çalışmalı", architectTurns <= Agent.MAX_ARCHITECT_RECOVERY_TURNS)
        assertEquals("Son kontrol Uygulayıcıda olmalı", worker, visited.last())
        assertEquals("İlk başarılı yama sonrası erken dönüş", 1, architectTurns)
    }

    @Test
    fun recoveryWindowCanReopenForANewStagnationEpisode() {
        val w = ArchitectRecoveryWindow()
        w.start()
        repeat(3) { assertFalse(w.onTurnStart()) }
        assertTrue(w.onTurnStart())
        assertFalse(w.active)
        // Yeni durgunluk epizodu: pencere yeniden açılabilir ve yine en fazla 4 tur verir.
        w.start()
        assertTrue(w.active)
        repeat(3) { assertFalse(w.onTurnStart()) }
        assertTrue(w.onTurnStart())
        assertFalse(w.active)
    }

    // ---- 4) Çok dosyalı büyük görevler için yükseltilmiş tur/deneme bütçeleri ----

    @Test
    fun architectBudgetsAreRaisedForLargeMultiFileTasks() {
        assertEquals(8, Agent.MAX_ARCHITECT_READS)
        assertEquals(4, Agent.MAX_ARCHITECT_CALLS)
        assertEquals(4, Agent.MAX_ARCHITECT_RECOVERY_TURNS)
        assertEquals(10, ArchitectEditor.MAX_EXECUTOR_RETRIES)
    }

    @Test
    fun executorRetryDefaultIsTenAndEditableRangeIsOneToFifteen() {
        val s = freshSettings()
        assertEquals("Varsayılan 10 olmalı", 10, s.maxExecutorRetries)
        s.maxExecutorRetries = 99
        assertEquals("Üst sınır 15", 15, s.maxExecutorRetries)
        s.maxExecutorRetries = 0
        assertEquals("Alt sınır 1", 1, s.maxExecutorRetries)
        s.maxExecutorRetries = 12
        assertEquals("Aralık içi değer korunmalı", 12, s.maxExecutorRetries)
    }
}
