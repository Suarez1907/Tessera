package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.PersistentVpsRunnerClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Overnight Red-Team & Repo Gardener on the VPS: status, recent reports, run / pause / resume.
 * Without a VPS every action returns quietly with a short notice; nothing blocks startup.
 */
class GardenerController(
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val client: () -> PersistentVpsRunnerClient?,
    private val repo: () -> String,
) {
    var status by mutableStateOf<PersistentVpsRunnerClient.GardenerStatusSnapshot?>(null)
        private set
    var reports by mutableStateOf<List<PersistentVpsRunnerClient.GardenerReportSnapshot>>(emptyList())
        private set
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf("")
        private set
    var mode by mutableStateOf("FULL_OVERNIGHT")

    private fun secrets(): List<String> = listOf(settings.githubToken, settings.sandboxToken).filter { it.isNotBlank() }

    private fun baseBranch(): String = VpsBaseBranchResolver.resolve(settings.contextRef, settings.defaultBranch, null)

    /** Refreshes status and the latest reports in the background. */
    fun refresh() {
        val c = client() ?: return
        if (busy) return
        scope.launch(Dispatchers.IO) {
            val s = runCatching { c.getGardenerStatus() }.getOrNull()
            val r = runCatching { c.getGardenerReports(5) }.getOrDefault(emptyList())
            withContext(Dispatchers.Main) {
                if (s != null) status = s
                if (r.isNotEmpty()) reports = r
            }
        }
    }

    /** Starts a scan in the selected mode; 409/422/502 results become a short notice. */
    fun runNow() {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        val target = repo().trim()
        if (target.isBlank()) {
            notice = "Aktif repo seçili değil."
            return
        }
        if (busy) return
        busy = true
        notice = ""
        scope.launch(Dispatchers.IO) {
            val result =
                runCatching {
                    c.runGardener(
                        repo = target,
                        baseBranch = baseBranch(),
                        mode = mode,
                        githubToken = settings.githubToken.trim().takeIf { it.isNotBlank() },
                        force = true,
                    )
                }.getOrElse {
                    PersistentVpsRunnerClient.GardenerRunResult(
                        status = "FAILED",
                        error = "VPS'e ulaşılamadı. Bağlantıyı kontrol edip tekrar deneyin.",
                    )
                }
            val text = gardenerRunNotice(result, secrets())
            withContext(Dispatchers.Main) {
                busy = false
                notice = text
                result.report?.let { report ->
                    reports = listOf(report) + reports.filter { it.runId != report.runId }
                }
            }
            refresh()
        }
    }

    fun pause(reason: String = "Kokpit kill-switch") =
        toggle({ it.pauseGardener(reason) }, "Gardener duraklatıldı.", "Gardener duraklatılamadı.")

    fun resume() = toggle({ it.resumeGardener() }, "Gardener devam ediyor.", "Gardener devam ettirilemedi.")

    private fun toggle(call: suspend (PersistentVpsRunnerClient) -> Boolean, ok: String, failed: String) {
        val c = client()
        if (c == null) {
            notice = "VPS bağlı değil."
            return
        }
        if (busy) return
        busy = true
        scope.launch(Dispatchers.IO) {
            val done = runCatching { call(c) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                busy = false
                notice = if (done) ok else failed
            }
            refresh()
        }
    }
}
