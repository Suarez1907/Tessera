package com.suarez.coder.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.data.Settings
import com.suarez.coder.util.runCatchingCancellable
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tier-0 local model import. The document picker returns a content:// URI, not a file path: the model is copied
 * into the app's own folder and LiteRT opens that real path.
 */
class EdgeModelController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val refreshSettings: () -> Unit,
) {
    var notice by mutableStateOf<String?>(null)
        private set

    fun importTier0(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            val name =
                runCatchingCancellable {
                    app.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull()?.substringAfterLast('/')?.replace(Regex("[^A-Za-z0-9._-]"), "_").orEmpty()
            val msg = copyModel(uri, name)
            withContext(Dispatchers.Main) {
                notice = msg
                refreshSettings()
            }
        }
    }

    private fun copyModel(uri: Uri, name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in SUPPORTED) return "Desteklenmeyen model dosyası: '$name'. .litertlm veya .task seçin."
        val dir = File(app.filesDir, "edge").apply { mkdirs() }
        val target = File(dir, name)
        val tmp = File(dir, "$name.part")
        val copied =
            runCatching {
                app.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                } ?: error("dosya açılamadı")
                if (target.exists()) target.delete()
                check(tmp.renameTo(target)) { "dosya taşınamadı" }
            }
        return if (copied.isSuccess) {
            settings.tier0ModelPath = target.absolutePath
            "Tier-0 modeli yüklendi: $name (${target.length() / (1024 * 1024)} MB)"
        } else {
            tmp.delete()
            "Tier-0 modeli kopyalanamadı: ${copied.exceptionOrNull()?.message?.take(120)}"
        }
    }

    private companion object {
        val SUPPORTED = setOf("litertlm", "task")
    }
}
