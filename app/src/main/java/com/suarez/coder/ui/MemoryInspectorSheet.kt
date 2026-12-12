package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.data.Settings
import com.suarez.coder.memory.HybridMemoryStore
import com.suarez.coder.memory.HybridTokenizer
import com.suarez.coder.memory.MemoryEntry
import com.suarez.coder.memory.MemoryKind
import com.suarez.coder.memory.MemoryRuntime
import com.suarez.coder.memory.MemoryStatus

private val memInk @Composable get() = MaterialTheme.colorScheme.onSurface
private val memDim @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val memRule @Composable get() = MaterialTheme.colorScheme.outlineVariant

/** Monokrom, tabular (tnum) tek fontlu küçük metin stili. */
private fun mono(size: Int) = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = size.sp,
    fontFeatureSettings = "tnum",
)

private enum class MemFilter(val label: String) {
    ALL("Tümü"),
    DECISIONS("Kararlar"),
    TRAPS("Tuzaklar"),
    RULES("Kurallar"),
    OLD("Eski"),
}

private fun kindLabel(kind: MemoryKind): String = when (kind) {
    MemoryKind.ARCHITECTURAL_DECISION -> "KARAR"
    MemoryKind.BUG_TRAP_ROOT_CAUSE -> "TUZAK"
    MemoryKind.REPO_CONVENTION -> "KURAL"
    MemoryKind.USER_PREFERENCE -> "TERCİH"
}

