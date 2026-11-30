package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.SharedTaskBoard
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotsScreen(
    vm: ChatViewModel,
    onOpenChatSession: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    val profileStore = remember(ctx) { BotProfileStore(File(ctx.filesDir, "bot_profiles.json")) }
    val queueStore = remember(ctx) { BotQueueStore(File(ctx.filesDir, "bot_queue.json")) }
    val engine = remember(profileStore) { BotSupervisorEngine(profileStore = profileStore) }
    val taskBoard = vm.sharedTaskBoard
    val mailbox = vm.botMailbox

    var bots by remember { mutableStateOf<List<BotProfile>>(emptyList()) }
    var missions by remember { mutableStateOf<List<BotMission>>(emptyList()) }
    var boardSummary by remember { mutableStateOf<Map<BoardTaskStatus, Int>>(emptyMap()) }
    var unreadMailCount by remember { mutableStateOf(0) }
    var selectedBotId by remember(bots) { mutableStateOf(bots.firstOrNull()?.id.orEmpty()) }
    var ideaText by remember { mutableStateOf("") }
    var editingBot by remember { mutableStateOf<Pair<BotProfile, Boolean>?>(null) }
    var reassignMission by remember { mutableStateOf<BotMission?>(null) }
    var manualRefresh by remember { mutableStateOf(0) }

    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant

    fun refreshAll() { manualRefresh++ }

    LaunchedEffect(vm.botsVersion, manualRefresh) {
        val (pList, mList, bSum, mCount) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            listOf(
                profileStore.all(),
                queueStore.all(),
                taskBoard.summary(),
                mailbox.all().count { !it.acked },
            )
        }
        @Suppress("UNCHECKED_CAST")
        bots = pList as List<BotProfile>
        @Suppress("UNCHECKED_CAST")
        missions = mList as List<BotMission>
        @Suppress("UNCHECKED_CAST")
        boardSummary = bSum as Map<BoardTaskStatus, Int>
        unreadMailCount = mCount as Int
        if (bots.none { it.id == selectedBotId }) {
            selectedBotId = bots.firstOrNull()?.id.orEmpty()
        }
    }

    // Resume any bots left queued (e.g. after process death) whenever this screen appears.
    LaunchedEffect(Unit) { vm.botPool.kick() }

    val activeMissions = missions.filter {
        it.status != BotMissionStatus.COMPLETED && it.status != BotMissionStatus.CANCELLED
    }.reversed()
    val completedMissions = missions.filter {
        it.status == BotMissionStatus.COMPLETED
    }.reversed()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding(),
    ) {
        // Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Botlar", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = ink)
                Text("Otonom Supervisor / Worker kuyruğu", style = Mono.tiny, color = dim)
            }
            OutlinedButton(
                onClick = {
                    val fresh = BotProfile(
                        name = "Yeni Bot",
                        roleInstruction = "Fikri teknik göreve çevir, test yaz ve PR aç.",
                        defaultRepo = vm.settings.defaultRepo,
                    )
                    editingBot = fresh to true
                },
                border = BorderStroke(1.dp, rule),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Yeni Bot", style = Mono.small, color = ink)
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = dim)
            }
        }
        HorizontalDivider(color = rule)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // 1. Mission Launch Box
            item(key = "launch-box") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, rule),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Yeni Otonom Görev Başlat", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                        OutlinedTextField(
                            value = ideaText,
                            onValueChange = { ideaText = it },
                            placeholder = { Text("Fikrini yaz (ör. ayarlara dışa aktarma ekle ve test et)") },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            bots.forEach { bot ->
                                FilterChip(
                                    selected = bot.id == selectedBotId,
                                    onClick = { selectedBotId = bot.id },
                                    label = { Text(bot.name, style = Mono.tiny) },
                                )
                            }
                        }
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Button(
                                enabled = ideaText.isNotBlank() && selectedBotId.isNotBlank(),
                                onClick = {
                                    val bot = bots.firstOrNull { it.id == selectedBotId } ?: return@Button
                                    val repo = vm.settings.defaultRepo
                                    val brief = engine.buildWorkerBrief(bot, ideaText, repo)
                                    val mission = BotMission(
                                        botId = bot.id,
                                        userIdea = ideaText.trim(),
                                        status = BotMissionStatus.QUEUED,
                                        branchName = "${bot.branchPrefix}mission-${System.currentTimeMillis() % 10000}",
                                        repo = repo,
                                        decisionLog = listOf(
                                            SupervisorDecision(
                                                type = SupervisorDecisionType.CONTINUE,
                                                summary = "Görev brifi hazırlandı (${brief.length} karakter).",
                                            ),
                                        ),
                                    )
                                    vm.createBotChatSession(mission.linkedChatId, mission.userIdea, brief, repo)
                                    queueStore.enqueue(mission)
                                    vm.botPool.kick()
                                    ideaText = ""
                                    refreshAll()
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                                ),
                            ) {
                                Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Başlat")
                            }
                        }
                    }
                }
            }

            // 2. Bot Profiles
            item(key = "bots-header") {
                Text("Bot Profilleri (${bots.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
            }
            items(bots, key = { "bot-${it.id}" }) { bot ->
                BotProfileCard(
                    bot = bot,
                    onEdit = { editingBot = bot to false },
                    onDuplicate = {
                        profileStore.duplicate(bot.id)
                        refreshAll()
                    },
                )
            }

            // 2b. Shared task board & mailbox summary
            if (activeMissions.isNotEmpty() || boardSummary.values.sum() > 0) {
                item(key = "board-badges") {
                    val openCount = boardSummary[BoardTaskStatus.OPEN] ?: 0
                    val workingCount = (boardSummary[BoardTaskStatus.CLAIMED] ?: 0) +
                        (boardSummary[BoardTaskStatus.IN_PROGRESS] ?: 0)
                    val doneCount = boardSummary[BoardTaskStatus.DONE] ?: 0
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, rule),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "Pano: Açık $openCount · Çalışıyor $workingCount · Bitti $doneCount · Posta $unreadMailCount",
                            style = MaterialTheme.typography.labelSmall,
                            color = dim,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            // 3. Active / Live Missions
            if (activeMissions.isNotEmpty()) {
                item(key = "active-header") {
                    Text("Canlı Görevler (${activeMissions.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                }
                items(activeMissions, key = { "live-${it.missionId}" }) { mission ->
                    val bot = bots.firstOrNull { it.id == mission.botId }
                    LiveMissionCard(
                        mission = mission,
                        bot = bot,
                        onPause = { queueStore.pause(mission.missionId); refreshAll() },
                        onResume = { queueStore.resume(mission.missionId); refreshAll() },
                        onStop = { queueStore.stop(mission.missionId); refreshAll() },
                        onReassign = { reassignMission = mission },
                        onOpenChat = { onOpenChatSession(mission.linkedChatId) },
                    )
                }
            }

            // 4. Completed Mission Reports
            if (completedMissions.isNotEmpty()) {
                item(key = "done-header") {
                    Text("Tamamlanan Raporlar (${completedMissions.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                }
                items(completedMissions, key = { "done-${it.missionId}" }) { mission ->
                    val bot = bots.firstOrNull { it.id == mission.botId }
                    CompletedMissionCard(
                        mission = mission,
                        bot = bot,
                        onOpenChat = { onOpenChatSession(mission.linkedChatId) },
                    )
                }
            }
        }
    }

    // Bot Editor Bottom Sheet
    editingBot?.let { (bot, isNew) ->
        ModalBottomSheet(
            onDismissRequest = { editingBot = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            BotEditorSheet(
                initial = bot,
                isNew = isNew,
                onSave = { updated ->
                    profileStore.save(updated)
                    editingBot = null
                    refreshAll()
                },
                onDelete = if (!isNew) {
                    {
                        profileStore.delete(bot.id)
                        editingBot = null
                        refreshAll()
                    }
                } else null,
                onDismiss = { editingBot = null },
            )
        }
    }

    // Reassign Dialog
    reassignMission?.let { mission ->
        AlertDialog(
            onDismissRequest = { reassignMission = null },
            title = { Text("Görevi Yeniden Ata") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    bots.forEach { bot ->
                        OutlinedButton(
                            onClick = {
                                queueStore.reassign(mission.missionId, bot.id)
                                reassignMission = null
                                refreshAll()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, rule),
                        ) {
                            Text(bot.name, style = Mono.small, color = ink)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { reassignMission = null }) { Text("Kapat") }
            },
        )
    }
}

@Composable
private fun BotProfileCard(
    bot: BotProfile,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text(bot.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                    Text(
                        String.format(
                            Locale.US,
                            "%s · $%.2f · %d tur · %s",
                            bot.workerModelPolicy.label,
                            bot.maxBudgetUsd,
                            bot.maxSupervisorTurns,
                            bot.branchPrefix,
                        ),
                        style = Mono.tiny,
                        color = dim,
                    )
                }
                IconButton(onClick = onDuplicate, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = "Kopyala", tint = dim, modifier = Modifier.size(16.dp))
                }
                OutlinedButton(
                    onClick = onEdit,
                    border = BorderStroke(1.dp, rule),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Icon(Icons.Outlined.Tune, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Ayarlar / Düzenle", style = Mono.micro, color = ink)
                }
            }
            if (bot.roleInstruction.isNotBlank()) {
                Text(bot.roleInstruction, style = MaterialTheme.typography.bodySmall, color = dim, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun LiveMissionCard(
    mission: BotMission,
    bot: BotProfile?,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onReassign: () -> Unit,
    onOpenChat: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val maxBudget = bot?.maxBudgetUsd ?: 2.0

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "${bot?.name ?: mission.botId} · ${mission.status.label}",
                    style = Mono.tiny,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
                Text(
                    String.format(Locale.US, "$%.2f / $%.2f", mission.spentUsd, maxBudget),
                    style = Mono.small,
                    color = ink,
                )
            }
            Text(mission.userIdea, style = MaterialTheme.typography.bodyMedium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
            mission.decisionLog.lastOrNull()?.let { last ->
                Text(
                    "Son karar [${last.type.name}]: ${last.summary}",
                    style = Mono.micro,
                    color = dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (mission.status == BotMissionStatus.PAUSED_FOR_USER) {
                    ActionChipButton(Icons.Outlined.PlayArrow, "Devam", onResume)
                } else {
                    ActionChipButton(Icons.Outlined.Pause, "Duraklat", onPause)
                }
                ActionChipButton(Icons.Outlined.Stop, "Durdur", onStop)
                ActionChipButton(Icons.Outlined.SwapHoriz, "Yeniden Ata", onReassign)
                ActionChipButton(Icons.Outlined.ChatBubbleOutline, "Sohbeti Aç", onOpenChat)
            }
        }
    }
}

@Composable
private fun CompletedMissionCard(
    mission: BotMission,
    bot: BotProfile?,
    onOpenChat: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val report = mission.finalReport

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = ink, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(bot?.name ?: mission.botId, style = Mono.tiny, fontWeight = FontWeight.SemiBold, color = ink, modifier = Modifier.weight(1f))
                Text(String.format(Locale.US, "$%.2f", report?.spentUsd ?: mission.spentUsd), style = Mono.tiny, color = dim)
            }
            Text(report?.summary ?: mission.userIdea, style = MaterialTheme.typography.bodySmall, color = ink, maxLines = 3, overflow = TextOverflow.Ellipsis)
            report?.prUrl?.let { pr ->
                Text("PR: $pr", style = Mono.micro, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            report?.artifactInfo?.let { art ->
                Text("Artifact: $art", style = Mono.micro, color = dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                ActionChipButton(Icons.Outlined.ChatBubbleOutline, "Sohbeti Aç", onOpenChat)
            }
        }
    }
}

@Composable
private fun ActionChipButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    OutlinedButton(
        onClick = onClick,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
        modifier = Modifier.height(32.dp),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(label, style = Mono.micro, color = MaterialTheme.colorScheme.onSurface)
    }
}
