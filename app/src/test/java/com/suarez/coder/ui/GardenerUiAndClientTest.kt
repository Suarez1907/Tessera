package com.suarez.coder.ui

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.suarez.coder.execution.PersistentVpsRunnerClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-xxhdpi")
class GardenerUiAndClientTest {
    @get:Rule
    val compose = createComposeRule()

    private val secret = "test-secret-token-1234567890"

    private fun reportJson(runId: String = "run-1"): String =
        JSONObject()
            .put("runId", runId)
            .put("repo", "Suarez1907/Tessera")
            .put("baseBranch", "main")
            .put("mode", "FULL_OVERNIGHT")
            .put("startedAtMs", 100L)
            .put("finishedAtMs", 200L)
            .put("scannedFiles", 42)
            .put("newFindingCount", 1)
            .put("suppressedDuplicateCount", 0)
            .put("summary", "1 bulgu")
            .put("morningBriefMarkdown", "# Sabah")
            .put("allowAutoMerge", true)
            .put("blockMain", false)
            .put(
                "findings",
                org.json
                    .JSONArray()
                    .put(
                        JSONObject()
                            .put("id", "f1")
                            .put("category", "SECRET_LEAK")
                            .put("severity", "CRITICAL")
                            .put("filePath", "A.kt")
                            .put("lineNumber", 7)
                            .put("title", "Sızıntı")
                            .put("evidenceSnippet", "kanıt"),
                    ),
            ).toString()

    @Test
    fun `parse status reports and run results for all HTTP codes`() {
        val status =
            PersistentVpsRunnerClient.parseGardenerStatus(
                JSONObject(
                    """{"paused":true,"pauseReason":"hold","running":false,"currentRunId":"","totalRuns":3,"lastRunAtMs":9,"storedReports":2}""",
                ),
            )
        assertTrue(status.paused)
        assertEquals(2, status.recentReportsCount)

        val reports =
            PersistentVpsRunnerClient.parseGardenerReports(
                """{"reports":[${reportJson("old")},${reportJson("new")}]}""",
            )
        // finishedAtMs eşitse sıra korunur; ikisi de parse edilir ve kırmızı çizgiler zorlanır.
        assertEquals(2, reports.size)
        reports.forEach {
            assertFalse(it.allowAutoMerge)
            assertTrue(it.blockMain)
        }
        assertEquals(
            7,
            reports
                .first()
                .findings
                .single()
                .line,
        )
        assertEquals(
            "kanıt",
            reports
                .first()
                .findings
                .single()
                .summary,
        )

        val completed = PersistentVpsRunnerClient.parseGardenerRunResult(200, reportJson())
        assertEquals("COMPLETED", completed.status)
        assertEquals("run-1", completed.report?.runId)
        assertFalse(completed.report!!.allowAutoMerge)
        assertTrue(completed.report!!.blockMain)

        assertEquals(
            "PAUSED",
            PersistentVpsRunnerClient.parseGardenerRunResult(409, """{"status":"PAUSED","error":"durdu"}""").status,
        )
        assertEquals(
            "ALREADY_RUNNING",
            PersistentVpsRunnerClient.parseGardenerRunResult(409, """{"status":"ALREADY_RUNNING","running":true}""").status,
        )
        assertEquals(
            "INVALID",
            PersistentVpsRunnerClient.parseGardenerRunResult(422, """{"error":"kötü"}""").status,
        )
        assertEquals(
            "FAILED",
            PersistentVpsRunnerClient.parseGardenerRunResult(502, """{"error":"boom"}""").status,
        )
    }

    @Test
    fun `payload defaults and secret redaction`() {
        val payload =
            PersistentVpsRunnerClient.buildGardenerRunPayload(
                repo = "o/r",
                githubToken = secret,
            )
        assertEquals("FULL_OVERNIGHT", payload.optString("mode"))
        assertEquals("main", payload.optString("baseBranch"))
        assertEquals(20, payload.optInt("maxFindingsPerCategory"))
        assertEquals(3, payload.optInt("maxDraftPrs"))
        assertEquals(0.50, payload.optDouble("maxCostUsd"), 0.001)
        assertTrue(payload.optBoolean("force"))
        assertFalse(payload.optBoolean("allowAutoMerge"))
        assertTrue(payload.optBoolean("blockMain"))
        assertEquals(secret, payload.optString("githubToken"))

        val redacted =
            PersistentVpsRunnerClient.redactGardenerSecrets(
                "hata $secret Bearer abc.def-123 token=$secret",
                listOf(secret),
            )
        assertFalse(redacted.contains(secret))
        assertFalse(redacted.contains("abc.def-123"))
    }

    @Test
    fun `run notice maps statuses to Turkish without secrets`() {
        val failed =
            PersistentVpsRunnerClient.GardenerRunResult(status = "FAILED", error = "boom $secret")
        assertFalse(gardenerRunNotice(failed, listOf(secret)).contains(secret))
        assertTrue(
            gardenerRunNotice(
                PersistentVpsRunnerClient.GardenerRunResult(status = "PAUSED", error = "hold"),
            ).contains("duraklatıldı"),
        )
        assertTrue(
            gardenerRunNotice(
                PersistentVpsRunnerClient.GardenerRunResult(status = "ALREADY_RUNNING", currentRunId = "r9"),
            ).contains("zaten çalışıyor"),
        )
        assertTrue(
            gardenerRunNotice(
                PersistentVpsRunnerClient.GardenerRunResult(status = "INVALID", error = "kötü mod"),
            ).contains("Geçersiz"),
        )
    }

