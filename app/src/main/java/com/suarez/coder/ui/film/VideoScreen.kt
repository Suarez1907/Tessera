@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.execution.RunnerFilms
import com.suarez.coder.ui.FilmController
import com.suarez.coder.ui.FilmItem
import com.suarez.coder.ui.FilmWork
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraTypographyTokens

/** The Video tab: films out of words, made of code on the user's own server. */
@Composable
fun VideoScreen(
    films: FilmController,
    dockVisible: Boolean = true,
) {
    LaunchedEffect(Unit) { films.refresh() }
    val open = films.open
    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        if (open == null) {
            FilmHome(films, dockVisible)
        } else {
            BackHandler { films.open = null }
            FilmPage(films, open, onBack = { films.open = null })
        }
    }
}

@Composable
private fun FilmHome(
    films: FilmController,
    dockVisible: Boolean,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var pictures by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var wish by remember { mutableStateOf(FilmWish()) }
    var isStudioShown by remember { mutableStateOf(false) }
    val items = films.items
    LazyVerticalStaggeredGrid(
        columns = StaggeredGridCells.Adaptive(150.dp),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = if (dockVisible) 110.dp else 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalItemSpacing = 12.dp,
        modifier = Modifier.fillMaxSize().statusBarsPadding().imePadding().testTag("film_home"),
    ) {
        item(span = StaggeredGridItemSpan.FullLine) {
            Column(Modifier.padding(top = 12.dp, bottom = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Video", style = TesseraTypographyTokens.ScreenTitle, color = MaterialTheme.colorScheme.onSurface)
                Text("Anlat, Tessera yapsın: animasyon, gerçekçi sahne, tanıtım, konu anlatımı, veri videosu.", style = MaterialTheme.typography.bodyMedium, color = coder.muted)
            }
        }
        films.problem?.let { item(span = StaggeredGridItemSpan.FullLine) { Trouble(it) } }
        item(span = StaggeredGridItemSpan.FullLine) {
            TesseraSurfaceCard {
                FilmComposer(
                    text = text,
                    onText = { text = it },
                    pictures = pictures,
                    onPictures = { pictures = it },
                    placeholder = "Nasıl bir video olsun? Konuyu, kime olduğunu ve havasını yaz.",
                    sendLabel = "Videoyu yap",
                    onSend = {
                        films.make(text, wish, pictures)
                        text = ""
                        pictures = emptyList()
                    },
                    minLines = 3,
                ) {
                    FilmModelChoice(films.models)
                    FilmChoices(wish, onWish = { wish = it }) {
                        if (films.there?.hasFootage == true) FilmLookChoice(wish.copy(seconds = maxOf(wish.seconds, FilmWish.secondsIn(text))), films.canFilm()) { wish = wish.copy(look = it) }
                    }
                }
            }
        }
        item(span = StaggeredGridItemSpan.FullLine) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IDEAS.forEach { idea ->
                    Idea(idea) {
                        text = idea.words
                        wish = idea.wish
                    }
                }
            }
        }
        if (items.isNotEmpty()) {
            item(span = StaggeredGridItemSpan.FullLine) { Text("Videoların", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 6.dp)) }
        }
        items(items, key = { it.id }) { FilmCard(films, it, films.workOn(it.id)) { films.open = it.id } }
        films.there?.takeIf { it.isReady }?.let { studio ->
            item(span = StaggeredGridItemSpan.FullLine) { StudioRow(studio) { isStudioShown = true } }
        }
    }
    films.there?.takeIf { isStudioShown }?.let { StudioSheet(it) { isStudioShown = false } }
}

@Composable
private fun Trouble(text: String) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(coder.warn.copy(alpha = 0.12f)).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Outlined.ErrorOutline, null, tint = coder.warn, modifier = Modifier.size(20.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
    }
}

/** Something to begin with. */
internal class FilmIdea(
    val title: String,
    val about: String,
    val words: String,
    val wish: FilmWish,
)

