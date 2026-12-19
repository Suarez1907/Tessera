package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.ui.platform.testTag
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.Pricing
import com.suarez.coder.bots.BotMission
import com.suarez.coder.bots.BotMissionStatus
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.data.ProjectProfile
import com.suarez.coder.data.SessionMeta
import com.suarez.coder.tools.GitHub
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSpatialShapes
import com.suarez.coder.ui.vps.UnifiedThread
import com.suarez.coder.ui.vps.UnifiedThreadBadge
import com.suarez.coder.ui.vps.UnifiedThreadFilter
import com.suarez.coder.ui.vps.UnifiedThreadKind
import com.suarez.coder.ui.vps.buildUnifiedThreads
import com.suarez.coder.ui.vps.filterUnifiedThreads
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- History drawer ----

private val TECHNICAL_TITLE_PREFIX = Regex(
    """^(?:hedef\s+dal|hedef\s+repo|hedef\s+branch|target\s+branch)\s*[:：]\s*\S+(?:\s*[:·\-–—]\s*)?""",
    RegexOption.IGNORE_CASE,
)

/** Uzun teknik önekleri (Hedef dal:, [sched:…], @handle, ccr-…, markdown) görsel olarak ayıklar. */
internal fun readableSessionTitle(raw: String): String {
    var t = raw.trim()
    t = t.replace(Regex("\\[sched:[^\\]]*\\]", RegexOption.IGNORE_CASE), " ")
    t = t.replace(Regex("^\\[[^\\]]{1,80}\\]\\s*"), "")
    t = t.replace(Regex("^@\\S+\\s*"), "")
    repeat(3) {
        val next = TECHNICAL_TITLE_PREFIX.replace(t, "")
        if (next == t) return@repeat
        t = next.trim()
    }
    t = t.replace(Regex("^(ccr-[0-9a-f-]{6,}|(feat|evo|research|fix|bot)/[\\w./-]+)\\s*[:·\\-–—]?\\s*", RegexOption.IGNORE_CASE), "")
    t = t.replace("**", "").replace("__", "").replace(Regex("^#{1,6}\\s*"), "")
    t = t.replace(Regex("\\s+"), " ").trim()
    return t.ifBlank { "Adsız sohbet" }
}

@Composable
private fun DrawerPill(text: String, accent: Color) {
    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.14f)) {
        Text(
            text,
            style = Mono.tiny,
            color = accent,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun DrawerSessionCard(
    active: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else Color.Transparent)
            .clickable(onClick = onClick),
    ) {
        content()
    }
}

