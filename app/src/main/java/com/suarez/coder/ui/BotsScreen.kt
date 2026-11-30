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
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.bots.BoardTask
import com.suarez.coder.bots.BoardTaskStatus
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.BotProfileStore
import com.suarez.coder.bots.BotQueueStore
import com.suarez.coder.bots.BotSupervisorEngine
import com.suarez.coder.bots.DurableMailbox
import com.suarez.coder.bots.MailMessage
import com.suarez.coder.bots.SharedTaskBoard
import com.suarez.coder.bots.SupervisorDecision
import com.suarez.coder.bots.SupervisorDecisionType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    val boardTasks by taskBoard.stream.collectAsState()
    val roomMessages by mailbox.stream.collectAsState()
    val ioScope = rememberCoroutineScope()
    var selectedBotId by remember(bots) { mutableStateOf(bots.firstOrNull()?.id.orEmpty()) }
    var ideaText by remember { mutableStateOf("") }
    var editingBot by remember { mutableStateOf<Pair<BotProfile, Boolean>?>(null) }
    var reassignMission by remember { mutableStateOf<BotMission?>(null) }
    var manualRefresh by remember { mutableStateOf(0) }

    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant

    val boardSummary = remember(boardTasks) { boardTasks.groupingBy { it.status }.eachCount() }
    val unreadMailCount = remember(roomMessages) { roomMessages.count { !it.acked } }

    fun refreshAll() { manualRefresh++ }

    LaunchedEffect(vm.botsVersion, manualRefresh) {
        val (pList, mList) = withContext(Dispatchers.IO) {
            profileStore.all() to queueStore.all()
        }
        bots = pList
        missions = mList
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
                                    val idea = ideaText.trim()
                                    val repo = vm.settings.defaultRepo
                                    ideaText = ""
                                    ioScope.launch(Dispatchers.IO) {
                                        val brief = engine.buildWorkerBrief(bot, idea, repo)
                                        val mission = BotMission(
                                            botId = bot.id,
                                            userIdea = idea,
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
                                        queueStore.enqueue(mission)
                                        mailbox.post(
                                            toBotId = bot.id,
                                            fromBotId = "user",
                                            body = "Yeni görev atandı: ${idea.take(120)}",
                                            missionId = mission.missionId,
                                        )
                                        withContext(Dispatchers.Main) {
                                            vm.createBotChatSession(mission.linkedChatId, mission.userIdea, brief, repo)
                                            refreshAll()
                                        }
                                        vm.botPool.kick()
                                    }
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
                        ioScope.launch(Dispatchers.IO) {
                            profileStore.duplicate(bot.id)
                            withContext(Dispatchers.Main) { refreshAll() }
                        }
                    },
                )
            }

            // 2b. Live Bot Group Room (SharedTaskBoard + DurableMailbox StateFlow stream)
            if (activeMissions.isNotEmpty() || boardTasks.isNotEmpty() || roomMessages.isNotEmpty()) {
                item(key = "board-badges") {
                    BotGroupRoomCard(
                        boardSummary = boardSummary,
                        boardTasks = boardTasks,
                        roomMessages = roomMessages,
                        unreadMailCount = unreadMailCount,
                        bots = bots,
                        onMarkAllRead = {
                            ioScope.launch(Dispatchers.IO) {
                                roomMessages.filter { !it.acked }.forEach { mailbox.ack(it.id) }
                            }
                        },
                    )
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
                        onPause = {
                            ioScope.launch(Dispatchers.IO) {
                                queueStore.pause(mission.missionId)
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        },
                        onResume = {
                            ioScope.launch(Dispatchers.IO) {
                                queueStore.resume(mission.missionId)
                                vm.botPool.kick()
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        },
                        onApprove = {
                            ioScope.launch(Dispatchers.IO) {
                                queueStore.resume(mission.missionId)
                                mailbox.post(
                                    toBotId = mission.botId,
                                    fromBotId = "user",
                                    body = "Onaylandı: kullanıcı devam izni verdi.",
                                    missionId = mission.missionId,
                                )
                                vm.botPool.kick()
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        },
                        onReject = {
                            ioScope.launch(Dispatchers.IO) {
                                queueStore.stop(mission.missionId)
                                mailbox.post(
                                    toBotId = mission.botId,
                                    fromBotId = "user",
                                    body = "Reddedildi: görev kullanıcı tarafından durduruldu.",
                                    missionId = mission.missionId,
                                )
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        },
                        onAskArchitect = {
                            ioScope.launch(Dispatchers.IO) {
                                val reason = mission.pauseReason ?: mission.userIdea
                                mailbox.post(
                                    toBotId = "architect",
                                    fromBotId = mission.botId,
                                    body = "Kilitli Mimar sorusu: ${reason.take(180)}",
                                    missionId = mission.missionId,
                                )
                                queueStore.update(
                                    mission.copy(
                                        decisionLog = mission.decisionLog + SupervisorDecision(
                                            type = SupervisorDecisionType.ASK_LOCKED_ARCHITECT,
                                            summary = "Satır içi onay kartından kilitli mimara soruldu.",
                                        ),
                                    ),
                                )
                                withContext(Dispatchers.Main) {
                                    refreshAll()
                                    onOpenChatSession(mission.linkedChatId)
                                }
                            }
                        },
                        onStop = {
                            ioScope.launch(Dispatchers.IO) {
                                queueStore.stop(mission.missionId)
                                withContext(Dispatchers.Main) { refreshAll() }
                            }
                        },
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
                    editingBot = null
                    ioScope.launch(Dispatchers.IO) {
                        profileStore.save(updated)
                        withContext(Dispatchers.Main) { refreshAll() }
                    }
                },
                onDelete = if (!isNew) {
                    {
                        editingBot = null
                        ioScope.launch(Dispatchers.IO) {
                            profileStore.delete(bot.id)
                            withContext(Dispatchers.Main) { refreshAll() }
                        }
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
                                reassignMission = null
                                ioScope.launch(Dispatchers.IO) {
                                    queueStore.reassign(mission.missionId, bot.id)
                                    vm.botPool.kick()
                                    withContext(Dispatchers.Main) { refreshAll() }
                                }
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
private fun BotGroupRoomCard(
    boardSummary: Map<BoardTaskStatus, Int>,
    boardTasks: List<BoardTask>,
    roomMessages: List<MailMessage>,
    unreadMailCount: Int,
    bots: List<BotProfile>,
    onMarkAllRead: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    val openCount = boardSummary[BoardTaskStatus.OPEN] ?: 0
    val workingCount = (boardSummary[BoardTaskStatus.CLAIMED] ?: 0) +
        (boardSummary[BoardTaskStatus.IN_PROGRESS] ?: 0)
    val doneCount = boardSummary[BoardTaskStatus.DONE] ?: 0
    val blockedCount = boardSummary[BoardTaskStatus.BLOCKED] ?: 0

    fun botLabel(id: String?): String = when (id) {
        null, "" -> "atanmadı"
        "user" -> "Kullanıcı"
        "architect" -> "Kilitli Mimar"
        "supervisor" -> "Supervisor"
        else -> bots.firstOrNull { it.id == id }?.name ?: id.take(10)
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, rule),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Bot Grup Odası", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink)
                if (unreadMailCount > 0) {
                    TextButton(onClick = onMarkAllRead, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)) {
                        Text("Okundu ($unreadMailCount)", style = Mono.micro)
                    }
                }
            }
            Text(
                "Pano: Açık $openCount · Çalışıyor $workingCount · Bitti $doneCount · Blokeli $blockedCount · Posta ${roomMessages.size}",
                style = Mono.tiny,
                color = dim,
            )
            val recentTasks = boardTasks.sortedByDescending { it.updatedAt }.take(4)
            if (recentTasks.isNotEmpty()) {
                HorizontalDivider(color = rule)
                recentTasks.forEach { task ->
                    Text(
                        "[${task.status.name}] ${botLabel(task.ownerBotId)}: ${task.title}",
                        style = Mono.micro,
                        color = if (task.status == BoardTaskStatus.BLOCKED) MaterialTheme.colorScheme.error else ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val recentMail = roomMessages.takeLast(5).reversed()
            if (recentMail.isNotEmpty()) {
                HorizontalDivider(color = rule)
                recentMail.forEach { msg ->
                    Text(
                        "${botLabel(msg.fromBotId)} -> ${botLabel(msg.toBotId)}: ${msg.body}",
                        style = Mono.micro,
                        color = if (msg.acked) dim else ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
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
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onAskArchitect: () -> Unit,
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
        border = BorderStroke(
            1.dp,
            if (mission.status == BotMissionStatus.PAUSED_FOR_USER) MaterialTheme.colorScheme.tertiary else rule,
        ),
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
            if (mission.status == BotMissionStatus.PAUSED_FOR_USER) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "Satır İçi Onay Gerekli",
                            style = Mono.tiny,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                        Text(
                            mission.pauseReason ?: "Devam etmeden önce kullanıcı onayı veya kilitli mimar yönlendirmesi gerekiyor.",
                            style = MaterialTheme.typography.bodySmall,
                            color = ink,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ActionChipButton(Icons.Outlined.Check, "Onayla", onApprove)
                            ActionChipButton(Icons.Outlined.Close, "Reddet", onReject)
                            ActionChipButton(Icons.Outlined.Psychology, "Mimara Sor", onAskArchitect)
                        }
                    }
                }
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
