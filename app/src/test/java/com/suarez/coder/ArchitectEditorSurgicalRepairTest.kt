package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.AgentUi
import com.suarez.coder.agent.ArchitectEditor
import com.suarez.coder.agent.ParsedPlan
import com.suarez.coder.agent.PlanFile
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.tools.GitHub
import com.suarez.coder.tools.ToolException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Artımlı Cerrahi Onarım (Incremental Surgical Repair):
 * 1) Çok-dosyalı değişiklik setinde VpsFastCompile / CrossModelDiffVerifier kapısı yalnızca 1-2 dosyada
 *    hata verirse sağlam dosyaların yamaları bellekte korunur (preservedChanges) ve onarım çağrısı
 *    yalnızca hatalı dosya odaklı, ±80 satır penceresiyle yapılır.
 * 2) Dosya yolu içermeyen genel/çapraz hata mevcut tam-deneme fallback'ine düşer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArchitectEditorSurgicalRepairTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun settings(ctx: android.content.Context, world: FakeWorld): Settings =
        Settings(ctx).apply {
            githubToken = "gh-tok"
            deepseekKey = "ds-key"
            deepseekBaseUrl = world.url()
            provider = Provider.DEEPSEEK
            architectModel = "deepseek/deepseek-v4-pro"
            editorModel = "deepseek/deepseek-chat"
            defaultRepo = world.repo
            quickCheck = false
            selfReview = false
            supplyChainCheck = false
            architecturalImmunityEnabled = false
            differentialVerifyEnabled = false
            autoRetryFailedSubtask = false
            executionBackend = "github"
            failover = false
            tournamentEnabled = false
            modelPresetsEnabled = false
            adaptiveBudget = false
            checkpoints = false
            autoApprove = true
        }

    private val ui = object : AgentUi {
        override fun update() {}
        override suspend fun confirm(title: String, body: String, okText: String, cancelText: String) = true
    }

    /** 300 satırlık FileB.kt: hata satırı 120'de; ±80 penceresi 40-200 arasını kapsamalı. */
    private val fileB = (1..300).joinToString("\n") { i -> if (i == 120) "val b = 0" else "// filler line $i" } + "\n"

    private fun plan(world: FakeWorld) = ParsedPlan(
        repo = world.repo, branch = "feat/x", base = null, message = "üç dosyalı değişiklik", notes = "",
        files = listOf(
            PlanFile("FileA.kt", "modify", "a değerini 10 yap"),
            PlanFile("FileB.kt", "modify", "b değerini güncelle"),
            PlanFile("FileC.kt", "modify", "c değerini 10 yap"),
        ),
    )

    @Test
    fun singleFileCompileError_preservesHealthyPatchesAndRepairsOnlyFailingFile() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("FileA.kt" to "val a = 1\n", "FileB.kt" to fileB, "FileC.kt" to "val c = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val agent = Agent(settings(ctx, world), tmp.newFolder("surgical"))

            val initialCalls = CopyOnWriteArrayList<JSONObject>()
            val repairCalls = CopyOnWriteArrayList<JSONObject>()
            world.fallback = { req ->
                val user = FakeWorld.userTexts(req).joinToString("\n")
                if (user.contains("SURGICAL REPAIR")) {
                    repairCalls += req
                    FakeWorld.reply(FakeWorld.diff("FileB.kt", "val b = 1", "val b = 2"))
                } else {
                    initialCalls += req
                    FakeWorld.reply(
                        FakeWorld.diff("FileA.kt", "val a = 1", "val a = 10") + "\n\n" +
                            FakeWorld.diff("FileB.kt", "val b = 0", "val b = 1") + "\n\n" +
                            FakeWorld.diff("FileC.kt", "val c = 1", "val c = 10"),
                    )
                }
            }

            // Kapı (VpsFastCompile): ilk turda yalnızca FileB.kt:120'de KotlinCompileError; ikinci turda geçer.
            var gateCalls = 0
            var secondPass: List<Triple<String, String?, String?>> = emptyList()
            agent.tools.preCommit = { _, _, changes ->
                gateCalls++
                if (gateCalls == 1) {
                    throw ToolException("VpsFastCompile KotlinCompileError: e: file:///work/repo/FileB.kt:120:5 unresolved reference 'foo'")
                }
                secondPass = changes
            }

            val history = mutableListOf<ChatMessage>()
            val outcome = ArchitectEditor(agent).implement(history, ui, plan(world))

            assertTrue("Cerrahi onarım sonrası commit başarılı olmalı: ${outcome.text}", outcome.ok)
            assertEquals("Kapı tam 2 kez çalışmalı (ilk hata + onarım sonrası)", 2, gateCalls)

            // Sağlam dosyaların yamaları korundu: ikinci kapı turunda A ve C ilk yamayla aynı.
            val byPath = secondPass.associateBy { it.first }
            assertEquals("val a = 10\n", byPath.getValue("FileA.kt").third)
            assertEquals("val c = 10\n", byPath.getValue("FileC.kt").third)
            assertTrue("FileB düzeltilmiş olmalı", byPath.getValue("FileB.kt").third!!.contains("val b = 2"))
            assertEquals(3, secondPass.size)

            // Onarım çağrısı yalnızca FileB odaklı: tek istek, diğer dosyalar ve eski dev diff'ler yok.
            assertEquals("Yalnızca 1 cerrahi onarım çağrısı olmalı", 1, repairCalls.size)
            val repairUser = FakeWorld.userTexts(repairCalls.single()).joinToString("\n")
            assertTrue(repairUser.contains("FileB.kt"))
            assertFalse("FileA.kt cerrahi istemde olmamalı", repairUser.contains("FileA.kt"))
            assertFalse("FileC.kt cerrahi istemde olmamalı", repairUser.contains("FileC.kt"))
            assertFalse("Önceki başarısız diff tekrar yapıştırılmamalı", repairUser.contains("<<<<<<< SEARCH"))
            assertTrue("Kesin hata raporu gönderilmeli", repairUser.contains("unresolved reference 'foo'"))
            // ±80 satır penceresi: 40-200 arası var, 1 ve 300 yok (token + KV-cache koruması).
            assertTrue(repairUser.contains("val b = 1"))
            assertTrue(repairUser.contains("// filler line 40"))
            assertTrue(repairUser.contains("// filler line 200"))
            assertFalse("Pencere dışı baş kısım gönderilmemeli", repairUser.contains("// filler line 1\n"))
            assertFalse("Pencere dışı kuyruk gönderilmemeli", repairUser.contains("// filler line 300"))
            assertTrue("İlk deneme tam planla yapılmış olmalı", initialCalls.isNotEmpty())
            assertTrue(world.branches.containsKey("feat/x"))
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    @Test
    fun genericErrorWithoutFilePath_fallsBackToFullAttemptFlow() = runBlocking {
        val savedApi = GitHub.API
        val world = FakeWorld(files = mapOf("FileA.kt" to "val a = 1\n", "FileB.kt" to fileB, "FileC.kt" to "val c = 1\n")).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
            val agent = Agent(settings(ctx, world), tmp.newFolder("surgical-fallback"))

            val surgicalCalls = CopyOnWriteArrayList<JSONObject>()
            world.fallback = { req ->
                val user = FakeWorld.userTexts(req).joinToString("\n")
                if (user.contains("SURGICAL REPAIR")) surgicalCalls += req
                FakeWorld.reply(
                    FakeWorld.diff("FileA.kt", "val a = 1", "val a = 10") + "\n\n" +
                        FakeWorld.diff("FileB.kt", "val b = 0", "val b = 1") + "\n\n" +
                        FakeWorld.diff("FileC.kt", "val c = 1", "val c = 10"),
                )
            }

            var gateCalls = 0
            agent.tools.preCommit = { _, _, _ ->
                gateCalls++
                throw ToolException("VpsFastCompile: genel derleme hatası, dosya yolu içermiyor")
            }

            val outcome = ArchitectEditor(agent).implement(mutableListOf(), ui, plan(world))

            assertFalse(outcome.ok)
            assertTrue("Tam-deneme fallback'i repairable kalmalı", outcome.repairable)
            assertTrue(outcome.text.contains("Commit denetimi değişikliği durdurdu"))
            assertEquals("Genel hatada kapı bir kez çalışır, cerrahi tur yok", 1, gateCalls)
            assertTrue("Dosya yolu yokken cerrahi onarım çağrısı yapılmamalı", surgicalCalls.isEmpty())
            assertFalse("Commit yapılmamalı", world.branches.containsKey("feat/x"))
        } finally {
            GitHub.API = savedApi
            world.shutdown()
        }
    }

    // ---- Saf yardımcılar: hata raporundan dosya çıkarma ve pencere ----

    @Test
    fun failingFilesFromReport_matchesFullPathBasenameAndLine() {
        val known = listOf("app/src/main/java/x/SettingsScreen.kt", "app/src/main/java/x/FileB.kt", "Other.kt")
        val full = ArchitectEditor.failingFilesFromReport(
            "e: file:///home/runner/work/repo/app/src/main/java/x/SettingsScreen.kt:452:13 unresolved reference", known,
        )
        assertEquals(mapOf("app/src/main/java/x/SettingsScreen.kt" to 452), full)
        val base = ArchitectEditor.failingFilesFromReport("KotlinCompileError FileB.kt:120: unresolved reference", known)
        assertEquals(mapOf("app/src/main/java/x/FileB.kt" to 120), base)
        // Çalışma setinde olmayan dosya yok sayılır; genel hata boş döner (tam-deneme fallback'i).
        assertTrue(ArchitectEditor.failingFilesFromReport("e: /elsewhere/Unrelated.kt:9 boom", known).isEmpty())
        assertTrue(ArchitectEditor.failingFilesFromReport("genel derleme hatası, dosya yolu yok", known).isEmpty())
    }

    @Test
    fun surgicalRepairPrompt_sendsOnlyErrorSummaryAndWindow() {
        val prompt = ArchitectEditor.surgicalRepairPrompt(
            "KotlinCompileError FileB.kt:120: unresolved reference",
            mapOf("FileB.kt" to 120),
            mapOf("FileB.kt" to fileB, "FileA.kt" to "val a = 10\n"),
        )
        assertTrue(prompt.contains("ERROR REPORT"))
        assertTrue(prompt.contains("val b = 0"))
        assertFalse(prompt.contains("// filler line 1\n"))
        assertFalse(prompt.contains("// filler line 300"))
        assertFalse("Sağlam dosya içeriği gönderilmemeli", prompt.contains("val a = 10"))
        assertEquals(80, ArchitectEditor.SURGICAL_WINDOW_LINES)
    }

    @Test
    fun surgicalRepairPrompt_sendsStructuredDiagnosticsNotRawLog() {
        val report = "> Task :app:compileDebugKotlin\ne: file:///w/FileB.kt:120:5 Unresolved reference: zed\nBUILD FAILED in 3s"
        val prompt = ArchitectEditor.surgicalRepairPrompt(report, mapOf("FileB.kt" to 120), mapOf("FileB.kt" to fileB))
        assertTrue(prompt, prompt.contains("FileB.kt:120:5 error: Unresolved reference: zed"))
        assertTrue(prompt.contains("120: val b = 0  <-- hata"))
        assertFalse(prompt, prompt.contains("BUILD FAILED"))
        assertFalse(prompt, prompt.contains("> Task"))
        assertFalse("Minimal slice replaces the ±80 window", prompt.contains("(lines "))
        assertFalse(prompt.contains("// filler line 1\n"))
    }
}