@Composable
fun HistoryDrawer(
    vm: ChatViewModel,
    onOpen: (String) -> Unit,
    onNewChat: () -> Unit,
    onDashboard: () -> Unit,
    onOpenBot: ((BotProfile, BotMission?) -> Unit)? = null,
    onOpenKonsey: (() -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    var tab by remember { mutableStateOf(0) }
    var results by remember { mutableStateOf<List<SessionMeta>?>(null) }
    var confirmDelete by remember { mutableStateOf<SessionMeta?>(null) }
    LaunchedEffect(query, vm.sessions) {
        if (query.isBlank()) { results = null; return@LaunchedEffect }
        delay(250)
        results = vm.searchSessions(query)
    }
    val list = results ?: vm.sessions
    var threadFilter by remember { mutableStateOf(UnifiedThreadFilter.ALL) }
    var vpsJobDialogOpen by remember { mutableStateOf(false) }
    val sessionsById = remember(list) { list.associateBy { it.id } }
    // Sohbet satırları arama sonucundan gelir; sorgu yalnızca VPS işi satırlarını yerel olarak süzer.
    val visibleThreads =
        remember(list, vm.vpsJobs.jobs, threadFilter, query) {
            filterUnifiedThreads(buildUnifiedThreads(list, vm.vpsJobs.jobs), threadFilter, query)
        }
    LaunchedEffect(tab, vm.settingsVersion) {
        if (tab == 0 && vm.isVpsConfiguredForAutopilot()) vm.vpsJobs.refresh()
    }
    // Store reads run on IO; the drawer opens at once and fills in a frame later.
    val profiles by produceState(initialValue = emptyList<com.suarez.coder.bots.BotProfile>(), vm.botsVersion) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.botProfileStore.all() }
    }
    val missions by produceState(initialValue = emptyList<com.suarez.coder.bots.BotMission>(), vm.botsVersion) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { vm.botQueueStore.all().sortedByDescending { it.updatedAt } }
    }
    val fmt = remember { SimpleDateFormat("d MMM HH:mm", Locale("tr")) }

    val isDark = LocalIsDark.current
    ModalDrawerSheet(
        drawerContainerColor = if (isDark) MaterialTheme.colorScheme.background else Color.White,
    ) {
        SystemBarsEffect()
        Column(Modifier.fillMaxHeight().statusBarsPadding().padding(horizontal = 14.dp)) {
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.ui_sohbetler), style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(horizontal = 4.dp))
            Text(
                "${vm.sessions.size} kayıtlı sohbet",
                style = MaterialTheme.typography.bodySmall, color = coder.muted,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(if (isDark) SapphirePalette.Panel else Color(0xFFF0F2F5)).padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                DrawerTabPill("Sohbetler", tab == 0, Modifier.weight(1f)) { tab = 0 }
                DrawerTabPill("Botlar", tab == 1, Modifier.weight(1f)) { tab = 1 }
            }
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth().height(52.dp),
                shape = RoundedCornerShape(16.dp),
                elevation = ButtonDefaults.buttonElevation(defaultElevation = 2.dp, pressedElevation = 0.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_yeni_sohbet), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                query, { query = it },
                placeholder = { Text(stringResource(R.string.ui_ara_baslik_repo_icerik)) },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp)) },
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = coder.border,
                    unfocusedContainerColor = if (isDark) SapphirePalette.Panel.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.82f),
                    focusedContainerColor = if (isDark) SapphirePalette.Panel.copy(alpha = 0.86f) else Color.White.copy(alpha = 0.94f),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val qTrim = query.trim()
                val showKonseyPinned = tab == 0 && (
                    qTrim.isBlank() ||
                        "konsey".contains(qTrim, ignoreCase = true) ||
                        vm.konseyState.topic.contains(qTrim, ignoreCase = true) ||
                        vm.konseyConfig.chairman.model.contains(qTrim, ignoreCase = true)
                    )
                if (showKonseyPinned) {
                    item(key = "pinned-konsey") {
                        PinnedKonseyDrawerRow(
                            active = vm.konseyOpen,
                            isDark = isDark,
                            preview = vm.konseyListPreview(),
                            isDebateActive = vm.konseyState.isDebateActive,
                            unreadCount = vm.konseyState.unreadCount,
                            onClick = { onOpenKonsey?.invoke() ?: vm.openKonsey() },
                        )
                    }
                }
                if (tab == 0) item(key = "thread-filter") {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(if (isDark) SapphirePalette.Panel else Color(0xFFF0F2F5)).padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        UnifiedThreadFilter.entries.forEach { f ->
                            DrawerTabPill(f.label, threadFilter == f, Modifier.weight(1f)) { threadFilter = f }
                        }
                    }
                }
                if (tab == 0 && visibleThreads.isEmpty()) item {
                    Text(if (query.isBlank()) "Henüz kayıtlı sohbet yok." else "Sonuç yok.", style = MaterialTheme.typography.bodySmall,
                        color = coder.muted, modifier = Modifier.padding(8.dp))
                }
                if (tab == 0) items(visibleThreads, key = { "${it.kind}-${it.id}" }) { thread ->
                    when (thread.kind) {
                        UnifiedThreadKind.CHAT -> sessionsById[thread.id]?.let { s ->
                            DrawerSessionRow(
                                session = s,
                                badge = thread.badge,
                                active = !vm.konseyOpen && s.id == vm.currentSessionId,
                                isDark = isDark,
                                fmt = fmt,
                                onOpen = { onOpen(s.id) },
                                onDelete = { confirmDelete = s },
                            )
                        }
                        UnifiedThreadKind.VPS_JOB -> DrawerVpsJobRow(
                            thread = thread,
                            isDark = isDark,
                            fmt = fmt,
                            onOpen = {
                                vm.vpsJobs.openJob(thread.id)
                                vpsJobDialogOpen = true
                            },
                        )
                    }
                }
                if (tab == 1 && profiles.isEmpty()) item {
                    Text(stringResource(R.string.ui_bot_profili_bulunamadi), style = MaterialTheme.typography.bodySmall, color = coder.muted, modifier = Modifier.padding(8.dp))
                }
                if (tab == 1) items(profiles, key = { "bot-${it.id}" }) { profile ->
                    val botMissions = missions.filter { it.botId == profile.id }
                    BotProfileDrawerRow(profile, botMissions, onClick = {
                        val latest = botMissions.firstOrNull()
                        if (onOpenBot != null) onOpenBot(profile, latest)
                        else latest?.let { onOpen(it.linkedChatId) }
                    })
                    botMissions.forEach { mission ->
                        BotMissionDrawerRow(mission, onClick = {
                            if (onOpenBot != null) onOpenBot(profile, mission) else onOpen(mission.linkedChatId)
                        })
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                onClick = onDashboard,
                shape = TesseraSpatialShapes.CardShape,
                color = Color.Transparent,
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 8.dp),
            ) {
                Row(
                    Modifier
                        .clip(TesseraSpatialShapes.CardShape)
                        .background(
                            Brush.linearGradient(
                                if (isDark) {
                                    listOf(SapphirePalette.Interactive, SapphirePalette.Panel)
                                } else {
                                    listOf(TesseraSpatialPalette.ChatBg, Color.White)
                                },
                            ),
                        )
                        .border(
                            BorderStroke(
                                0.6.dp,
                                if (isDark) SapphirePalette.SpecularRim else Color.White.copy(alpha = 0.9f),
                            ),
                            TesseraSpatialShapes.CardShape,
                        )
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(coder.cost.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Analytics, contentDescription = null, tint = if (isDark) Color.White else TesseraSpatialPalette.PrimaryBlue, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ui_maliyet_panosu), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(stringResource(R.string.ui_harcama_onbellek_ve_repo_dagilimi), style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    if (vpsJobDialogOpen) {
        VpsJobsDialog(
            vm = vm,
            onDismiss = {
                vm.vpsJobs.closeDetail()
                vpsJobDialogOpen = false
            },
        )
    }
    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.ui_sohbet_silinsin_mi)) },
            text = { Text(stringResource(R.string.uif_ve_ekran_goruntuleri_silinir_harcamasi_m, s.title)) },
            confirmButton = { TextButton(onClick = { vm.deleteSession(s.id); confirmDelete = null }) { Text(stringResource(R.string.ui_sil), color = coder.warn) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
}

@Composable
private fun DrawerSessionRow(
    session: SessionMeta,
    badge: UnifiedThreadBadge,
    active: Boolean,
    isDark: Boolean,
    fmt: SimpleDateFormat,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
) {
    val repoLabel = session.repo.substringAfterLast('/').ifBlank { session.repo }.ifBlank { null }
    DrawerSessionCard(active = active, isDark = isDark, onClick = onOpen) {
        Row(
            Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DrawerAvatar(repoLabel ?: session.title, session.repo.ifBlank { session.id })
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    readableSessionTitle(session.title),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    repoLabel?.let { DrawerPill(it, coder.architect) }
                    if (badge.label.isNotBlank()) DrawerPill(badge.label, badgeAccent(badge))
                    DrawerPill(Pricing.formatUsd(session.costUsd), coder.cost)
                    Text(fmt.format(Date(session.updatedAt)), style = Mono.tiny, color = coder.muted, maxLines = 1, softWrap = false)
                }
            }
            IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, "Sil", tint = coder.muted, modifier = Modifier.size(16.dp)) }
        }
    }
}

