package com.suarez.coder.ui

import android.content.Intent
import androidx.core.content.FileProvider
import com.suarez.coder.debug.DiagnosticsBundle
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds the diagnostics ZIP (measurements, no credentials) and opens the share sheet, so the data can be sent for
 * analysis. Runs on the caller's dispatcher: call it from IO.
 */
fun ChatViewModel.buildDiagnosticsBundle(): DiagnosticsBundle.Result {
    val app = getApplication<android.app.Application>()
    val all = settings.allForDiagnostics()
    val secrets = DiagnosticsBundle.secretValues(all)
    val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val out = File(File(app.cacheDir, "exports").apply { mkdirs() }, "tessera-tanilama-$stamp.zip")
    File(app.cacheDir, "exports").listFiles { f -> f.name.startsWith("tessera-tanilama-") && f != out }?.forEach { it.delete() }
    return DiagnosticsBundle.build(
        filesDir = app.filesDir,
        out = out,
        settings = DiagnosticsBundle.safeSettings(all, secrets),
        secrets = secrets,
        meta = JSONObject().put("appVersion", version).put("sdk", android.os.Build.VERSION.SDK_INT)
            .put("device", android.os.Build.MODEL),
        dbReader = { f -> com.suarez.coder.data.SqliteDocTable.open(f)?.readAll() },
        extras = diagnosticsExtras(),
    )
}

/** What lives outside the data folder: this app's own log and the VPS runner's state (autopilot, gardener, jobs). */
private fun ChatViewModel.diagnosticsExtras(): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    runCatching {
        val p = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "8000", "--pid=${android.os.Process.myPid()}")
            .redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
        out["logcat.txt"] = text
    }
    val base = settings.sandboxUrl.trim().trimEnd('/')
    if (base.startsWith("http")) {
        val token = settings.sandboxToken
        val http = com.suarez.coder.llm.Http.client.newBuilder()
            .callTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
        for ((name, path) in VPS_DIAGNOSTIC_ENDPOINTS) {
            val body = runCatching {
                val req = okhttp3.Request.Builder().url("$base$path").get()
                    .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
                    .build()
                http.newCall(req).execute().use { r -> "HTTP ${r.code}\n" + (r.body?.string().orEmpty()) }
            }.getOrElse { "erişilemedi: ${it.javaClass.simpleName}: ${it.message.orEmpty().take(200)}" }
            out["vps/$name.json"] = body
        }
    }
    return out
}

private val VPS_DIAGNOSTIC_ENDPOINTS = listOf(
    "jobs-health" to "/v2/jobs/health",
    "autopilot-status" to "/v2/autopilot/status",
    "gardener-status" to "/v2/gardener/status",
    "gardener-reports" to "/v2/gardener/reports",
    "ci-parity" to "/v2/jobs/ci-parity",
)

fun ChatViewModel.shareDiagnosticsBundle(result: DiagnosticsBundle.Result) {
    val app = getApplication<android.app.Application>()
    val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", result.file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/zip")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .putExtra(Intent.EXTRA_SUBJECT, result.file.name)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    app.startActivity(Intent.createChooser(send, result.file.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
