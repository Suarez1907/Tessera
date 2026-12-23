@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MergeType
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.diff.DiffFile
import com.suarez.coder.llm.Delivery
import com.suarez.coder.ui.DiffViewer
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.Plain
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraRadius
import com.suarez.coder.ui.theme.TesseraSurfaces
import kotlinx.coroutines.launch

private const val VISIBLE_FILES = 5
private const val VISIBLE_CHECKS = 3

internal enum class CiTone { GOOD, BAD, OPEN, NONE }

/** What the card says about the checks on GitHub, and how. */
internal fun ciWords(delivery: Delivery): Pair<String, CiTone> =
    when {
        delivery.merged -> "Birleştirildi" to CiTone.GOOD
        delivery.closed -> "Kapatıldı" to CiTone.NONE
        delivery.conflict -> "Çakışıyor" to CiTone.BAD
        delivery.ci == "GREEN" -> "CI geçti" to CiTone.GOOD
        delivery.ci == "FAILED" -> "CI geçmedi" to CiTone.BAD
        delivery.ci == "PENDING" || delivery.ci == "BACKGROUND" -> "CI çalışıyor" to CiTone.OPEN
        delivery.ci == "TIMEOUT" -> "CI hâlâ sürüyor" to CiTone.OPEN
        delivery.ci == "SKIPPED" -> "CI yok" to CiTone.NONE
        else -> "" to CiTone.NONE
    }

/** What merging means as the checks stand, and the word to agree with. */
internal fun mergeQuestion(delivery: Delivery): Pair<String, String> =
    when (ciWords(delivery).second) {
        CiTone.GOOD -> "Kontroller geçti. Değişiklikler hedef dala girer." to "Birleştir"
        CiTone.BAD -> "Kontroller geçmedi. Yine de birleştirirsen hata hedef dala girer." to "Yine de birleştir"
        CiTone.OPEN -> "Kontroller henüz bitmedi. Şimdi birleştirirsen sonuçları beklenmez." to "Beklemeden birleştir"
        CiTone.NONE -> "Bu PR için GitHub'da kontrol görünmüyor. Değişiklikler hedef dala girer." to "Birleştir"
    }

internal const val SOLVE_CONFLICT = "Çakışmayı çöz"

/** The next thing to say to the agent when the pull request cannot go in as it is: the words on the button, and the message. */
private fun nextWish(delivery: Delivery): Pair<String, String>? =
    when {
        !delivery.isOpen -> null
        delivery.conflict -> SOLVE_CONFLICT to "Çakışmayı çöz."
        delivery.ci == "FAILED" -> "Hatayı düzelt" to "CI neden geçmedi? Düzelt."
        else -> null
    }

internal const val FIND_WEAK_SPOT = "Açığını bul"

/** Asks for a test instead of an opinion: a model that only judges its own work finds it good, a test that fails does not. */
internal const val WEAK_SPOT_WISH = "Bu değişiklikte hatanın en olası olduğu yer neresi? Oraya hatayı ortaya çıkaracak bir test yaz ve çalıştır. Test bir hata bulursa düzelt."