/**
 * "Hafıza Denetleyici": yapay zekânın aktif repo hakkında tam olarak ne hatırladığını gösterir.
 * Tüm eylemler yereldir; hiçbir ağ çağrısı yapılmaz.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryInspectorSheet(repoKey: String, settings: Settings, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val store: HybridMemoryStore = remember { MemoryRuntime.store(context) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(MemFilter.ALL) }
    var version by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<MemoryEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var autoInject by remember { mutableStateOf(settings.autoInjectMemoryOnTurn0) }

    val rows = remember(repoKey, query, filter, version) {
        val all = store.entries(repoKey)
        val q = HybridTokenizer.tokens(query).toSet()
        val searched = if (q.isEmpty()) all else all.filter { e ->
            HybridTokenizer.tokens(
                e.title + " " + e.summary + " " + e.tags.joinToString(" ") + " " + e.relatedFiles.joinToString(" "),
            ).any { it in q }
        }
        searched.filter { e ->
            when (filter) {
                MemFilter.ALL -> e.status == MemoryStatus.ACTIVE
                MemFilter.DECISIONS -> e.status == MemoryStatus.ACTIVE && e.kind == MemoryKind.ARCHITECTURAL_DECISION
                MemFilter.TRAPS -> e.status == MemoryStatus.ACTIVE && e.kind == MemoryKind.BUG_TRAP_ROOT_CAUSE
                MemFilter.RULES -> e.status == MemoryStatus.ACTIVE &&
                    (e.kind == MemoryKind.REPO_CONVENTION || e.kind == MemoryKind.USER_PREFERENCE)
                MemFilter.OLD -> e.status != MemoryStatus.ACTIVE
            }
        }.sortedWith(compareBy({ it.status.ordinal }, { -it.createdAt }))
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.ui_hafiza_denetleyici), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = memInk)
                Spacer(Modifier.width(8.dp))
                Text("${rows.size}", style = mono(11), color = memDim)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, "Kapat", tint = memDim, modifier = Modifier.size(18.dp))
                }
            }
            Text(repoKey.ifBlank { "repo seçilmedi" }, style = mono(11), color = memDim)

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_turn_0_otomatik_hatirlatma), style = MaterialTheme.typography.bodyMedium, color = memInk)
                    Text(stringResource(R.string.ui_hafiza_yalnizca_ilk_kullanici_turuna_ekl),
                        style = MaterialTheme.typography.bodySmall, color = memDim)
                }
                TesseraFacetSwitch(
                    checked = autoInject,
                    onCheckedChange = {
                        autoInject = it
                        settings.autoInjectMemoryOnTurn0 = it
                        version++
                    },
                    activeColor = TesseraSpatialPalette.CockpitFg,
                    contentDescription = "İlk Turda Otomatik Hafıza Enjeksiyonu",
                )
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                placeholder = { Text(stringResource(R.string.ui_ara_sembol_dosya_karar), style = mono(11), color = memDim) },
                leadingIcon = { Icon(Icons.Outlined.Search, null, tint = memDim, modifier = Modifier.size(18.dp)) },
                textStyle = mono(12),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                MemFilter.entries.forEach { f ->
                    OutlinedButton(
                        onClick = { filter = f },
                        border = BorderStroke(1.dp, if (filter == f) memInk else memRule),
                    ) {
                        Text(
                            f.label,
                            style = mono(11),
                            color = if (filter == f) memInk else memDim,
                            maxLines = 1,
                        )
                    }
                }
            }

            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 460.dp)) {
                items(rows, key = { it.id }) { entry ->
                    MemoryCard(
                        entry = entry,
                        onEdit = { editing = entry },
                        onDelete = { store.delete(entry.id); version++ },
                        onRestore = { store.restore(entry.id); version++ },
                    )
                }
                if (rows.isEmpty()) {
                    item { Text(stringResource(R.string.ui_bu_filtrede_ani_yok), style = MaterialTheme.typography.bodySmall, color = memDim) }
                }
            }

            TextButton(onClick = { confirmClear = true }) {
                Text(stringResource(R.string.ui_repo_hafizasini_temizle), style = mono(11), color = memDim)
            }
        }
    }

    editing?.let { original ->
        var title by remember(original.id) { mutableStateOf(original.title) }
        var summary by remember(original.id) { mutableStateOf(original.summary) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(stringResource(R.string.ui_aniyi_duzenle)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(title, { title = it }, singleLine = true, label = { Text(stringResource(R.string.ui_baslik)) },
                        textStyle = mono(12), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(summary, { summary = it }, label = { Text(stringResource(R.string.ui_ozet)) },
                        textStyle = mono(12), modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.uif_en_fazla_karakter_ozet_kisaltilir, MemoryEntry.MAX_SUMMARY),
                        style = MaterialTheme.typography.bodySmall, color = memDim)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    store.update(original.id, title = title, summary = summary)
                    editing = null
                    version++
                }) { Text(stringResource(R.string.ui_kaydet)) }
            },
            dismissButton = { TextButton(onClick = { editing = null }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.ui_repo_hafizasi_silinsin_mi)) },
            text = { Text("${repoKey.ifBlank { "bu repo" }} için tüm anılar (superseded dahil) kalıcı olarak silinir.") },
            confirmButton = {
                TextButton(onClick = {
                    store.clearRepo(repoKey)
                    confirmClear = false
                    version++
                }) { Text(stringResource(R.string.ui_temizle)) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
}

@Composable
private fun MemoryCard(entry: MemoryEntry, onEdit: () -> Unit, onDelete: () -> Unit, onRestore: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, memRule),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(kindLabel(entry.kind), style = mono(11), color = memDim)
                Spacer(Modifier.width(8.dp))
                if (entry.status != MemoryStatus.ACTIVE) {
                    Text(entry.status.name, style = mono(10), color = memDim)
                    Spacer(Modifier.width(8.dp))
                }
                Spacer(Modifier.weight(1f))
                Text("×${entry.recallCount}", style = mono(11), color = memDim)
            }
            Text(entry.title, style = MaterialTheme.typography.bodyMedium, color = memInk)
            Text(entry.summary, style = MaterialTheme.typography.bodySmall, color = memDim)
            if (entry.relatedFiles.isNotEmpty()) {
                Text(
                    entry.relatedFiles.joinToString(" · "),
                    style = mono(10),
                    color = memDim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onEdit) { Text(stringResource(R.string.ui_duzenle), style = mono(11), color = memInk) }
                TextButton(onClick = onDelete) { Text(stringResource(R.string.ui_sil), style = mono(11), color = memDim) }
                if (entry.status != MemoryStatus.ACTIVE) {
                    TextButton(onClick = onRestore) { Text(stringResource(R.string.ui_geri_al), style = mono(11), color = memInk) }
                }
            }
        }
    }
}
