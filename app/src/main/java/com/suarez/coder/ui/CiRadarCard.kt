package com.suarez.coder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.bots.CiRadarMission
import com.suarez.coder.github.OpenPullRequestWithChecks
import com.suarez.coder.github.PullRequestCiStatus

/**
 * Canlı açık-PR + CI radarı (Kokpit ve Botlar). Kırık CI'da @kodcu head dalında kuyruğa alınır.
 * Merge YOK: allowAutoMerge=false, kart yalnızca GitHub'a bağlantı verir.
 */
@Composable
fun CiRadarCard(vm: ChatViewModel, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { if (vm.ciRadarPulls.isEmpty()) vm.refreshCiRadar() }
    CiRadarCardContent(
        pulls = vm.ciRadarPulls,
        loading = vm.ciRadarLoading,
        status = vm.ciRadarStatus,
        onRefresh = { vm.refreshCiRadar() },
        onQueueKodcu = { vm.queueKodcuForPr(it) },
        modifier = modifier,
    )
}

@Composable
fun CiRadarCardContent(
    pulls: List<OpenPullRequestWithChecks>,
    loading: Boolean,
    status: String,
    onRefresh: () -> Unit,
    onQueueKodcu: (OpenPullRequestWithChecks) -> Unit,
    modifier: Modifier = Modifier,
) {
    val uri = LocalUriHandler.current
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("PR & CI Radarı", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                TextButton(onClick = onRefresh, enabled = !loading) { Text(if (loading) "…" else "Yenile") }
            }
            Text(
                "Merge manuel (allowAutoMerge=${CiRadarMission.allowAutoMerge}); kart yalnızca GitHub'a yönlendirir.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.labelSmall)
            if (pulls.isEmpty() && !loading) Text("Açık PR yok.", style = MaterialTheme.typography.bodySmall)
            pulls.forEach { pr ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(ciBadge(pr.ciStatus), color = ciColor(pr.ciStatus), style = MaterialTheme.typography.labelMedium)
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(
                            "#${pr.number} ${pr.title}" + if (pr.draft) " (taslak)" else "",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            pr.headBranch + if (pr.failingChecks.isNotEmpty()) " · ✗ " + pr.failingChecks.joinToString(", ") else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (CiRadarMission.canQueueKodcu(pr)) {
                        OutlinedButton(onClick = { onQueueKodcu(pr) }) { Text("@kodcu") }
                    }
                    if (pr.htmlUrl.isNotBlank()) {
                        TextButton(onClick = { runCatching { uri.openUri(pr.htmlUrl) } }) { Text("GitHub ↗") }
                    }
                }
            }
        }
    }
}

private fun ciBadge(s: PullRequestCiStatus) = when (s) {
    PullRequestCiStatus.SUCCESS -> "✓"
    PullRequestCiStatus.FAILURE -> "✗"
    PullRequestCiStatus.PENDING -> "…"
    PullRequestCiStatus.UNKNOWN -> "?"
}

private fun ciColor(s: PullRequestCiStatus) = when (s) {
    PullRequestCiStatus.SUCCESS -> Color(0xFF2E7D32)
    PullRequestCiStatus.FAILURE -> Color(0xFFC62828)
    PullRequestCiStatus.PENDING -> Color(0xFFF9A825)
    PullRequestCiStatus.UNKNOWN -> Color.Gray
}
