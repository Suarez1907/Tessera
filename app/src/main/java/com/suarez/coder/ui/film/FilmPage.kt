@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.data.FilmChat
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.execution.RunnerFilms
import com.suarez.coder.ui.FilmController
import com.suarez.coder.ui.FilmWork
import com.suarez.coder.ui.MarkdownText
import com.suarez.coder.ui.chat.SightPicture
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/** One film: its player, its versions, and the talk in which it is made and changed. */
@Composable
internal fun FilmPage(
    films: FilmController,
    id: String,
    onBack: () -> Unit,
) {
    val item = films.item(id)
    val film = item?.film
    val work = films.workOn(id)
    val talk = item?.chat?.talk.orEmpty()
    var chosen by rememberSaveable(id) { mutableIntStateOf(0) }
    val version = film?.versions?.firstOrNull { it.n == chosen } ?: film?.newest
    var text by rememberSaveable(id) { mutableStateOf("") }
    var pictures by rememberSaveable(id) { mutableStateOf(emptyList<String>()) }
    var isLeaving by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    // A new version is what the user waits for, so it comes on screen by itself.
    LaunchedEffect(film?.newest?.n) { chosen = 0 }
    LaunchedEffect(talk.size) { if (talk.isNotEmpty() && work != null) list.animateScrollToItem(list.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1) }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding().testTag("film_page")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Videolara dön") }
            Text(item?.title ?: "Film", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconButton(onClick = { isLeaving = true }) { Icon(Icons.Outlined.DeleteOutline, "Videoyu sil", tint = coder.muted) }
        }
        LazyColumn(
            state = list,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            if (film != null && version != null) {
                item(key = "player") { Watch(films, film, version, onChoose = { chosen = it }) }
            }
            items(talk) { line ->
                if (line.fromUser) Said(line) else Told(line, onShow = if (line.version > 0 && film?.versions?.any { it.n == line.version } == true) ({ chosen = line.version }) else null)
            }
            if (films.canTryAgain(id)) item(key = "again") { OutlinedButton(onClick = { films.tryAgain(id) }, modifier = Modifier.testTag("film_again")) { Text("Yeniden dene") } }
            if (item?.chat?.wish?.look == FilmWish.Look.FLOW && work == null) {
                item(key = "clips") { FlowClips(films, id) }
            }
            if (work != null) item(key = "work") { Work(films, work, onStop = { films.stop(id) }) }
        }
        TesseraSurfaceCard(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            FilmComposer(
                text = text,
                onText = { text = it },
                pictures = pictures,
                onPictures = { pictures = it },
                placeholder = if (film == null && work != null) "Eklemek istediğin var mı?" else "Neyi değiştirelim?",
                sendLabel = "Gönder",
                onSend = {
                    films.say(id, text, pictures, from = if (version != null && version.n != film?.newest?.n) version.n else 0)
                    text = ""
                    pictures = emptyList()
                },
                // What is said during the work goes to the model that is at it.
            ) {
                if (work == null) {
                    FilmModelChoice(films.models)
                    val wish = item?.chat?.wish ?: FilmWish()
                    if (films.there?.hasFootage == true) FilmLookChoice(wish, films.canFilm()) { films.choose(id, it) }
                }
            }
        }
    }
    if (isLeaving) {
        AlertDialog(
            onDismissRequest = { isLeaving = false },
            title = { Text("Video silinsin mi?") },
            text = { Text("Bütün sürümleriyle sunucudan ve telefondan silinir. Galeriye kaydettiklerin kalır.") },
            confirmButton = {
                TextButton(onClick = {
                    isLeaving = false
                    films.delete(id)
                }) { Text("Sil", color = coder.warn) }
            },
            dismissButton = { TextButton(onClick = { isLeaving = false }) { Text("Vazgeç") } },
        )
    }
}