/** VPS işi satırı: başlık, dal adı, durum rozeti ve son güncelleme. Dokunmak işi açar / canlı akışa bağlar. */
@Composable
private fun DrawerVpsJobRow(
    thread: UnifiedThread,
    isDark: Boolean,
    fmt: SimpleDateFormat,
    onOpen: () -> Unit,
) {
    DrawerSessionCard(active = false, isDark = isDark, onClick = onOpen) {
        Row(
            Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DrawerAvatar(thread.title, thread.id)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    thread.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    thread.subtitle,
                    style = Mono.micro,
                    color = coder.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    DrawerPill("VPS İşi", coder.architect)
                    if (thread.badge.label.isNotBlank()) DrawerPill(thread.badge.label, badgeAccent(thread.badge))
                    if (thread.sortAtMs > 0L) {
                        Text(fmt.format(Date(thread.sortAtMs)), style = Mono.tiny, color = coder.muted, maxLines = 1, softWrap = false)
                    }
                }
            }
        }
    }
}

@Composable
private fun badgeAccent(badge: UnifiedThreadBadge): Color =
    when (badge) {
        UnifiedThreadBadge.RUNNING -> TesseraSpatialPalette.PrimaryBlue
        UnifiedThreadBadge.COMPLETED -> TesseraSpatialPalette.SuccessEmerald
        UnifiedThreadBadge.FAILED -> coder.warn
        UnifiedThreadBadge.CANCELLED, UnifiedThreadBadge.NONE -> coder.muted
    }