/**
 * What a job delivered: the pull request with the state of its checks, the changed files and what was tested. Everything
 * that the user would open GitHub for starts here. Only the newest delivery of a pull request has the buttons.
 *
 * @param onRefresh asks GitHub how the pull request stands now
 * @param onSay sends a message of the user to the agent; null while it works
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeliveryCard(
    delivery: Delivery,
    newest: Boolean,
    loadDiff: suspend () -> List<DiffFile>,
    onRefresh: suspend () -> Delivery,
    onMerge: suspend () -> Unit,
    onSay: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDark.current
    val browser = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var diff by remember { mutableStateOf<List<DiffFile>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var asksMerge by remember { mutableStateOf(false) }

    fun work(
        name: String,
        action: suspend () -> Unit,
    ) {
        if (busy != null) return
        busy = name
        scope.launch {
            try {
                action()
            } finally {
                busy = null
            }
        }
    }

    diff?.let { files -> DiffViewer(files) { diff = null } }
    if (asksMerge) {
        MergeDialog(delivery, onDismiss = { asksMerge = false }) {
            asksMerge = false
            work("merge", onMerge)
        }
    }
    Surface(
        shape = TesseraRadius.MediumShape,
        color = TesseraSurfaces.card(isDark),
        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
        modifier = modifier.fillMaxWidth().testTag("delivery_card"),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.MergeType, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp))
                Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                    Text(
                        delivery.prNumber?.let { "PR #$it" } ?: "Değişiklikler",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    if (delivery.branch.isNotEmpty()) {
                        Text(delivery.branch, style = Mono.micro, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                CiBadge(delivery)
                if (newest && delivery.prUrl.isNotEmpty() && !delivery.merged) {
                    IconButton(onClick = { work("refresh") { onRefresh() } }, modifier = Modifier.size(36.dp).testTag("delivery_refresh")) {
                        if (busy == "refresh") Busy() else Icon(Icons.Outlined.Refresh, "Durumu yenile", tint = coder.muted, modifier = Modifier.size(17.dp))
                    }
                } else {
                    Box(Modifier.size(4.dp))
                }
            }
            if (delivery.files.isNotEmpty()) {
                HorizontalDivider(thickness = 0.5.dp, color = coder.border)
                Files(delivery) { work("diff") { diff = loadDiff().ifEmpty { null } } }
            }
            if (delivery.checks.isNotEmpty() || delivery.failingChecks.isNotEmpty()) {
                HorizontalDivider(thickness = 0.5.dp, color = coder.border)
                Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    delivery.failingChecks.take(VISIBLE_CHECKS).forEach { CheckRow(it, passed = false) }
                    delivery.checks.takeLast(VISIBLE_CHECKS).forEach { CheckRow(it.command, it.passed) }
                }
            }
            if (newest) {
                HorizontalDivider(thickness = 0.5.dp, color = coder.border)
                FlowRow(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { work("diff") { diff = loadDiff().ifEmpty { null } } }, contentPadding = BUTTON) {
                        if (busy == "diff") Busy() else Text("Değişiklikler", style = MaterialTheme.typography.labelLarge)
                    }
                    val wish = nextWish(delivery)
                    if (wish != null && onSay != null) {
                        Button(onClick = { onSay(wish.second) }, contentPadding = BUTTON, modifier = Modifier.testTag("delivery_wish")) {
                            Text(wish.first, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    if (wish == null && delivery.isOpen && onSay != null) {
                        OutlinedButton(onClick = { onSay(WEAK_SPOT_WISH) }, contentPadding = BUTTON, modifier = Modifier.testTag("delivery_weak_spot")) {
                            Text(FIND_WEAK_SPOT, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    if (delivery.prUrl.isNotEmpty()) {
                        if (delivery.isOpen && !delivery.conflict) MergeButton(ready = delivery.ci == "GREEN", busy = busy == "merge") {
                            // The card may be old. The question has to rest on how the pull request stands now.
                            work("merge") { asksMerge = onRefresh().let { it.isOpen && !it.conflict } }
                        }
                        TextButton(onClick = { runCatching { browser.openUri(delivery.prUrl) } }, contentPadding = BUTTON) {
                            Text("GitHub'da aç", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
    }
}

private val BUTTON = PaddingValues(horizontal = 14.dp, vertical = 6.dp)

@Composable
private fun Busy() = CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 2.dp)

/** Green checks make merging the next step, so only then the button stands out. */
@Composable
private fun MergeButton(
    ready: Boolean,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val label: @Composable () -> Unit = { if (busy) Busy() else Text("Birleştir", style = MaterialTheme.typography.labelLarge) }
    val tag = Modifier.testTag("delivery_merge")
    if (ready) {
        Button(onClick = onClick, contentPadding = BUTTON, modifier = tag) { label() }
    } else {
        OutlinedButton(onClick = onClick, contentPadding = BUTTON, modifier = tag) { label() }
    }
}

@Composable
private fun MergeDialog(
    delivery: Delivery,
    onDismiss: () -> Unit,
    onMerge: () -> Unit,
) {
    val (words, confirm) = mergeQuestion(delivery)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("PR #${delivery.prNumber ?: ""} birleştirilsin mi?") },
        text = { Text(words) },
        confirmButton = { TextButton(onClick = onMerge, modifier = Modifier.testTag("delivery_merge_confirm")) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } },
    )
}

@Composable
private fun CiBadge(delivery: Delivery) {
    val (words, tone) = ciWords(delivery)
    if (words.isEmpty()) return
    val color =
        when (tone) {
            CiTone.GOOD -> goodColor()
            CiTone.BAD -> coder.warn
            CiTone.OPEN -> coder.cacheMid
            CiTone.NONE -> coder.muted
        }
    Row(
        Modifier.clip(CircleShape).background(color.copy(alpha = 0.12f)).padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Dot(color)
        Text(words, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = color, maxLines = 1)
    }
}

@Composable
private fun Dot(color: Color) = Box(Modifier.size(6.dp).clip(CircleShape).background(color))

@Composable
private fun Files(
    delivery: Delivery,
    onClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        delivery.files.take(VISIBLE_FILES).forEach { file ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    pathTitle(file.path),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                LineCounts(file.added, file.removed)
            }
        }
        val rest = delivery.files.drop(VISIBLE_FILES)
        if (rest.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ve ${rest.size} dosya daha", style = MaterialTheme.typography.bodySmall, color = coder.muted, modifier = Modifier.weight(1f))
                LineCounts(rest.sumOf { it.added }, rest.sumOf { it.removed })
            }
        }
    }
}

@Composable
private fun CheckRow(
    text: String,
    passed: Boolean,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            if (passed) Icons.Rounded.CheckCircleOutline else Icons.Rounded.ErrorOutline,
            contentDescription = if (passed) "Geçti" else "Geçmedi",
            tint = if (passed) goodColor() else coder.warn,
            modifier = Modifier.size(15.dp),
        )
        Text(text, style = Plain.tiny, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
