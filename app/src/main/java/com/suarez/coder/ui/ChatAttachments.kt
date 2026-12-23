@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.ui.motion.pressScale
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Üç sohbet yüzeyinde (Ana Sohbet, Konsey, Botlar) ortak ek + dışa aktarım yardımcıları.
 *
 * - Fotoğraf sınırı tek kaynaktan gelir: [ImagePrep.MAX_IMAGES] (10).
 * - Belge/metin/kod dosyaları [ChatViewModel.addDocuments] ile okunur; Konsey/Bot yüzeylerinde
 *   okunan metin besteciye eklenir (bkz. [rememberKonseyDocText] / Bot grup odası).
 * - Transcript paylaşımı Markdown dosyası olarak [FileProvider] üzerinden yapılır.
 */
object ChatTranscriptExporter {
    /** Genel metin/kod/belge seçicisinin kabul ettiği MIME desenleri. */
    val DOCUMENT_MIME_TYPES = arrayOf("text/*", "application/pdf", "application/json", "application/xml")

    /** Bir sohbeti temiz Markdown transcript'ine çevirir (birim test edilebilir, Android bağımlılığı yok). */
    fun formatMarkdown(
        title: String,
        messages: List<ChatMessage>,
    ): String {
        val sb = StringBuilder()
        sb.append("# ").append(title.ifBlank { "Sohbet" }).append("\n")
        for (msg in messages) {
            when (msg) {
                is ChatMessage.User -> {
                    sb.append("\n## Kullanıcı\n\n")
                    if (msg.text.isNotBlank()) sb.append(msg.text).append("\n")
                    if (msg.images.isNotEmpty()) {
                        sb.append("\n_").append(msg.images.size).append(" görsel eki_\n")
                    }
                }

                is ChatMessage.Assistant -> {
                    sb.append("\n## Asistan")
                    if (msg.model.isNotBlank()) sb.append(" (").append(msg.model).append(")")
                    sb.append("\n\n")
                    if (msg.text.isNotBlank()) sb.append(msg.text).append("\n")
                    msg.toolCalls.forEach { call ->
                        sb.append("\n- Araç çağrısı: `").append(call.name).append("`\n")
                    }
                }

                is ChatMessage.ToolResult -> {
                    sb.append("\n### Araç sonucu: ").append(msg.name).append("\n\n")
                    sb.append(msg.content).append("\n")
                }

                is ChatMessage.Notice -> {
                    sb.append("\n> ").append(msg.text.replace("\n", "\n> ")).append("\n")
                }

                is ChatMessage.ContextBlock -> {
                    sb.append("\n### Bağlam: ").append(msg.label).append("\n\n")
                    sb.append(msg.text).append("\n")
                }

                is ChatMessage.RouteInfo -> {
                    sb.append("\n> ℹ️ ").append(msg.text).append("\n")
                }

                is ChatMessage.Summary -> {
                    sb.append("\n### Özet\n\n").append(msg.text).append("\n")
                }

                is ChatMessage.UsageRecord, ChatMessage.CompactMark -> {
                    Unit
                }
            }
        }
        return sb.toString()
    }

    /** Konsey mesajlarını Markdown transcript'ine çevirir. */
    fun formatKonseyMarkdown(
        topic: String,
        lines: List<Pair<String, String>>,
    ): String {
        val sb = StringBuilder()
        sb.append("# Konsey\n\n")
        if (topic.isNotBlank()) sb.append("**Gündem:** ").append(topic).append("\n")
        for ((sender, text) in lines) {
            sb.append("\n## ").append(sender.ifBlank { "Konsey" }).append("\n\n")
            sb.append(text).append("\n")
        }
        return sb.toString()
    }

    /** Bot grup odası posta kutusunu Markdown transcript'ine çevirir. */
    fun formatBotRoomMarkdown(lines: List<Pair<String, String>>): String {
        val sb = StringBuilder()
        sb.append("# Bot Grup Odası\n")
        for ((sender, body) in lines) {
            sb.append("\n## ").append(sender.ifBlank { "Bot" }).append("\n\n")
            sb.append(body).append("\n")
        }
        return sb.toString()
    }

    fun shareTextFile(
        context: Context,
        fileName: String,
        markdown: String,
    ): String {
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, fileName)
        file.writeText(markdown)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send =
            Intent(Intent.ACTION_SEND)
                .setType("text/markdown")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, fileName)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(
            Intent.createChooser(send, fileName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return "Paylaşım menüsü açıldı."
    }

    fun timestampedFileName(prefix: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "$prefix-$stamp.md"
    }
}

/** Üç yüzeyde de aynı fotoğraf sınırını uygular; doluysa kullanıcıya bildirir. */
fun photoRoomMessage(currentCount: Int): String? =
    if (currentCount >= ImagePrep.MAX_IMAGES) "En fazla ${ImagePrep.MAX_IMAGES} görsel" else null

/**
 * Ortak ek çubuğu: fotoğraf seçici (en fazla [ImagePrep.MAX_IMAGES]), genel belge seçici ve
 * transcript paylaşım düğmesi. [onPhotos]/[onDocuments] yüzeyin kendi VM akışına bağlanır.
 */
@Composable
fun ChatAttachmentBar(
    photoCount: Int,
    hasTranscript: Boolean,
    onPhotos: (List<Uri>) -> Unit,
    onDocuments: (List<Uri>) -> Unit,
    onShareTranscript: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val photoPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImagePrep.MAX_IMAGES)) { uris ->
            if (uris.isNotEmpty()) onPhotos(uris)
        }
    val docPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) onDocuments(uris)
        }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        IconButton(
            onClick = {
                val msg = photoRoomMessage(photoCount)
                if (msg != null) {
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                } else {
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
            },
            modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false),
        ) {
            Icon(
                Icons.Outlined.Image,
                "Fotoğraf ekle (en fazla ${ImagePrep.MAX_IMAGES})",
                tint = coder.muted,
                modifier = Modifier.size(19.dp),
            )
        }
        IconButton(
            onClick = { docPicker.launch(ChatTranscriptExporter.DOCUMENT_MIME_TYPES) },
            modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false),
        ) {
            Icon(Icons.Outlined.AttachFile, "Dosya ekle", tint = coder.muted, modifier = Modifier.size(19.dp))
        }
        IconButton(
            onClick = onShareTranscript,
            enabled = hasTranscript,
            modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false),
        ) {
            Icon(
                Icons.Outlined.Share,
                "Sohbeti dosya olarak paylaş",
                tint = if (hasTranscript) coder.muted else coder.muted.copy(alpha = 0.4f),
                modifier = Modifier.size(19.dp),
            )
        }
        if (photoCount > 0) {
            Text(
                "$photoCount/${ImagePrep.MAX_IMAGES}",
                style = Plain.tiny,
                color = coder.muted,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

/** Eklenen belge adlarını besteci üzerinde küçük bir satır olarak gösterir. */
@Composable
fun ChatDocChips(
    names: List<String>,
    modifier: Modifier = Modifier,
    onRemove: (String) -> Unit = {},
) {
    if (names.isEmpty()) return
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        names.forEach { name ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Icon(Icons.Outlined.Description, null, tint = coder.muted, modifier = Modifier.size(14.dp))
                Text(name, style = Plain.tiny, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                Text(
                    "×",
                    color = coder.muted,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }
}