@Composable
private fun PinnedKonseyDrawerRow(
    active: Boolean,
    isDark: Boolean,
    preview: String,
    isDebateActive: Boolean,
    unreadCount: Int,
    onClick: () -> Unit,
) {
    val goldAccent = Color(0xFFD97706)
    val emerald = TesseraSpatialPalette.SuccessEmerald
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = onClick,
        shape = shape,
        color = when {
            active -> MaterialTheme.colorScheme.primary.copy(alpha = 0.09f)
            isDark -> SapphirePalette.Panel.copy(alpha = 0.72f)
            else -> Color(0xFFFDF8EE)
        },
        border = BorderStroke(
            width = 0.7.dp,
            color = if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.35f) else goldAccent.copy(alpha = 0.28f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp)
            .testTag("pinned_konsey_row"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            KonseyCrownAvatar(size = 46.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        "Konsey",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(goldAccent.copy(alpha = 0.14f)),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                Icons.Rounded.PushPin,
                                contentDescription = null,
                                tint = goldAccent,
                                modifier = Modifier.size(10.dp),
                            )
                            Text(
                                "Sabit",
                                style = Mono.micro,
                                color = goldAccent,
                            )
                        }
                    }
                    if (isDebateActive) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(emerald),
                        )
                    }
                }
                Text(
                    preview,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isDebateActive) TesseraSpatialPalette.PrimaryBlue else coder.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (unreadCount > 0) {
                Spacer(Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(TesseraSpatialPalette.PrimaryBlue)
                        .testTag("konsey_unread_badge"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (unreadCount > 99) "99+" else unreadCount.toString(),
                        style = Mono.tiny,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun DrawerTabPill(label: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
        shadowElevation = if (selected && !LocalIsDark.current) 1.dp else 0.dp,
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth().padding(vertical = 9.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.onSurface else coder.muted,
            )
        }
    }
}

@Composable
private fun DrawerAvatar(label: String, seed: String, modifier: Modifier = Modifier) {
    val colors = listOf(Color(0xFF1D6BFF), Color(0xFF7357E8), Color(0xFF0F9D76), Color(0xFFE57936), Color(0xFFD34E73))
    val accent = remember(seed) { colors[Math.floorMod(seed.hashCode(), colors.size)] }
    Box(
        modifier.size(46.dp).clip(RoundedCornerShape(16.dp)).background(accent.copy(alpha = 0.13f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(label.trim().take(1).uppercase().ifBlank { "•" }, color = accent, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        Box(
            Modifier.align(Alignment.BottomEnd).padding(5.dp).size(7.dp).clip(CircleShape).background(accent),
        )
    }
}

@Composable
private fun BotProfileDrawerRow(profile: BotProfile, missions: List<BotMission>, onClick: () -> Unit) {
    val activeCount = missions.count {
        it.status == BotMissionStatus.RUNNING || it.status == BotMissionStatus.CONFIGURING || it.status == BotMissionStatus.QUEUED
    }
    val attentionCount = missions.count {
        it.status == BotMissionStatus.PAUSED_FOR_USER || it.status == BotMissionStatus.WAITING_ARCHITECT
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)
            .padding(start = 10.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DrawerAvatar(profile.name, profile.id)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(profile.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(profile.role.ifBlank { if (profile.readOnly) "Salt-okunur bot" else "Bot profili" }, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (activeCount > 0) DrawerPill("$activeCount canlı", TesseraSpatialPalette.SuccessEmerald)
        if (attentionCount > 0) {
            Spacer(Modifier.width(5.dp))
            DrawerPill("$attentionCount yeni", coder.warn)
        }
    }
}

@Composable
private fun BotMissionDrawerRow(mission: BotMission, onClick: () -> Unit) {
    val statusColor = when (mission.status) {
        BotMissionStatus.RUNNING, BotMissionStatus.CONFIGURING, BotMissionStatus.QUEUED -> TesseraSpatialPalette.SuccessEmerald
        BotMissionStatus.PAUSED_FOR_USER, BotMissionStatus.WAITING_ARCHITECT, BotMissionStatus.FAILED -> coder.warn
        else -> coder.muted
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)
            .padding(start = 54.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(statusColor))
        Column(Modifier.weight(1f)) {
            Text(readableSessionTitle(mission.userIdea), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(mission.status.label, mission.repo.substringAfterLast('/').ifBlank { null }).filterNotNull().joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (mission.status == BotMissionStatus.PAUSED_FOR_USER || mission.status == BotMissionStatus.WAITING_ARCHITECT) {
            DrawerPill("Yanıt", coder.warn)
        }
    }
}

// ---- Project profiles ----

@Composable
fun ProfileSheet(vm: ChatViewModel, onDone: () -> Unit) {
    SystemBarsEffect()
    var editing by remember { mutableStateOf<ProjectProfile?>(null) }
    var tab by remember { mutableStateOf(0) }
    var filter by remember { mutableStateOf("") }
    // Search starts at the owner of the user's default repository (their own account or organization).
    var query by remember {
        mutableStateOf(vm.settings.defaultRepo.ifBlank { vm.settings.contextRepo }.substringBefore('/', "").trim())
    }
    var mine by remember { mutableStateOf<List<RepoPick>?>(null) }
    var mineLoading by remember { mutableStateOf(false) }
    var mineError by remember { mutableStateOf<String?>(null) }
    var mineRetry by remember { mutableStateOf(0) }
    var found by remember { mutableStateOf<List<RepoPick>?>(null) }
    var foundLoading by remember { mutableStateOf(false) }
    var foundError by remember { mutableStateOf<String?>(null) }
    var searchRun by remember { mutableStateOf(0) }
    var selected by remember { mutableStateOf<RepoPick?>(null) }
    var branches by remember { mutableStateOf<List<String>>(emptyList()) }
    var branch by remember { mutableStateOf("") }
    var branchLoading by remember { mutableStateOf(false) }
    var branchError by remember { mutableStateOf<String?>(null) }
    val token = vm.settings.githubToken
    val activeId = vm.settings.activeProfileId

    LaunchedEffect(token, mineRetry) {
        mineLoading = true
        mineError = null
        try {
            mine = GitHub { token }.listUserRepos().map { RepoPick(it.fullName, it.description.orEmpty(), it.defaultBranch) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            mine = emptyList()
            mineError = e.message ?: "Repolar yüklenemedi."
        }
        mineLoading = false
    }
    LaunchedEffect(tab, query, token, searchRun) {
        if (tab != 1) return@LaunchedEffect
        val q = query.trim()
        if (q.isBlank()) {
            found = emptyList(); foundError = null; foundLoading = false
            return@LaunchedEffect
        }
        foundLoading = true
        foundError = null
        delay(350)
        try {
            found = GitHub { token }.searchRepositories(q).map { RepoPick(it.fullName, it.description.orEmpty(), it.defaultBranch) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            found = emptyList()
            foundError = e.message ?: "Arama başarısız."
        }
        foundLoading = false
    }
    val sel = selected
    LaunchedEffect(sel?.fullName, token) {
        if (sel == null) {
            branches = emptyList(); branch = ""; branchError = null; branchLoading = false
            return@LaunchedEffect
        }
        val preferred = vm.profiles.firstOrNull { it.repo == sel.fullName }?.branch?.ifBlank { null }
            ?: sel.defaultBranch.ifBlank { "main" }
        branch = preferred
        branchLoading = true
        branchError = null
        try {
            val list = GitHub { token }.listBranches(sel.fullName)
            branches = (listOf(preferred) + list).distinct()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            branches = listOf(preferred)
            branchError = e.message ?: "Dallar yüklenemedi."
        }
        branchLoading = false
    }

    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp).navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.ui_projeler), style = MaterialTheme.typography.titleMedium)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PickerTab("Repolarım", tab == 0, Modifier.weight(1f)) { tab = 0 }
            PickerTab("GitHub'da Ara", tab == 1, Modifier.weight(1f)) { tab = 1 }
        }
        OutlinedTextField(
            if (tab == 0) filter else query,
            { if (tab == 0) filter = it else query = it },
            placeholder = { Text(if (tab == 0) "Repolarımda filtrele" else "GitHub'da ara: Suarez1907") },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp)) },
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedBorderColor = coder.border,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        val loading = if (tab == 0) mineLoading else foundLoading
        val error = if (tab == 0) mineError else foundError
        val source = (if (tab == 0) mine else found) ?: emptyList()
        val f = filter.trim()
        val list = if (tab == 0 && f.isNotBlank())
            source.filter { it.fullName.contains(f, true) || it.description.contains(f, true) }
        else source
        if (error != null) {
            RepoHint(error, false)
            OutlinedButton(onClick = { if (tab == 0) mineRetry++ else searchRun++ }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ui_tekrar_dene))
            }
        } else if (loading && list.isEmpty()) {
            RepoHint("Yükleniyor…", true)
        } else if (list.isEmpty()) {
            RepoHint(if (tab == 1 && query.isBlank()) "Aramak için bir kullanıcı ya da repo adı yaz." else "Repo bulunamadı.", false)
        } else {
            list.take(40).forEach { r -> RepoRow(r, r.fullName == sel?.fullName) { selected = r } }
        }
        if (sel != null) {
            Text(stringResource(R.string.uif_dal, sel.fullName), style = Mono.small, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (branchLoading) RepoHint("Dallar yükleniyor…", true)
            branchError?.let { Text(it, style = Mono.tiny, color = coder.warn) }
            branches.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { b -> BranchChip(b, b == branch, Modifier.weight(1f)) { branch = b } }
                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            Button(
                onClick = { vm.selectRepoAndBranch(sel.fullName, branch.ifBlank { sel.defaultBranch }); onDone() },
                enabled = branch.isNotBlank() || sel.defaultBranch.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
            ) { Text(stringResource(R.string.ui_sec_ve_etkinlestir), fontWeight = FontWeight.SemiBold) }
        }
        Spacer(Modifier.height(4.dp))
        Text(stringResource(R.string.ui_kayitli_profiller), style = MaterialTheme.typography.titleSmall, color = coder.muted)
        vm.profiles.forEach { p ->
            val active = p.id == activeId
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (active) coder.architect.copy(alpha = 0.6f) else coder.border),
                modifier = Modifier.fillMaxWidth().clickable { vm.activateProfile(p.id); onDone() },
            ) {
                Row(Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Folder, contentDescription = null, tint = if (active) coder.architect else coder.muted, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.repo.ifBlank { "(repo yok)" }, style = Mono.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                p.branch.ifBlank { null },
                                p.architectModel.ifBlank { null }?.let { "Mimar ${shortModel(it.substringAfter('/'))}" },
                                p.editorModel.ifBlank { null }?.let { "Uyg ${shortModel(it.substringAfter('/'))}" },
                                p.contextFiles.size.takeIf { it > 0 }?.let { "$it dosya" },
                                p.instructions.ifBlank { null }?.let { "talimat" },
                            ).joinToString(" · ").ifBlank { "varsayılan ayarlar" },
                            style = Mono.tiny, color = coder.muted, maxLines = 1,
                        )
                    }
                    TextButton(onClick = { editing = p }) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Düzenle", tint = coder.muted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        OutlinedButton(onClick = { editing = ProjectProfile() }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.ui_manuel_yeni_profil))
        }
    }
    editing?.let { p ->
        ProfileEditor(p, canDelete = vm.profiles.size > 1 && vm.profiles.any { it.id == p.id },
            onSave = { vm.saveProfile(it); editing = null },
            onDelete = { vm.deleteProfile(p.id); editing = null },
            onDismiss = { editing = null })
    }
}