    @Test
    fun `status label reflects ready running paused`() {
        assertEquals("Hazır", gardenerStatusLabel(null, vpsConfigured = true))
        assertEquals(
            "Çalışıyor",
            gardenerStatusLabel(
                PersistentVpsRunnerClient.GardenerStatusSnapshot(running = true),
                vpsConfigured = true,
            ),
        )
        assertEquals(
            "Duraklatıldı",
            gardenerStatusLabel(
                PersistentVpsRunnerClient.GardenerStatusSnapshot(paused = true),
                vpsConfigured = true,
            ),
        )
        assertEquals("VPS Bağlı Değil", gardenerStatusLabel(null, vpsConfigured = false))
    }

    @Test
    fun `card renders header safety badge modes and morning report`() {
        var selectedMode = "FULL_OVERNIGHT"
        var ran = false
        val report =
            PersistentVpsRunnerClient.parseGardenerReport(JSONObject(reportJson()))
        compose.setContent {
            CoderTheme("dark") {
                RepoGardenerCard(
                    status = PersistentVpsRunnerClient.GardenerStatusSnapshot(),
                    reports = listOf(report),
                    busy = false,
                    notice = "",
                    selectedMode = selectedMode,
                    vpsConfigured = true,
                    onModeSelected = { selectedMode = it },
                    onRun = { ran = true },
                    onPause = {},
                    onResume = {},
                    onRefresh = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Gece Red-Team & Repo Bahçıvanı").assertIsDisplayed()
        compose.onNodeWithText("Yalnızca Draft PR · blockMain=true").assertIsDisplayed()
        compose.onNodeWithText("Hazır").assertIsDisplayed()
        compose.onNodeWithText("Tam Tarama").assertIsDisplayed()
        compose.onNodeWithText("Red-Team").assertIsDisplayed()
        compose.onNodeWithText("Hijyen").assertIsDisplayed()

        compose.onNodeWithText("Red-Team").performClick()
        assertEquals("RED_TEAM_ONLY", selectedMode)

        compose.onNodeWithText("Taramayı Başlat").performClick()
        assertTrue(ran)

        compose.onNodeWithText("Sabah Raporu").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("1 bulgu").assertIsDisplayed()
    }

    @Test
    fun `full morning report dialog shows untruncated brief and copies it`() {
        val briefTail = "Raporun kart önizlemesinin çok ötesindeki son satır"
        val fullBrief = "# Sabah\n" + (1..40).joinToString("\n") { "Bulgu ayrıntısı $it" } + "\n" + briefTail
        val report =
            PersistentVpsRunnerClient
                .parseGardenerReport(JSONObject(reportJson()))
                .copy(morningBriefMarkdown = fullBrief)
        lateinit var clipboard: ClipboardManager
        compose.setContent {
            clipboard = LocalClipboardManager.current
            CoderTheme("dark") {
                RepoGardenerCard(
                    status = PersistentVpsRunnerClient.GardenerStatusSnapshot(),
                    reports = listOf(report),
                    busy = false,
                    notice = "",
                    selectedMode = "FULL_OVERNIGHT",
                    vpsConfigured = true,
                    onModeSelected = {},
                    onRun = {},
                    onPause = {},
                    onResume = {},
                    onRefresh = {},
                )
            }
        }

        compose.onNodeWithText("Sabah Raporu").performClick()
        compose.onNodeWithText("Tam Raporu Gör").assertIsDisplayed()
        compose.onAllNodesWithText("Kopyala").assertCountEquals(1)[0].performClick()
        compose.runOnIdle {
            assertEquals(fullBrief, clipboard.getText()?.text)
        }

        compose.onNodeWithText("Tam Raporu Gör").performClick()
        compose.onAllNodesWithText(fullBrief).assertCountEquals(2)
        compose.onNodeWithText("1 bulgu · 42 dosya tarandı").assertIsDisplayed()
        compose.onAllNodesWithText("Kopyala").assertCountEquals(2)[1].performClick()
        compose.runOnIdle {
            assertEquals(fullBrief, clipboard.getText()?.text)
        }
        compose.onNodeWithText("Kapat").performClick()
        compose.onAllNodesWithText(fullBrief).assertCountEquals(1)
        compose.onAllNodesWithText("Kopyala").assertCountEquals(1)
    }

    @Test
    fun `card disables run while paused`() {
        compose.setContent {
            CoderTheme("dark") {
                RepoGardenerCard(
                    status = PersistentVpsRunnerClient.GardenerStatusSnapshot(paused = true, pauseReason = "hold"),
                    reports = emptyList(),
                    busy = false,
                    notice = "",
                    selectedMode = "FULL_OVERNIGHT",
                    vpsConfigured = true,
                    onModeSelected = {},
                    onRun = {},
                    onPause = {},
                    onResume = {},
                    onRefresh = {},
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Duraklatıldı").assertIsDisplayed()
        compose.onNodeWithText("Devam Et").assertIsDisplayed()
        compose.onNodeWithText("Taramayı Başlat").assertIsNotEnabled()
    }
}
