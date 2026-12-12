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
    )
}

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