private data class RepoPick(val fullName: String, val description: String, val defaultBranch: String)

@Composable
private fun PickerTab(label: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (active) coder.architect.copy(alpha = 0.6f) else coder.border),
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
            Text(
                label, style = Mono.small,
                color = if (active) coder.architect else coder.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun RepoHint(text: String, busy: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (busy) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = coder.architect)
        Text(text, style = Mono.small, color = coder.muted)
    }
}

@Composable
private fun RepoRow(r: RepoPick, selected: Boolean, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (selected) coder.architect.copy(alpha = 0.6f) else coder.border),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Folder, contentDescription = null, tint = if (selected) coder.architect else coder.muted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(r.fullName, style = Mono.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    r.description.ifBlank { r.defaultBranch.ifBlank { "GitHub" } },
                    style = Mono.tiny, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BranchChip(name: String, active: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, if (active) coder.architect.copy(alpha = 0.6f) else coder.border),
        modifier = modifier,
    ) {
        Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
            Text(
                name, style = Mono.tiny,
                color = if (active) coder.architect else coder.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ProfileEditor(p: ProjectProfile, canDelete: Boolean, onSave: (ProjectProfile) -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    var repo by remember { mutableStateOf(p.repo) }
    var branch by remember { mutableStateOf(p.branch) }
    var instr by remember { mutableStateOf(p.instructions) }
    var arch by remember { mutableStateOf(p.architectModel) }
    var editor by remember { mutableStateOf(p.editorModel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (p.repo.isBlank()) "Yeni profil" else "Profili düzenle") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(repo, { repo = it }, label = { Text(stringResource(R.string.ui_repo_sahip_isim)) }, singleLine = true, textStyle = Mono.body)
                OutlinedTextField(branch, { branch = it }, label = { Text(stringResource(R.string.ui_varsayilan_branch_istege_bagli)) }, singleLine = true, textStyle = Mono.body)
                OutlinedTextField(instr, { instr = it }, label = { Text(stringResource(R.string.ui_proje_talimatlari)) }, minLines = 3)
                OutlinedTextField(arch, { arch = it }, label = { Text(stringResource(R.string.ui_mimar_modeli_bos_genel_ayar)) }, singleLine = true, textStyle = Mono.small,
                    placeholder = { Text(stringResource(R.string.ui_gemini_gemini_4_hydrogen), style = Mono.small) })
                OutlinedTextField(editor, { editor = it }, label = { Text(stringResource(R.string.ui_uygulayici_modeli_bos_genel_ayar)) }, singleLine = true, textStyle = Mono.small,
                    placeholder = { Text(stringResource(R.string.ui_gemini_gemini_3_8_flash), style = Mono.small) })
                if (canDelete) TextButton(onClick = onDelete) { Text(stringResource(R.string.ui_profili_sil), color = coder.warn) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(p.copy(repo = repo.trim().removePrefix("https://github.com/").trim('/'), branch = branch.trim(),
                    instructions = instr, architectModel = arch.trim(), editorModel = editor.trim()))
            }, enabled = repo.isNotBlank()) { Text(stringResource(R.string.ui_kaydet)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_vazgec)) } },
    )
}

