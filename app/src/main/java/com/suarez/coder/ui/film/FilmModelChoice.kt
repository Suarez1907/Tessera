@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.film

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.FilmModels
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.shortModel

/** Says which model makes the next film, and opens the list to change it. */
@Composable
internal fun FilmModelChoice(models: FilmModels) {
    var isOpen by remember { mutableStateOf(false) }
    val isOwn = models.chosen != null
    val tint = if (isOwn) MaterialTheme.colorScheme.primary else coder.muted
    Surface(
        onClick = { isOpen = true },
        shape = RoundedCornerShape(18.dp),
        color = if (isOwn) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
        modifier = Modifier.testTag("film_choice_Model"),
    ) {
        Row(Modifier.padding(start = 11.dp, end = 7.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(Icons.Outlined.Memory, "Model", tint = tint, modifier = Modifier.size(16.dp))
            Text(shortModel(models.next.model), style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 140.dp))
            Icon(Icons.Rounded.ExpandMore, null, tint = tint, modifier = Modifier.size(16.dp))
        }
    }
    if (isOpen) FilmModelSheet(models) { isOpen = false }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilmModelSheet(
    models: FilmModels,
    onClose: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) { FilmModelList(models, onClose) }
}

@Composable
internal fun FilmModelList(
    models: FilmModels,
    onDone: () -> Unit,
) {
    var search by remember { mutableStateOf("") }
    val all = remember(search, models.chosen) { models.all(search) }
    LazyColumn(Modifier.navigationBarsPadding().testTag("film_models"), contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 24.dp)) {
        item {
            Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Videoyu hangi model yapsın?", style = MaterialTheme.typography.titleLarge)
                Text("Yalnızca videoları etkiler. Sohbetteki model aynı kalır.", style = MaterialTheme.typography.bodyMedium, color = coder.muted)
            }
        }
        item {
            Choice("Sohbetteki modelle aynı", "Şu an ${shortModel(models.chat.model)}", isChosen = models.chosen == null) {
                models.choose(null)
                onDone()
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = coder.border)
        }
        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, null, modifier = Modifier.size(18.dp)) },
                placeholder = { Text("Model ara") },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp).testTag("film_model_search"),
            )
        }
        if (all.isEmpty()) {
            item {
                Text(
                    if (search.isBlank()) "Henüz anahtarı girilmiş bir sağlayıcı yok. Ayarlar'dan ekleyebilirsin." else "Buna uyan model yok.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = coder.muted,
                    modifier = Modifier.padding(vertical = 12.dp),
                )
            }
        }
        items(all, key = { it.key }) { ref ->
            Choice(shortModel(ref.model), "${ref.provider.label} · ${models.priceOf(ref)}", isChosen = ref == models.chosen, note = if (FilmModels.isTried(ref)) "Videoda denendi, iyi sonuç verdi" else "") {
                models.choose(ref)
                onDone()
            }
        }
    }
}

@Composable
private fun Choice(
    name: String,
    about: String,
    isChosen: Boolean,
    note: String = "",
    onChoose: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onChoose).padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall, color = if (isChosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            Text(about, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = coder.cacheGood)
        }
        if (isChosen) Icon(Icons.Rounded.Check, "Seçili", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
    }
}
