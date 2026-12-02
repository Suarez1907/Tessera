package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.bots.BoardTask
import com.suarez.coder.bots.BotPlaybookStore
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.OngoingDotJob
import com.suarez.coder.bots.OngoingDotScheduler
import com.suarez.coder.bots.OngoingDotStore
import com.suarez.coder.bots.ProactiveBriefingEngine
import com.suarez.coder.bots.ResearchReport
import com.suarez.coder.bots.ResearchReportStore
import com.suarez.coder.bots.ResearchSkillLoader
import com.suarez.coder.bots.ResearcherBotProfile
import com.suarez.coder.ui.components.TesseraDarkSapphireCard
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ProactiveBriefingCard(
    briefing: ProactiveBriefingEngine.BriefingCard,
    onTestNotification: () -> Unit,
    onApproveEvolutionCandidate: (String) -> Unit = {},
    onRejectEvolutionCandidate: (String) -> Unit = {},
) {
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var inspectingCard by remember { mutableStateOf<ProactiveBriefingEngine.EvolutionEvidenceCard?>(null) }

    TesseraDarkSapphireCard(showMosaicGrid = true) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TesseraDuotoneIcon(
                        icon = Icons.Outlined.AutoAwesome,
                        tone = TesseraTone.BOTS,
                        boxSize = 30.dp,
                        iconSize = 16.dp,
                    )
                    Text(
                        briefing.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                }
                TextButton(onClick = onTestNotification, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                    Text("Bildir", style = Mono.micro, color = Color.White.copy(alpha = 0.88f))
                }
            }
            Text(
                briefing.compactSummary,
                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                color = Color(0xFF93C5FD),
            )
            briefing.highlights.take(3).forEach { line ->
                Text(
                    "• $line",
                    style = Mono.micro,
                    color = Color.White.copy(alpha = 0.80f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (briefing.evolutionCards.isNotEmpty()) {
                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
                briefing.evolutionCards.forEach { evo ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color.White.copy(alpha = 0.09f),
                        border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.16f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(evo.summaryLine, style = Mono.small, fontWeight = FontWeight.SemiBold, color = Color.White)
                            if (evo.selectionVsHeldOutSummary.isNotBlank()) {
                                Text(
                                    evo.selectionVsHeldOutSummary,
                                    style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                    color = Color(0xFF93C5FD),
                                )
                            }
                            Text(
                                "${evo.title} (${evo.branchName}) · Taslak PR (autoMerge=false)",
                                style = Mono.tiny,
                                color = Color.White.copy(alpha = 0.74f),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { inspectingCard = evo },
                                    border = BorderStroke(0.7.dp, Color.White.copy(alpha = 0.35f)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) { Text("Diff İncele", style = Mono.tiny, color = Color.White) }
                                Button(
                                    onClick = { onApproveEvolutionCandidate(evo.candidateId) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) { Text("PR Onayla", style = Mono.tiny) }
                                OutlinedButton(
                                    onClick = { onRejectEvolutionCandidate(evo.candidateId) },
                                    border = BorderStroke(0.7.dp, Color.White.copy(alpha = 0.35f)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) { Text("Reddet", style = Mono.tiny, color = Color.White) }
                            }
                        }
                    }
                }
            }
        }
    }
    inspectingCard?.let { card ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { inspectingCard = null },
            title = { Text("Evrim Adayı #${card.indexNumber}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(card.summaryLine, style = Mono.small, fontWeight = FontWeight.SemiBold)
                    if (card.selectionVsHeldOutSummary.isNotBlank()) {
                        Text(card.selectionVsHeldOutSummary, style = Mono.tiny, color = TesseraSpatialPalette.PrimaryBlue)
                    }
                    Text("Dal: ${card.branchName}", style = Mono.tiny, color = coder.muted)
                    Text(card.diffSummary, style = Mono.tiny)
                    Text("Güvenlik: allowAutoMerge = ${card.allowAutoMerge} (insan onayı zorunlu)", style = Mono.micro, color = coder.muted)
                }
            },
            confirmButton = {
                if (!card.prUrl.isNullOrBlank()) {
                    TextButton(onClick = { uriHandler.openUri(card.prUrl) }) { Text("GitHub'da Aç") }
                } else {
                    TextButton(onClick = { inspectingCard = null }) { Text("Tamam") }
                }
            },
            dismissButton = {
                TextButton(onClick = { inspectingCard = null }) { Text("Kapat") }
            },
        )
    }
}

