@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AspectRatio
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a film, or a change to one, is asked for in words. [choices] stand beside the button that sends it. */
@Composable
internal fun FilmComposer(
    text: String,
    onText: (String) -> Unit,
    pictures: List<String>,
    onPictures: (List<String>) -> Unit,
    placeholder: String,
    sendLabel: String,
    onSend: () -> Unit,
    modifier: Modifier = Modifier,
    minLines: Int = 1,
    choices: @Composable () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pick =
        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImagePrep.MAX_IMAGES)) { uris ->
            scope.launch {
                val ready = withContext(Dispatchers.IO) { uris.mapNotNull { runCatching { ImagePrep.prepare(context, it) }.getOrNull() } }
                onPictures((pictures + ready).take(ImagePrep.MAX_IMAGES))
            }
        }
    val isDark = LocalIsDark.current
    Column(modifier.fillMaxWidth()) {
        OutlinedTextField(
            value = text,
            onValueChange = onText,
            modifier = Modifier.fillMaxWidth().testTag("film_input"),
            placeholder = { Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = coder.muted) },
            textStyle = MaterialTheme.typography.bodyLarge,
            minLines = minLines,
            maxLines = MAX_LINES,
            colors =
                OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.Transparent,
                    unfocusedBorderColor = Color.Transparent,
                    focusedContainerColor = Color.Transparent,
                    unfocusedContainerColor = Color.Transparent,
                ),
        )
        if (pictures.isNotEmpty()) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 4.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pictures.forEach { path -> Attached(path) { onPictures(pictures - path) } }
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Icon(Icons.Outlined.Image, "Görsel ekle", tint = coder.muted, modifier = Modifier.size(20.dp))
            }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(end = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) { choices() }
            FilledIconButton(
                onClick = onSend,
                enabled = text.isNotBlank(),
                shape = CircleShape,
                colors =
                    IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (isDark) SapphirePalette.SapphireAccent else TesseraSpatialPalette.PrimaryBlue,
                        contentColor = if (isDark) SapphirePalette.Obsidian else Color.White,
                        disabledContainerColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.RecessedSurface,
                        disabledContentColor = coder.muted,
                    ),
                modifier = Modifier.size(40.dp).testTag("film_send"),
            ) { Icon(Icons.Rounded.ArrowUpward, sendLabel, modifier = Modifier.size(20.dp)) }
        }
    }
}

@Composable
private fun Attached(
    path: String,
    onRemove: () -> Unit,
) {
    val picture by produceState<ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = THUMB_SAMPLE })?.asImageBitmap() }
    }
    Box(Modifier.size(60.dp)) {
        picture?.let { Image(it, "Eklenen görsel", contentScale = ContentScale.Crop, modifier = Modifier.size(60.dp).clip(RoundedCornerShape(10.dp))) }
        Surface(onClick = onRemove, shape = CircleShape, color = Color.Black.copy(alpha = 0.6f), modifier = Modifier.align(Alignment.TopEnd).padding(3.dp).size(20.dp)) {
            Icon(Icons.Outlined.Close, "Görseli çıkar", tint = Color.White, modifier = Modifier.padding(3.dp))
        }
    }
}

/** Shape, length and sound of a new film. */
@Composable
internal fun FilmChoices(
    wish: FilmWish,
    onWish: (FilmWish) -> Unit,
) {
    Choice(Icons.Outlined.AspectRatio, "Biçim", SHAPES, wish.shape) { onWish(wish.copy(shape = it)) }
    Choice(Icons.Outlined.Schedule, "Süre", LENGTHS, wish.seconds) { onWish(wish.copy(seconds = it)) }
    Choice(Icons.Outlined.GraphicEq, "Ses", SOUNDS, wish.sound) { onWish(wish.copy(sound = it)) }
}

/** What is [chosen] out of [all]. The first one leaves it to Tessera, and then only the [name] stands there. */
@Composable
private fun <T> Choice(
    icon: ImageVector,
    name: String,
    all: List<Triple<T, String, String>>,
    chosen: T,
    onChoose: (T) -> Unit,
) {
    var isOpen by remember { mutableStateOf(false) }
    val isLeftOpen = all.first().first == chosen
    val tint = if (isLeftOpen) coder.muted else MaterialTheme.colorScheme.primary
    Box {
        Surface(
            onClick = { isOpen = true },
            shape = RoundedCornerShape(18.dp),
            color = if (isLeftOpen) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
            modifier = Modifier.testTag("film_choice_$name"),
        ) {
            Row(Modifier.padding(horizontal = 11.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Icon(icon, null, tint = tint, modifier = Modifier.size(16.dp))
                Text(if (isLeftOpen) name else all.first { it.first == chosen }.second, style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1)
            }
        }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            all.forEach { (value, label, about) ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(label, style = MaterialTheme.typography.bodyLarge, color = if (value == chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                            if (about.isNotEmpty()) Text(about, style = MaterialTheme.typography.bodySmall, color = coder.muted)
                        }
                    },
                    onClick = {
                        onChoose(value)
                        isOpen = false
                    },
                )
            }
        }
    }
}

private const val MAX_LINES = 8
private const val THUMB_SAMPLE = 6
private const val LEFT_OPEN = "Tessera seçsin"

private val SHAPES =
    listOf(
        Triple(FilmWish.Shape.OPEN, LEFT_OPEN, ""),
        Triple(FilmWish.Shape.WIDE, "Yatay", "16:9 · YouTube, sunum"),
        Triple(FilmWish.Shape.TALL, "Dikey", "9:16 · Reels, Shorts, TikTok"),
        Triple(FilmWish.Shape.SQUARE, "Kare", "1:1 · gönderi"),
    )
private val LENGTHS = listOf(Triple(0, LEFT_OPEN, "")) + listOf(6, 15, 30, 60, 90).map { Triple(it, "$it sn", "") }
private val SOUNDS =
    listOf(
        Triple(FilmWish.Sound.OPEN, LEFT_OPEN, ""),
        Triple(FilmWish.Sound.VOICE, "Anlatımlı", "Bir ses anlatır, altında müzik"),
        Triple(FilmWish.Sound.MUSIC, "Müzikli", "Müzik ve ses efektleri"),
        Triple(FilmWish.Sound.NONE, "Sessiz", ""),
    )