@Composable
private fun Idea(
    idea: FilmIdea,
    onPick: () -> Unit,
) {
    Column(
        Modifier
            .width(168.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, coder.border, RoundedCornerShape(16.dp))
            .clickable(onClick = onPick)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(idea.title, style = MaterialTheme.typography.titleSmall, maxLines = 1)
        Text(idea.about, style = MaterialTheme.typography.bodySmall, color = coder.muted, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FilmCard(
    films: FilmController,
    item: FilmItem,
    work: FilmWork?,
    onOpen: () -> Unit,
) {
    val newest = item.film?.newest
    val poster = posterOf(films, item.id, newest?.n ?: 0)
    val aspect = item.film?.aspect ?: item.chat?.wish?.shape?.takeIf { it.width > 0 }?.let { it.width.toFloat() / it.height } ?: (16f / 9)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).clickable(onClick = onOpen).testTag("film_card")) {
        // A tall film would fill the screen alone; its card shows the middle of it.
        Box(Modifier.fillMaxWidth().aspectRatio(aspect.coerceAtLeast(MIN_ASPECT)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)), contentAlignment = Alignment.Center) {
            if (poster != null) {
                Image(poster, item.title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Icon(if (work != null) Icons.Outlined.AutoAwesome else Icons.Outlined.Movie, null, tint = coder.muted, modifier = Modifier.size(28.dp))
            }
            if (newest != null) {
                Text(
                    clock((newest.seconds * 1000).toInt()),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp).background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }
        if (work != null && work.percent >= 0) LinearProgressIndicator(progress = { work.percent / 100f }, modifier = Modifier.fillMaxWidth())
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (work != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.5.dp)
                    Text(work.step, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            } else {
                Text(stateOf(item), style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1)
            }
        }
    }
}

private fun stateOf(item: FilmItem): String {
    val versions = item.film?.versions.orEmpty()
    return when {
        versions.size > 1 -> "${versions.size} sürüm"
        versions.size == 1 -> if (item.film?.newest?.hasSound == true) "Sesli" else "Sessiz"
        else -> "Henüz video yok"
    }
}

@Composable
private fun StudioRow(
    studio: RunnerFilms,
    onOpen: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface).clickable(onClick = onOpen).padding(14.dp).testTag("film_studio_row"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Stüdyodaki araçlar ve beceriler", style = MaterialTheme.typography.titleSmall)
            Text("${studio.tools.size} araç, ${studio.skills.size} beceri. Tessera hangisi gerekiyorsa onu kullanır.", style = MaterialTheme.typography.bodySmall, color = coder.muted)
        }
        Icon(Icons.Outlined.ChevronRight, null, tint = coder.muted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StudioSheet(
    studio: RunnerFilms,
    onClose: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) { StudioParts(studio) }
}

@Composable
internal fun StudioParts(studio: RunnerFilms) {
    LazyColumn(Modifier.navigationBarsPadding(), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Text("Araçlar", style = MaterialTheme.typography.titleMedium) }
        items(studio.tools) { Part(it) }
        if (studio.skills.isNotEmpty()) {
            item {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("Beceriler", style = MaterialTheme.typography.titleMedium)
                    Text("Adını yazarsan Tessera onu kullanır, örneğin “anidoodle ile yap”.", style = MaterialTheme.typography.bodySmall, color = coder.muted)
                }
            }
            items(studio.skills) { Part(it) }
        }
    }
}

@Composable
private fun Part(part: RunnerFilms.Part) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(PART_NAMES[part.name] ?: part.name, style = MaterialTheme.typography.titleSmall)
        Text(part.about, style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
}

private const val MIN_ASPECT = 0.8f
private val PART_NAMES = mapOf("hyperframes" to "Film motoru", "manim" to "Manim", "music" to "Müzik", "sfx" to "Ses efektleri", "voice" to "Anlatıcılar")

internal val IDEAS =
    listOf(
        FilmIdea(
            "Konu anlatımı",
            "Bir konuyu çizimlerle ve sesle anlat",
            "Yağmurun nasıl oluştuğunu ilkokul çocuklarına sıcak bir dille, çizimlerle anlat.",
            FilmWish(sound = FilmWish.Sound.VOICE, seconds = 30),
        ),
        FilmIdea(
            "Uygulama tanıtımı",
            "Özelliklerini gösteren enerjik bir tanıtım",
            "Uygulamam için enerjik bir tanıtım videosu yap. Adı: … Ne işe yarar: … Öne çıkan üç özelliği: …",
            FilmWish(sound = FilmWish.Sound.MUSIC, seconds = 30),
        ),
        FilmIdea(
            "Reels / Shorts",
            "Dikey, hızlı, ilk saniyede yakalayan",
            "“Uykunu iyileştiren 3 küçük alışkanlık” konulu, ilk saniyede yakalayan dikey bir video yap.",
            FilmWish(FilmWish.Shape.TALL, 15, FilmWish.Sound.VOICE),
        ),
        FilmIdea(
            "Veri videosu",
            "Sayıları canlanan grafiklerle göster",
            "Şu sayıları canlanan bir grafikle anlat: 2022: 120, 2023: 185, 2024: 260, 2025: 410, 2026: 640. Konu: aylık kullanıcı sayımız (bin).",
            FilmWish(seconds = 15),
        ),
        FilmIdea(
            "Logo animasyonu",
            "Eklediğin logo canlansın",
            "Eklediğim logoyu kısa ve şık bir açılış animasyonuna çevir.",
            FilmWish(seconds = 6),
        ),
        FilmIdea(
            "3 boyutlu",
            "Işıklı, dönen bir sahne",
            "Karanlık bir stüdyoda yavaşça dönen, parçaları ayrılıp yeniden birleşen üç boyutlu bir kol saati göster.",
            FilmWish(seconds = 15, sound = FilmWish.Sound.MUSIC),
        ),
        FilmIdea(
            "Kısa hikâye",
            "Bir karakterin küçük macerası",
            "Yağmurda şemsiyesini arayan küçük bir robotun sıcak, konuşmasız hikâyesini anlat.",
            FilmWish(seconds = 30, sound = FilmWish.Sound.MUSIC),
        ),
        FilmIdea(
            "Matematik",
            "Bir ispatı adım adım çiz",
            "Pisagor teoremini kareleri kesip taşıyarak adım adım ispatla ve sesle anlat.",
            FilmWish(seconds = 30, sound = FilmWish.Sound.VOICE),
        ),
    )
