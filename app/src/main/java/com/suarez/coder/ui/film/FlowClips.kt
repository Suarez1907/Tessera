@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.FilmController
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.TesseraSurfaceCard
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.IOException

/** Takes the clips that the user made in Google Flow, and has them joined. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FlowClips(
    films: FilmController,
    id: String,
) {
    val context = LocalContext.current
    LaunchedEffect(id) { films.askForClips(id) }
    val clips = films.clipsOf(id)
    val underway = films.clipsUnderway(id)
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_AT_ONCE)) { uris ->
            films.addClips(id, uris.map { ClipBody(context.contentResolver, it) })
        }
    TesseraSurfaceCard(Modifier.testTag("film_clips")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Flow'da çektiğin klipler", style = MaterialTheme.typography.titleSmall)
            Text(
                if (clips.isEmpty()) "Çekim listesindeki istemleri Flow'a kopyala. Bitenleri indirip buraya film sırasıyla ekle." else "Bu sırayla birleşir. Yanlış olanı çıkarıp yeniden ekleyebilirsin.",
                style = MaterialTheme.typography.bodySmall,
                color = coder.muted,
            )
            if (clips.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    clips.forEachIndexed { i, name ->
                        InputChip(
                            selected = false,
                            onClick = { films.removeClip(id, name) },
                            label = { Text("${i + 1}. klip") },
                            trailingIcon = { Icon(Icons.Outlined.Close, "${i + 1}. klibi çıkar", modifier = Modifier.size(16.dp)) },
                        )
                    }
                }
            }
            films.clipTrouble(id)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = coder.warn) }
            if (underway > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("$underway klip gönderiliyor", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (clips.isNotEmpty()) Button(onClick = { films.say(id, JOIN) }, modifier = Modifier.testTag("film_join")) { Text("Filmi birleştir") }
                    OutlinedButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) }, modifier = Modifier.testTag("film_add_clips")) { Text("Klip ekle") }
                    TextButton(onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(FLOW))) } }) { Text("Flow'u aç") }
                }
            }
        }
    }
}

/** A video of the phone, read while it is sent. */
private class ClipBody(
    private val resolver: ContentResolver,
    private val uri: Uri,
) : RequestBody() {
    override fun contentType(): MediaType? = (resolver.getType(uri) ?: "video/mp4").toMediaTypeOrNull()

    override fun contentLength(): Long = runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1

    override fun writeTo(sink: BufferedSink) {
        val from = resolver.openInputStream(uri) ?: throw IOException("video okunamadı")
        from.source().use { sink.writeAll(it) }
    }
}

private const val MAX_AT_ONCE = 20
private const val JOIN = "Klipler hazır, bu sırayla birleştir ve filmi tamamla."
private const val FLOW = "https://flow.google.com/"