@Composable
fun TransparentTasksAndDotsSection(
    boardTasks: List<BoardTask>,
    bots: List<BotProfile>,
    dotJobs: List<OngoingDotJob>,
    dotStore: OngoingDotStore,
    defaultRepo: String,
    onRefresh: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    var newTitle by remember { mutableStateOf("") }
    var newPrompt by remember { mutableStateOf("") }
    var newHour by remember { mutableStateOf("3") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, rule),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.Schedule, contentDescription = null, tint = SapphirePalette.SapphireAccent, modifier = Modifier.size(16.dp))
                    Text("Sürekli / Gece Görevleri (WorkManager)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                }
                Text(
                    "Wi-Fi/İnternet ve pil dostu kısıtlarla çalışır; Sıcak VPS kapalıysa Cloud Run wakeUrl ile uyandırıp rapor bırakır.",
                    style = Mono.tiny,
                    color = dim,
                )
                dotJobs.forEach { job ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                        border = BorderStroke(1.dp, rule),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(job.title, style = Mono.small, fontWeight = FontWeight.SemiBold, color = ink)
                                    Text(
                                        String.format(java.util.Locale.US, "Saat %02d:%02d · Her %dsa · %s", job.hourOfDay, job.minute, job.intervalHours, job.targetBotId),
                                        style = Mono.micro,
                                        color = dim,
                                    )
                                }
                                TesseraFacetSwitch(
                                    checked = job.enabled,
                                    onCheckedChange = { enabled ->
                                        scope.launch(Dispatchers.IO) {
                                            val updated = dotStore.upsert(job.copy(enabled = enabled))
                                            OngoingDotScheduler.scheduleJob(ctx, updated)
                                            withContext(Dispatchers.Main) { onRefresh() }
                                        }
                                    },
                                    activeColor = TesseraSpatialPalette.BotsFg,
                                    contentDescription = job.title,
                                )
                            }
                            Text(job.prompt, style = Mono.tiny, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (job.lastSummary.isNotBlank()) {
                                Text("Son çalışma: ${job.lastSummary}", style = Mono.micro, color = SapphirePalette.SapphireAccent, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { OngoingDotScheduler.runNow(ctx, job.id) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Şimdi Çalıştır", style = Mono.micro)
                                }
                                IconButton(
                                    onClick = {
                                        scope.launch(Dispatchers.IO) {
                                            OngoingDotScheduler.cancelJob(ctx, job.id)
                                            dotStore.delete(job.id)
                                            withContext(Dispatchers.Main) { onRefresh() }
                                        }
                                    },
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(Icons.Outlined.Delete, contentDescription = "Sil", tint = dim, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
                HorizontalDivider(color = rule)
                Text("Yeni Zamanlı Görev Ekle", style = Mono.tiny, fontWeight = FontWeight.SemiBold, color = ink)
                OutlinedTextField(newTitle, { newTitle = it }, label = { Text("Başlık") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(newPrompt, { newPrompt = it }, label = { Text("Bot Talimatı") }, minLines = 2, maxLines = 3, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(newHour, { newHour = it.filter(Char::isDigit).take(2) }, label = { Text("Saat (0-23)") }, singleLine = true, modifier = Modifier.width(120.dp))
                    Button(
                        enabled = newTitle.isNotBlank() && newPrompt.isNotBlank(),
                        onClick = {
                            val h = newHour.toIntOrNull()?.coerceIn(0, 23) ?: 3
                            val job = OngoingDotJob(
                                title = newTitle.trim(),
                                prompt = newPrompt.trim(),
                                targetBotId = ResearcherBotProfile.BOT_ID,
                                repo = defaultRepo,
                                hourOfDay = h,
                            )
                            newTitle = ""
                            newPrompt = ""
                            scope.launch(Dispatchers.IO) {
                                val saved = dotStore.upsert(job)
                                OngoingDotScheduler.scheduleJob(ctx, saved)
                                withContext(Dispatchers.Main) { onRefresh() }
                            }
                        },
                    ) { Text("Zamanla") }
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, rule),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Paylaşımlı Görev Panosu (${boardTasks.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                if (boardTasks.isEmpty()) {
                    Text("Henüz panoda görev yok.", style = Mono.tiny, color = dim)
                } else {
                    boardTasks.sortedByDescending { it.updatedAt }.forEach { task ->
                        val ownerName = bots.firstOrNull { it.id == task.ownerBotId }?.handle ?: task.ownerBotId ?: "atanmadı"
                        Text("[${task.status.name}] $ownerName · ${task.title}", style = Mono.micro, color = ink)
                    }
                }
            }
        }
    }
}

@Composable
fun TransparentPlaybooksSection(
    bots: List<BotProfile>,
    playbookStore: BotPlaybookStore,
) {
    val scope = rememberCoroutineScope()
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    var selectedBotId by remember(bots) { mutableStateOf(bots.firstOrNull()?.id.orEmpty()) }
    var draftMarkdown by remember { mutableStateOf("") }
    var statusText by remember { mutableStateOf("") }

    val selectedBot = bots.firstOrNull { it.id == selectedBotId } ?: bots.firstOrNull()

    LaunchedEffect(selectedBot?.id) {
        val bot = selectedBot ?: return@LaunchedEffect
        draftMarkdown = playbookStore.read(bot.id, bot.name)
        statusText = ""
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Yaşayan Bot Playbook'ları (playbook.md)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
            Text(
                "Başarılı görevlerin sonunda en fazla 1-2 tekrar kullanılabilir adım otomatik önerilir; buradan doğrudan düzenleyebilirsiniz.",
                style = Mono.tiny,
                color = dim,
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                bots.forEach { bot ->
                    FilterChip(
                        selected = bot.id == selectedBot?.id,
                        onClick = { selectedBotId = bot.id },
                        label = { Text("${bot.handle} (${bot.name})", style = Mono.tiny) },
                    )
                }
            }
            OutlinedTextField(
                value = draftMarkdown,
                onValueChange = { draftMarkdown = it },
                minLines = 8,
                maxLines = 16,
                textStyle = Mono.tiny,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(
                    enabled = selectedBot != null,
                    onClick = {
                        val bot = selectedBot ?: return@Button
                        scope.launch {
                            draftMarkdown = playbookStore.write(bot.id, draftMarkdown)
                            statusText = "✓ ${bot.handle} playbook.md kaydedildi."
                        }
                    },
                ) {
                    Icon(Icons.Outlined.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Kaydet")
                }
                OutlinedButton(
                    enabled = selectedBot != null,
                    onClick = {
                        val bot = selectedBot ?: return@OutlinedButton
                        scope.launch {
                            draftMarkdown = playbookStore.reset(bot.id, bot.name)
                            statusText = "Varsayılan playbook'a sıfırlandı."
                        }
                    },
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Sıfırla")
                }
            }
            if (statusText.isNotBlank()) Text(statusText, style = Mono.tiny, color = SapphirePalette.SapphireAccent)
        }
    }
}

@Composable
fun TransparentResearchReportsSection(
    reports: List<ResearchReport>,
    skillLoader: ResearchSkillLoader,
    reportStore: ResearchReportStore,
    onSyncSkills: ((String) -> Unit) -> Unit,
    onRefresh: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val uriHandler = LocalUriHandler.current
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    var syncStatus by remember { mutableStateOf("") }
    var indexCount by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        indexCount = withContext(Dispatchers.IO) { skillLoader.index().size }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.35f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Araştırmacı Bot (@arastirmaci · Salt-Okunur)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                Text(
                    "İndeksli beceri: $indexCount (yalnızca ad + 1 satırlık indeks; tam SKILL.md lazy yüklenir).",
                    style = Mono.tiny,
                    color = dim,
                )
                OutlinedButton(
                    onClick = {
                        syncStatus = "Hot VPS ~/.coder_research_skills/ güncelleniyor…"
                        onSyncSkills { msg ->
                            syncStatus = msg
                            scope.launch(Dispatchers.IO) {
                                val count = skillLoader.index().size
                                withContext(Dispatchers.Main) { indexCount = count }
                            }
                        }
                    },
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Araştırma Skillerini Güncelle")
                }
                if (syncStatus.isNotBlank()) Text(syncStatus, style = Mono.tiny, color = SapphirePalette.SapphireAccent)
            }
        }

        if (reports.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, rule),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "Henüz Araştırma Raporu yok. Grup odasında `@arastirmaci ...` yazarak rapor üretebilirsiniz.",
                    style = Mono.tiny,
                    color = dim,
                    modifier = Modifier.padding(14.dp),
                )
            }
        } else {
            reports.forEach { report ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, rule),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(report.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                                Text("${report.dateIso} · Güven: ${report.confidence}", style = Mono.micro, color = SapphirePalette.SapphireAccent)
                            }
                            IconButton(
                                onClick = {
                                    scope.launch(Dispatchers.IO) {
                                        reportStore.delete(report.id)
                                        withContext(Dispatchers.Main) { onRefresh() }
                                    }
                                },
                                modifier = Modifier.size(30.dp),
                            ) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Raporu sil", tint = dim, modifier = Modifier.size(16.dp))
                            }
                        }
                        Text(report.summary, style = MaterialTheme.typography.bodySmall, color = ink)
                        if (report.findingsMarkdown.isNotBlank() && report.findingsMarkdown != report.summary) {
                            Text(report.findingsMarkdown, style = Mono.micro, color = dim, maxLines = 8, overflow = TextOverflow.Ellipsis)
                        }
                        if (report.sourceUrls.isNotEmpty()) {
                            HorizontalDivider(color = rule)
                            Text("Doğrulanmış Kaynaklar:", style = Mono.micro, fontWeight = FontWeight.SemiBold, color = ink)
                            report.sourceUrls.forEach { url ->
                                TextButton(
                                    onClick = { runCatching { uriHandler.openUri(url) } },
                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                ) {
                                    Text(url, style = Mono.micro, color = SapphirePalette.SapphireAccent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
