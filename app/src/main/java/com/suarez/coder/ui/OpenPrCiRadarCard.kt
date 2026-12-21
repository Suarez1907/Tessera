package com.suarez.coder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.SapphirePalette

/**
 * Canlı açık-PR + CI radarı (Kokpit ve Botlar). Yalnızca okur: birleştirme her zaman manueldir
 * (allowAutoMerge=false) ve kart yalnızca GitHub'a bağlantı verir. Kırmızı CI'li PR için
 * @kodcu, PR'ın head dalında sıraya alınabilir.
 */
@Composable
fun OpenPrCiRadarCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val state = vm.openPrRadar
    val pulls = state.pulls
    val message = state.message
    val uriHandler = LocalUriHandler.current
    var actionNote by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        if (state.updatedAt == 0L && !state.loading) vm.refreshOpenPrRadar()
    }

    TesseraSurfaceCard(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Açık PR · CI Radarı", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    if (state.repo.isNotBlank()) {
                        Text(state.repo, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = SapphirePalette.TextSecondary)
                    }
                }
                OutlinedButton(onClick = { vm.refreshOpenPrRadar() }, enabled = !state.loading) {
                    Text(if (state.loading) "Yükleniyor…" else "Yenile", fontSize = 12.sp)
                }
            }
            if (message.isNotBlank()) {
                Text(message, fontSize = 12.sp, color = SapphirePalette.TextSecondary)
            }
            pulls.forEach { pr ->
                PrRadarRow(
                    pr = pr,
                    onOpen = { if (pr.htmlUrl.isNotBlank()) uriHandler.openUri(pr.htmlUrl) },
                    onQueueKodcu = { actionNote = vm.queueKodcuForFailingPr(pr) },
                )
            }
            if (actionNote.isNotBlank()) {
                Text(actionNote, fontSize = 11.sp, color = SapphirePalette.EmeraldLive)
            }
            Text(
                "Birleştirme manuel: allowAutoMerge=false · kart yalnızca GitHub'a bağlanır.",
                fontSize = 10.sp,
                color = SapphirePalette.TextSecondary,
            )
        }
    }
}

@Composable
private fun PrRadarRow(
    pr: OpenPullRequestWithChecks,
    onOpen: () -> Unit,
    onQueueKodcu: () -> Unit,
) {
    val (dot, label) = when (pr.ciStatus) {
        PullRequestCiStatus.SUCCESS -> SapphirePalette.EmeraldLive to "Yeşil"
        PullRequestCiStatus.FAILURE -> Color(0xFFF87171) to "Kırmızı"
        PullRequestCiStatus.PENDING -> SapphirePalette.ChampagneGold to "Sürüyor"
        PullRequestCiStatus.UNKNOWN -> SapphirePalette.TextSecondary to "Bilinmiyor"
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.size(8.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(8.dp))
            Text(
                "#${pr.number} ${pr.title}" + if (pr.draft) " · taslak" else "",
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(label, fontSize = 11.sp, color = dot)
        }
        Text(pr.headBranch, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = SapphirePalette.TextSecondary)
        if (pr.failingChecks.isNotEmpty()) {
            Text("Başarısız: ${pr.failingChecks.joinToString(", ")}", fontSize = 11.sp, color = dot, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(onClick = onOpen, enabled = pr.htmlUrl.isNotBlank()) { Text("GitHub'da aç", fontSize = 12.sp) }
            if (pr.ciStatus == PullRequestCiStatus.FAILURE) {
                TextButton(onClick = onQueueKodcu) { Text("@kodcu sıraya al", fontSize = 12.sp) }
            }
        }
    }
}
