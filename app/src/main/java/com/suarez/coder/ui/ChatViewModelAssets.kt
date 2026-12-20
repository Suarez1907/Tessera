package com.suarez.coder.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.suarez.coder.media.ImagePrep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** "Revize Et": the rendered preview goes into the image attachments, ready for a short instruction. */
fun ChatViewModel.attachPreview(file: File) {
    if (attachments.size >= ImagePrep.MAX_IMAGES) return
    viewModelScope.launch(Dispatchers.IO) {
        val path = runCatching { ImagePrep.prepare(getApplication(), android.net.Uri.fromFile(file)) }.getOrNull() ?: return@launch
        withContext(Dispatchers.Main) { attachments += path }
    }
}

/** Saves a cloud output to Downloads/Coder (Android 10+), else opens the share sheet. Returns a message. */
fun ChatViewModel.saveAsset(file: File): String {
    val ctx = getApplication<Application>()
    return try {
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val values =
                android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/Coder")
                }
            val uri =
                ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return shareAsset(file)
            ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            "İndirilenler/Coder klasörüne kaydedildi: ${file.name}"
        } else {
            shareAsset(file)
        }
    } catch (e: Exception) {
        "Kaydedilemedi: ${e.message}"
    }
}

fun ChatViewModel.shareAsset(file: File): String {
    val ctx = getApplication<Application>()
    val uri =
        androidx.core.content.FileProvider
            .getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
    val send =
        android.content
            .Intent(android.content.Intent.ACTION_SEND)
            .setType("application/octet-stream")
            .putExtra(android.content.Intent.EXTRA_STREAM, uri)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(
        android.content.Intent
            .createChooser(send, file.name)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    return "Paylaşım menüsü açıldı."
}

/** "/blender-3d rest": tells the agent to load that skill first. */
internal fun ChatViewModel.expandSkillCommand(text: String): String {
    val m = Regex("^/([a-z0-9][a-z0-9-]*)\\b\\s*(.*)$", RegexOption.DOT_MATCHES_ALL).find(text.trim()) ?: return text
    val name = m.groupValues[1]
    val skill = skills.firstOrNull { it.name == name && it.enabled } ?: return text
    return m.groupValues[2].ifBlank { skill.description } +
        "\n\n(Önce load_skill(\"$name\") ile \"$name\" yeteneğini yükle ve talimatlarına uy.)"
}