@Composable
private fun Watch(
    films: FilmController,
    film: RunnerFilms.Film,
    version: RunnerFilms.Version,
    onChoose: (Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var percent by remember(film.id, version.n) { mutableIntStateOf(-1) }
    var playback by remember(film.id, version.n) { mutableStateOf<FilmPlayback?>(null) }
    var file by remember(film.id, version.n) { mutableStateOf<File?>(null) }
    var fullFrom by remember(film.id, version.n) { mutableIntStateOf(-1) }

    /** Brings the file here first when it is not yet. */
    fun withFile(use: suspend (File) -> Unit) {
        if (percent >= 0) return
        scope.launch {
            percent = 0
            val here = runCatchingCancellable { films.video(film.id, version.n) { percent = it } }
            percent = -1
            here.onSuccess {
                file = it
                use(it)
            }.onFailure { Toast.makeText(context, "Video indirilemedi: ${it.message?.take(MAX_ERROR).orEmpty()}", Toast.LENGTH_LONG).show() }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            // A tall film leaves room for what is said below it.
            val height = minOf(maxWidth / film.aspect, (LocalConfiguration.current.screenHeightDp * MAX_SHARE).dp)
            val shape = Modifier.size(height * film.aspect, height).clip(RoundedCornerShape(16.dp))
            val now = playback
            if (now != null) {
                FilmPlayer(now, shape, onFull = {
                    fullFrom = now.positionMs
                    now.pause()
                })
            } else {
                Cover(films, film, version, percent, shape) { withFile { playback = FilmPlayback(it) } }
            }
        }
        if (film.versions.size > 1) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                film.versions.reversed().forEach { v ->
                    FilterChip(selected = v.n == version.n, onClick = { onChoose(v.n) }, label = { Text(if (v.n == film.newest?.n) "Sürüm ${v.n} (son)" else "Sürüm ${v.n}") })
                }
            }
            if (version.n != film.newest?.n) {
                Text("Yazarsan değişiklik bu sürümün üzerine yapılır.", style = MaterialTheme.typography.bodySmall, color = coder.muted)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action(Icons.Outlined.FileDownload, "Galeriye kaydet") { withFile { Toast.makeText(context, FilmFiles.keep(context, it, film.title), Toast.LENGTH_LONG).show() } }
            Action(Icons.Outlined.Share, "Paylaş") { withFile { FilmFiles.share(context, it, film.title) } }
        }
        Text(factsOf(film, version), style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
    val here = file
    if (fullFrom >= 0 && here != null) FullFilm(here, film.aspect, fullFrom) { fullFrom = -1 }
}

@Composable
private fun Action(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 14.dp)) {
        Icon(icon, null, modifier = Modifier.size(18.dp))
        Text(label, modifier = Modifier.padding(start = 8.dp))
    }
}

/** The picture of the film until it is played. */
@Composable
private fun Cover(
    films: FilmController,
    film: RunnerFilms.Film,
    version: RunnerFilms.Version,
    percent: Int,
    modifier: Modifier,
    onPlay: () -> Unit,
) {
    val poster = posterOf(films, film.id, version.n)
    Box(modifier.background(Color.Black).clickable(onClickLabel = "Oynat", onClick = onPlay).testTag("film_cover"), contentAlignment = Alignment.Center) {
        poster?.let { Image(it, film.title, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
        Box(Modifier.size(64.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape), contentAlignment = Alignment.Center) {
            if (percent >= 0) {
                CircularProgressIndicator(progress = { percent / 100f }, color = Color.White, trackColor = Color.White.copy(alpha = 0.25f), modifier = Modifier.size(44.dp))
            } else {
                Icon(Icons.Rounded.PlayArrow, "Oynat", tint = Color.White, modifier = Modifier.size(36.dp))
            }
        }
    }
}

@Composable
private fun Said(line: FilmChat.Line) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Column(Modifier.widthIn(max = 320.dp).clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)).padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(line.text, style = MaterialTheme.typography.bodyLarge)
            if (line.pictures.isNotEmpty()) Text("${line.pictures.size} görsel", style = MaterialTheme.typography.bodySmall, color = coder.muted)
        }
    }
}

@Composable
private fun Told(
    line: FilmChat.Line,
    /** Shows the version that came with it. */
    onShow: (() -> Unit)?,
) {
    if (line.isProblem) {
        Text(line.text, style = MaterialTheme.typography.bodyMedium, color = coder.warn)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        MarkdownText(line.text)
        if (onShow != null) TextButton(onClick = onShow, contentPadding = PaddingValues(0.dp)) { Text("Sürüm ${line.version} · göster") }
    }
}

/** What is being done now, with the latest frames. */
@Composable
private fun Work(
    films: FilmController,
    work: FilmWork,
    onStop: () -> Unit,
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(work.sinceMs) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    TesseraSurfaceCard(Modifier.testTag("film_work")) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Text(if (work.percent >= 0) "${work.step} · %${work.percent}" else work.step, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                Text(clock((nowMs - work.sinceMs).coerceAtLeast(0).toInt()), style = MaterialTheme.typography.labelMedium, color = coder.muted)
                TextButton(onClick = onStop) { Text("Durdur", color = coder.warn) }
            }
            if (work.percent >= 0) LinearProgressIndicator(progress = { work.percent / 100f }, modifier = Modifier.fillMaxWidth().height(4.dp))
            if (work.frames.isNotEmpty()) SightPicture(work.frames, films::frames, Modifier.fillMaxWidth(), maxHeight = FRAMES_HEIGHT)
        }
    }
}

private fun factsOf(
    film: RunnerFilms.Film,
    version: RunnerFilms.Version,
): String =
    listOfNotNull(
        clock((version.seconds * 1000).toInt()),
        "${film.width}×${film.height}",
        String.format(TURKISH, "%.1f MB", version.bytes / 1e6),
        if (version.hasSound) null else "sessiz",
        if (version.costUsd > 0) String.format(TURKISH, "%.2f $", version.costUsd) else null,
    ).joinToString(" · ")

private val TURKISH = java.util.Locale.forLanguageTag("tr")
private val FRAMES_HEIGHT = 320.dp
private const val MAX_SHARE = 0.55f
private const val MAX_ERROR = 160
