@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun ConversationalRouteBadge(route: ConversationalRoute, modifier: Modifier = Modifier) {
    val label = when (route) {
        ConversationalRoute.CHAT -> "Sohbet"
        ConversationalRoute.WEB_RESEARCH -> "Web Araştırması"
        ConversationalRoute.REPO_READ -> "Repo İnceleme"
        ConversationalRoute.CODING_JOB -> "Kodlama İşi"
    }
    AssistChip(onClick = {}, label = { Text(label) }, modifier = modifier)
}

@Composable
fun ChatToolActivityStrip(tools: List<ChatToolChip>, modifier: Modifier = Modifier) {
    if (tools.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(modifier = modifier.animateContentSize()) {
        TextButton(onClick = { expanded = !expanded }) {
            Text("Araç etkinliği (${tools.size})")
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, contentDescription = null)
        }
        if (expanded) {
            tools.forEach { tool ->
                val status = when (tool.status) {
                    ChatToolStatus.RUNNING -> "Devam ediyor"
                    ChatToolStatus.SUCCEEDED -> "Tamamlandı"
                    ChatToolStatus.FAILED -> "Başarısız"
                }
                Column(Modifier.padding(start = 12.dp, bottom = 8.dp)) {
                    Text("${tool.toolName} · $status", style = MaterialTheme.typography.labelMedium)
                    Text(tool.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * [onConfirm] sends this turn to /confirm with accept=true; [onCancel] calls the session /cancel endpoint.
 * The owner retains the card until the server confirms the transition.
 */
@Composable
fun ChatJobConfirmationCard(
    confirmation: PendingJobConfirmation,
    onConfirm: (String) -> Unit,
    onCancel: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Card(modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Kodlama işi onayı", style = MaterialTheme.typography.titleSmall)
            Text(confirmation.summary, style = MaterialTheme.typography.bodyMedium)
            confirmation.repo?.let { Text("Repo: $it", style = MaterialTheme.typography.bodySmall) }
            confirmation.branch?.let { Text("Dal: $it", style = MaterialTheme.typography.bodySmall) }
            confirmation.estimatedBudgetUsd?.let { Text("Bütçe: $$it", style = MaterialTheme.typography.bodySmall) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = { onConfirm(confirmation.turnId) }, enabled = enabled, modifier = Modifier.weight(1f)) {
                    Text("Onayla ve Kodlamayı Başlat")
                }
                OutlinedButton(onClick = { onCancel(confirmation.turnId) }, enabled = enabled) {
                    Text("İptal")
                }
            }
        }
    }
}