// ---- Cost dashboard ----

@Composable
fun CostDashboard(vm: ChatViewModel, onDismiss: () -> Unit) {
    var data by remember { mutableStateOf<CostBreakdown?>(null) }
    var finops by remember { mutableStateOf<com.suarez.coder.cost.FinOpsReport.Summary?>(null) }
    LaunchedEffect(Unit) {
        data = vm.costBreakdown()
        finops = vm.finOpsSummary()
    }
    val rate = vm.settings.usdTry
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        SystemBarsEffect()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 8.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Kapat") }
                    Text(stringResource(R.string.ui_maliyet_panosu), style = MaterialTheme.typography.headlineMedium)
                }
                val d = data
                if (d == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(stringResource(R.string.ui_hesaplaniyor), color = coder.muted) }
                    return@Column
                }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatCard("Toplam", d.totalUsd, rate, Modifier.weight(1f))
                        StatCard("Bu ay", d.monthUsd, rate, Modifier.weight(1f))
                    }
                    finops?.let { FinOpsSavingsCard(it) }
                    DashGroup("Önbellek isabeti") {
                        Text(d.cacheHitRate?.let { "%${(it * 100).toInt()}" } ?: "–", style = Mono.body.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize, fontFeatureSettings = "tnum"),
                            color = d.cacheHitRate?.let { if (it >= 0.6) coder.cacheGood else if (it >= 0.3) coder.cacheMid else coder.muted } ?: coder.muted)
                        Text(stringResource(R.string.ui_onbellekten_okunan_giris_tokeni_orani_ka), style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    }
                    DashGroup("Repo bazında") {
                        if (d.byRepo.isEmpty()) Text(stringResource(R.string.ui_kayit_yok), color = coder.muted)
                        d.byRepo.forEach { (repo, usd, hit) ->
                            BarRow(repo, usd, d.totalUsd, rate, hit?.let { "önbellek %${(it * 100).toInt()}" })
                        }
                    }
                    DashGroup("Rol dağılımı") {
                        d.byRole.forEach { (role, usd) -> BarRow(role, usd, d.totalUsd, rate, null) }
                    }
                    DashGroup("Aylar") {
                        d.byMonth.forEach { (m, usd) -> BarRow(m, usd, d.byMonth.maxOf { it.second }, rate, null) }
                    }
                    Text(stringResource(R.string.uif_tutarlar_kayit_anindaki_fiyatlarla_hesap, rate),
                        style = MaterialTheme.typography.bodySmall, color = coder.muted)
                }
            }
        }
    }
}

@Composable
private fun StatCard(title: String, usd: Double, rate: Double, modifier: Modifier) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, coder.border, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(Pricing.formatUsd(usd), style = Mono.body.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize, fontFeatureSettings = "tnum"), color = coder.cost, maxLines = 1)
        Text(Pricing.formatTry(usd * rate), style = Mono.small.copy(fontFeatureSettings = "tnum"), color = coder.muted, maxLines = 1)
    }
}

@Composable
private fun DashGroup(title: String, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, coder.border, shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

@Composable
private fun BarRow(label: String, usd: Double, max: Double, rate: Double, extra: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(Pricing.formatUsd(usd), style = Mono.small.copy(fontFeatureSettings = "tnum"), color = coder.cost)
            Text(stringResource(R.string.ui_text) + Pricing.formatTry(usd * rate), style = Mono.tiny.copy(fontFeatureSettings = "tnum"), color = coder.muted)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
            val f = if (max > 0) (usd / max).toFloat().coerceIn(0f, 1f) else 0f
            Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(50)).background(coder.architect))
        }
        if (extra != null) Text(extra, style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
}
