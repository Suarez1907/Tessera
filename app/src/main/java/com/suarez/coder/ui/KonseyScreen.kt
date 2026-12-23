@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.bots.BotMission
import com.suarez.coder.council.ChairmanVerdict
import com.suarez.coder.council.ConsensusState
import com.suarez.coder.council.KonseyConfig
import com.suarez.coder.council.KonseyMessage
import com.suarez.coder.council.KonseyMessageKind
import com.suarez.coder.council.KonseyPhase
import com.suarez.coder.council.KonseyState
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import java.util.Locale

/**
 * Distinct golden-violet crown emblem for the pinned Konsey room and verdict card.
 */
@Composable
internal fun KonseyCrownAvatar(
    size: Dp = 46.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .size(size)
                .clip(RoundedCornerShape((size.value * 0.34f).dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color(0xFFF59E0B).copy(alpha = 0.22f),
                            Color(0xFF7C3AED).copy(alpha = 0.18f),
                        ),
                    ),
                ),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(size * 0.50f)) {
            val w = this.size.width
            val h = this.size.height
            val path =
                Path().apply {
                    moveTo(w * 0.10f, h * 0.78f)
                    lineTo(w * 0.14f, h * 0.28f)
                    lineTo(w * 0.36f, h * 0.54f)
                    lineTo(w * 0.50f, h * 0.18f)
                    lineTo(w * 0.64f, h * 0.54f)
                    lineTo(w * 0.86f, h * 0.28f)
                    lineTo(w * 0.90f, h * 0.78f)
                    close()
                }
            drawPath(
                path = path,
                color = Color(0xFFD97706),
                style =
                    Stroke(
                        width = (size.value * 0.055f).dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
            )
            drawLine(
                color = Color(0xFFD97706),
                start =
                    androidx.compose.ui.geometry
                        .Offset(w * 0.14f, h * 0.89f),
                end =
                    androidx.compose.ui.geometry
                        .Offset(w * 0.86f, h * 0.89f),
                strokeWidth = (size.value * 0.055f).dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

/**
 * Distinct colored geometric avatar for each council seat.
 */
@Composable
internal fun KonseyGeometricAvatar(
    label: String,
    color: Color,
    size: Dp = 32.dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .size(size)
                .clip(RoundedCornerShape((size.value * 0.32f).dp))
                .background(color.copy(alpha = 0.14f))
                .border(0.8.dp, color.copy(alpha = 0.38f), RoundedCornerShape((size.value * 0.32f).dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text =
                label
                    .trim()
                    .take(1)
                    .uppercase()
                    .ifBlank { "K" },
            color = color,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.42f).sp,
        )
        Box(
            modifier =
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding((size.value * 0.10f).dp)
                    .size((size.value * 0.18f).dp)
                    .clip(CircleShape)
                    .background(color),
        )
    }
}

/**
 * Messenger-style multi-LLM group debate room ("Konsey").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KonseyScreen(
    vm: ChatViewModel,
    onBack: () -> Unit,
    onOpenKodcuMission: (BotMission) -> Unit = {},
    dockVisible: Boolean = false,
) {
    val isDark = LocalIsDark.current
    val state = vm.konseyState
    val config = vm.konseyConfig
    var input by rememberSaveable { mutableStateOf("") }
    var showConfigSheet by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val composerFocus = remember { FocusRequester() }

    LaunchedEffect(state.messages.size, state.isDebateActive, state.activeSpeakerPreview.isNotBlank()) {
        val total = state.messages.size + if (state.isDebateActive) 1 else 0
        if (total > 0) {
            listState.animateScrollToItem(total - 1)
        }
    }

    Scaffold(
        containerColor = if (isDark) SapphirePalette.Obsidian else Color.White,
        contentColor = MaterialTheme.colorScheme.onBackground,
        topBar = {
            KonseyTopBar(
                config = config,
                state = state,
                isDark = isDark,
                onBack = onBack,
                onOpenRoster = { showConfigSheet = true },
                onClearAgenda = { showClearConfirm = true },
            )
        },
    ) { pad ->
        Column(
            modifier =
                Modifier
                    .padding(pad)
                    .fillMaxSize()
                    .imePadding(),
        ) {
            LazyColumn(
                state = listState,
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.messages.isEmpty() && !state.isDebateActive) {
                    item(key = "konsey-empty") {
                        KonseyEmptyState(
                            config = config,
                            isDark = isDark,
                            onPickTopic = { prompt -> input = prompt },
                            onEditRoster = { showConfigSheet = true },
                        )
                    }
                }

                items(state.messages, key = { it.id }) { msg ->
                    when (msg.kind) {
                        KonseyMessageKind.USER_TOPIC,
                        KonseyMessageKind.USER_INTERVENTION,
                        -> {
                            KonseyUserBubble(
                                msg = msg,
                                isDark = isDark,
                            )
                        }

                        KonseyMessageKind.MEMBER_ROUND_1,
                        KonseyMessageKind.MEMBER_ROUND_2,
                        KonseyMessageKind.MEMBER_REVISION,
                        -> {
                            KonseyMemberBubble(
                                msg = msg,
                                isDark = isDark,
                            )
                        }

                        KonseyMessageKind.SYSTEM_STATUS -> {
                            KonseySystemStatusPill(
                                text = msg.text,
                                isError = msg.isError,
                                isDark = isDark,
                            )
                        }

                        KonseyMessageKind.CHAIRMAN_VERDICT -> {
                            val verdict = msg.verdict
                            val latestVerdictId = state.latestVerdict?.verdictId
                            if (verdict != null) {
                                KonseyVerdictCard(
                                    verdict = verdict,
                                    isDark = isDark,
                                    canExtendRound =
                                        !state.isDebateActive &&
                                            verdict.consensusState != ConsensusState.APPROVED &&
                                            verdict.verdictId == latestVerdictId,
                                    onApprove = { vm.approveKonseyVerdict(verdict.verdictId) },
                                    onRevise = {
                                        vm.startKonseyRevision(verdict.verdictId)
                                        runCatching { composerFocus.requestFocus() }
                                    },
                                    onExtendRound = { vm.extendKonseyByOneRound() },
                                    onSendToKodcu = {
                                        vm.sendKonseyVerdictToKodcu(verdict.verdictId, onOpenKodcuMission)
                                    },
                                )
                            } else {
                                KonseyMemberBubble(msg = msg, isDark = isDark)
                            }
                        }
                    }
                }

                if (state.isDebateActive && state.activeSpeakerPreview.isNotBlank()) {
                    val streamKind =
                        if (state.currentRound >= 2) {
                            KonseyMessageKind.MEMBER_ROUND_2
                        } else {
                            KonseyMessageKind.MEMBER_ROUND_1
                        }
                    item(key = "konsey-live-stream") {
                        KonseyMemberBubble(
                            msg =
                                KonseyMessage(
                                    id = "live-stream",
                                    agendaId = state.agendaId,
                                    kind = streamKind,
                                    round = state.currentRound.coerceAtLeast(1),
                                    senderName = state.activeSpeakerName ?: "Konsey",
                                    senderModelKey = state.activeSpeakerModel.orEmpty(),
                                    senderLens = "Yazıyor",
                                    avatarColorHex = state.activeSpeakerColorHex,
                                    text = state.activeSpeakerPreview,
                                ),
                            isDark = isDark,
                        )
                    }
                }
            }

            if (state.isDebateActive) {
                KonseyLiveStatusBar(
                    state = state,
                    isDark = isDark,
                    onTogglePause = { vm.toggleKonseyPause() },
                    onExtendRound = { vm.extendKonseyByOneRound() },
                    onChairmanNow = { vm.requestKonseyChairmanNow() },
                )
            }

            if (vm.konseyRevisionTargetVerdictId != null) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFFF59E0B).copy(alpha = if (isDark) 0.16f else 0.10f),
                    border = BorderStroke(0.6.dp, Color(0xFFF59E0B).copy(alpha = 0.36f)),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "Revize modu · Geri bildirimin üyeler ve Başkan tarafından işlenecek",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = { vm.cancelKonseyRevision() },
                            modifier = Modifier.size(24.dp),
                        ) {
                            Icon(Icons.Rounded.Close, contentDescription = "Revizeyi iptal et", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            val dockClearance by animateDpAsState(
                targetValue = if (dockVisible) 76.dp else 10.dp,
                animationSpec = TesseraMotion.dockSpring,
                label = "konseyComposerDockClearance",
            )

            if (vm.attachments.isNotEmpty() || vm.docs.isNotEmpty()) {
                Column(Modifier.padding(horizontal = 16.dp)) {
                    if (vm.attachments.isNotEmpty()) {
                        Text(
                            "${vm.attachments.size}/${ImagePrep.MAX_IMAGES} görsel",
                            style = Plain.tiny,
                            color = coder.muted,
                        )
                    }
                    if (vm.docs.isNotEmpty()) {
                        ChatDocChips(vm.docs.map { it.name }) { name ->
                            vm.docs.firstOrNull { it.name == name }?.let { vm.removeDocument(it.id) }
                        }
                    }
                }
            }
            ChatAttachmentBar(
                photoCount = vm.attachments.size,
                hasTranscript = state.messages.isNotEmpty(),
                onPhotos = { vm.addImages(it) },
                onDocuments = { vm.addDocuments(it) },
                onShareTranscript = { vm.shareKonseyTranscript() },
                modifier = Modifier.padding(horizontal = 16.dp),
            )
            KonseyComposerBar(
                input = input,
                isDebateActive = state.isDebateActive,
                isRevisionMode = vm.konseyRevisionTargetVerdictId != null,
                isDark = isDark,
                focusRequester = composerFocus,
                dockClearance = dockClearance,
                onInputChanged = { input = it },
                onSend = {
                    val text = input
                    if (text.isNotBlank() || vm.docs.any { it.text != null }) {
                        vm.sendKonseyMessage(text)
                        input = ""
                    }
                },
                onStop = { vm.stopKonseyDebate() },
            )
        }
    }

    if (showConfigSheet) {
        ModalBottomSheet(
            onDismissRequest = { showConfigSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            KonseyConfigSheet(vm = vm, onDismiss = { showConfigSheet = false })
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.ui_tartisma_temizlensin_mi)) },
            text = { Text(stringResource(R.string.ui_konsey_gundemi_temizlenir_ve_yeni_bir_fi)) },
            confirmButton = {
                TextButton(onClick = {
                    vm.clearKonseyAgenda()
                    showClearConfirm = false
                }) {
                    Text(stringResource(R.string.ui_temizle), color = coder.warn)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(stringResource(R.string.ui_vazgec)) }
            },
        )
    }
}

@Composable
private fun KonseyTopBar(
    config: KonseyConfig,
    state: KonseyState,
    isDark: Boolean,
    onBack: () -> Unit,
    onOpenRoster: () -> Unit,
    onClearAgenda: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                modifier =
                    Modifier
                        .size(38.dp)
                        .background(if (isDark) SapphirePalette.Interactive else Color(0xFFF0F2F5), CircleShape)
                        .pressScale(hapticOnPress = false),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Sohbetler",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    modifier = Modifier.size(20.dp),
                )
            }

            Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                Surface(
                    onClick = onOpenRoster,
                    shape = RoundedCornerShape(50),
                    color = if (isDark) SapphirePalette.Panel else Color.White,
                    border = BorderStroke(0.7.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth(0.96f),
                ) {
                    Row(
                        Modifier.padding(start = 6.dp, end = 12.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        KonseyCrownAvatar(size = 34.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                "Konsey · ${config.seats.size} Üye",
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                if (state.isDebateActive) {
                                    state.phaseHeadline()
                                } else {
                                    "Başkan: ${shortModel(config.chairmanLabel())} · ${config.debateRounds} tur"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.isDebateActive) TesseraSpatialPalette.PrimaryBlue else coder.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(stringResource(R.string.ui_text_5), style = MaterialTheme.typography.titleLarge, color = coder.muted)
                    }
                }
            }

            Box {
                IconButton(
                    onClick = { menuOpen = true },
                    modifier =
                        Modifier
                            .size(38.dp)
                            .background(if (isDark) SapphirePalette.Interactive else Color(0xFFF0F2F5), CircleShape)
                            .pressScale(hapticOnPress = false)
                            .testTag("konsey_menu_button"),
                ) {
                    Icon(
                        Icons.Filled.MoreVert,
                        contentDescription = "Konsey menüsü",
                        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                        modifier = Modifier.size(20.dp),
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ui_uye_baskan_kadrosu)) },
                        leadingIcon = { Icon(Icons.Outlined.Group, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onOpenRoster()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.ui_tartismayi_temizle_yeni_gundem)) },
                        leadingIcon = { Icon(Icons.Outlined.DeleteSweep, contentDescription = null) },
                        onClick = {
                            menuOpen = false
                            onClearAgenda()
                        },
                    )
                }
            }
        }

        // Compact seat-dots + session cost/token summary chip
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                modifier =
                    Modifier
                        .weight(1f)
                        .clickable(onClick = onOpenRoster)
                        .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                config.seats.forEach { seat ->
                    val seatColor = Color(seat.avatarColorHex)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(seatColor),
                        )
                        Text(
                            seat.shortLabel().take(12),
                            style = Plain.micro,
                            color = coder.muted,
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            Surface(
                shape = RoundedCornerShape(50),
                color = if (isDark) SapphirePalette.Interactive else Color(0xFFF2F3F5),
                modifier = Modifier.testTag("konsey_cost_chip"),
            ) {
                Text(
                    state.stats.compactLabel(),
                    style = Plain.micro,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
private fun KonseyEmptyState(
    config: KonseyConfig,
    isDark: Boolean,
    onPickTopic: (String) -> Unit,
    onEditRoster: () -> Unit,
) {
    val starters =
        listOf(
            "Mimari Karar" to "Offline-first senkronizasyon için CRDT mi yoksa event-sourced SQLite kuyruğu mu seçmeliyiz?",
            "Ürün ve maliyet" to "Uygulama içi ücretsiz kotayı korurken Pro abonelik değerini nasıl konumlandırmalıyız?",
            "Performans / Risk" to "Çoklu LLM ajan döngüsünde gecikme ve maliyeti %40 azaltmak için hangi mimari adımı önceliklendirelim?",
        )
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        KonseyCrownAvatar(size = 64.dp)
        Text(stringResource(R.string.ui_konsey), style = MaterialTheme.typography.headlineMedium)
        Text(
            "${config.seats.size} model ${config.debateRounds} tur tartışır, anonim oylar; ${shortModel(config.chairmanLabel())} nihai kararı sentezler.",
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
        )

        Surface(
            onClick = onEditRoster,
            shape = RoundedCornerShape(16.dp),
            color = if (isDark) SapphirePalette.Panel else Color(0xFFF7F8FA),
            border = BorderStroke(0.6.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Aktif Koltuklar (Düzenlemek için dokun)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = coder.muted,
                )
                config.seats.forEach { seat ->
                    val c = Color(seat.avatarColorHex)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(c))
                        Text(seat.shortLabel(), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        if (seat.lens.isNotBlank()) {
                            Text("· ${seat.lens}", style = MaterialTheme.typography.labelSmall, color = c)
                        }
                        Spacer(Modifier.weight(1f))
                        Text(seat.modelRef.provider.label, style = Plain.micro, color = coder.muted)
                    }
                }
            }
        }

        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            starters.forEach { (title, prompt) ->
                Surface(
                    onClick = { onPickTopic(prompt) },
                    shape = RoundedCornerShape(16.dp),
                    color = if (isDark) SapphirePalette.Panel else Color.White,
                    border = BorderStroke(0.6.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
                    modifier = Modifier.fillMaxWidth().pressScale(hapticOnPress = false),
                ) {
                    Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                        Text(
                            prompt,
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KonseyUserBubble(
    msg: KonseyMessage,
    isDark: Boolean,
) {
    val isIntervention = msg.kind == KonseyMessageKind.USER_INTERVENTION
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (isIntervention) {
            Text(
                "Canlı Müdahale",
                style = MaterialTheme.typography.labelSmall,
                color = TesseraSpatialPalette.PrimaryBlue,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(end = 6.dp, bottom = 3.dp),
            )
        }
        Surface(
            shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
            color = if (isDark) SapphirePalette.UserBubble else Color(0xFF1684F8),
            modifier = Modifier.padding(start = 42.dp),
        ) {
            SelectionContainer {
                Text(
                    msg.text,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (isDark) SapphirePalette.TextPrimary else Color.White,
                )
            }
        }
    }
}

@Composable
private fun KonseyMemberBubble(
    msg: KonseyMessage,
    isDark: Boolean,
) {
    val accent = Color(msg.avatarColorHex)
    val roundLabel =
        when (msg.kind) {
            KonseyMessageKind.MEMBER_ROUND_1 -> "Tur 1"
            KonseyMessageKind.MEMBER_ROUND_2 -> "Tur ${msg.round.coerceAtLeast(2)}"
            KonseyMessageKind.MEMBER_REVISION -> "Revize"
            else -> ""
        }
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        KonseyGeometricAvatar(
            label = msg.senderName,
            color = accent,
            size = 32.dp,
            modifier = Modifier.padding(top = 4.dp),
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                Text(
                    msg.senderName,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                if (msg.senderLens.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = accent.copy(alpha = if (isDark) 0.18f else 0.11f),
                    ) {
                        Text(
                            msg.senderLens,
                            style = MaterialTheme.typography.labelSmall,
                            color = accent,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                if (roundLabel.isNotBlank()) {
                    Text(roundLabel, style = Plain.micro, color = coder.muted)
                }
                if (msg.senderModelKey.isNotBlank()) {
                    Text(
                        msg.senderModelKey.substringAfter('/'),
                        style = Plain.micro,
                        color = coder.muted,
                        maxLines = 1,
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(6.dp, 18.dp, 18.dp, 18.dp),
                color = if (isDark) SapphirePalette.Panel else Color(0xFFF2F3F5),
                border = if (isDark) BorderStroke(0.5.dp, SapphirePalette.SpecularRim) else null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 11.dp)) {
                    MarkdownText(msg.text)
                }
            }
        }
    }
}

@Composable
private fun KonseySystemStatusPill(
    text: String,
    isError: Boolean,
    isDark: Boolean,
) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            shape = RoundedCornerShape(50),
            color =
                when {
                    isError -> coder.warn.copy(alpha = if (isDark) 0.18f else 0.10f)
                    isDark -> SapphirePalette.Interactive
                    else -> Color(0xFFF2F3F5)
                },
            border = if (isError) BorderStroke(0.6.dp, coder.warn.copy(alpha = 0.35f)) else null,
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = if (isError) coder.warn else coder.muted,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
    }
}

/**
 * Clean white Messenger bordered decision card posted by the Konsey Başkanı (Chairman).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun KonseyVerdictCard(
    verdict: ChairmanVerdict,
    isDark: Boolean,
    canExtendRound: Boolean = false,
    onApprove: () -> Unit,
    onRevise: () -> Unit,
    onExtendRound: (() -> Unit)? = null,
    onSendToKodcu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val cardColor = if (isDark) MaterialTheme.colorScheme.surface else Color.White
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.72f else 0.85f)
    val emerald = Color(0xFF0F9D76)

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = cardColor,
        border = BorderStroke(0.7.dp, borderColor),
        modifier =
            modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = TesseraMotion.expandSpring)
                .testTag("konsey_verdict_card"),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                KonseyCrownAvatar(size = 36.dp)
                Column(Modifier.weight(1f)) {
                    Text(
                        "Konsey Karar Kartı",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                    )
                    Text(
                        "Başkan: ${verdict.chairmanDisplayName}" +
                            if (verdict.revisionCount > 0) " · Revize #${verdict.revisionCount}" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = muted,
                    )
                }
                when (verdict.consensusState) {
                    ConsensusState.APPROVED -> {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = emerald.copy(alpha = if (isDark) 0.22f else 0.12f),
                            border = BorderStroke(0.6.dp, emerald.copy(alpha = 0.45f)),
                            modifier = Modifier.testTag("konsey_approved_badge"),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = emerald, modifier = Modifier.size(13.dp))
                                Text(
                                    "Mutabık Kalındı",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = emerald,
                                )
                            }
                        }
                    }

                    ConsensusState.REVISION_REQUESTED -> {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xFFF59E0B).copy(alpha = 0.14f),
                        ) {
                            Text(
                                "Revize İstendi",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFD97706),
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                            )
                        }
                    }

                    else -> {
                        Unit
                    }
                }
            }

            // Section 1: Nihai Öneri & Gerekçe
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "Nihai Öneri & Gerekçe",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
                MarkdownText(verdict.recommendation)
            }

            // Section 2: Üye Uzlaşma / İtiraz Özeti + Anonim Puan Sıralaması
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Üye Uzlaşma / İtiraz Özeti",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
                if (verdict.consensusSummary.isNotBlank()) {
                    MarkdownText(
                        md = verdict.consensusSummary,
                        textStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 19.sp),
                        color = muted,
                    )
                }
                if (verdict.aggregateRankings.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isDark) SapphirePalette.Panel else Color(0xFFF6F7F9),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                "Anonim Oylama Sıralaması",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = muted,
                            )
                            verdict.aggregateRankings.forEachIndexed { idx, rank ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        "#${idx + 1} ${rank.displayName}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (idx == 0) FontWeight.SemiBold else FontWeight.Normal,
                                        color = ink,
                                    )
                                    Text(
                                        String.format(Locale.US, "ort. %.2f (%d oy)", rank.averageRank, rank.rankingsCount),
                                        style = Plain.micro,
                                        color = muted,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Section 3: Açık Sorular / Riskler
            if (verdict.openRisks.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        "Açık Sorular / Riskler",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                    )
                    verdict.openRisks.forEach { risk ->
                        val cleanRisk = risk.trimStart().replaceFirst(Regex("""^(?:[-*•]\s+)+"""), "")
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(stringResource(R.string.ui_text_4), style = MaterialTheme.typography.bodySmall, color = muted)
                            MarkdownText(
                                md = cleanRisk,
                                textStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                color = muted,
                            )
                        }
                    }
                }
            }

            // Consensus action pills
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                val isApproved = verdict.consensusState == ConsensusState.APPROVED
                Surface(
                    onClick = { if (!isApproved) onApprove() },
                    shape = RoundedCornerShape(50),
                    color =
                        when {
                            isApproved -> emerald.copy(alpha = if (isDark) 0.24f else 0.14f)
                            else -> MaterialTheme.colorScheme.inverseSurface
                        },
                    border = if (isApproved) BorderStroke(0.7.dp, emerald.copy(alpha = 0.5f)) else null,
                    modifier = Modifier.testTag("konsey_approve_button"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = if (isApproved) emerald else MaterialTheme.colorScheme.inverseOnSurface,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            if (isApproved) "Mutabıkım ✓" else "Mutabıkım · Onayla",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isApproved) emerald else MaterialTheme.colorScheme.inverseOnSurface,
                        )
                    }
                }

                Surface(
                    onClick = onRevise,
                    shape = RoundedCornerShape(50),
                    color = if (isDark) MaterialTheme.colorScheme.surfaceVariant else Color(0xFFF0F1F3),
                    modifier = Modifier.testTag("konsey_revise_button"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Rounded.Edit, contentDescription = null, tint = ink, modifier = Modifier.size(14.dp))
                        Text(
                            "Revize İste",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = ink,
                        )
                    }
                }

                if (!isApproved && canExtendRound && onExtendRound != null) {
                    Surface(
                        onClick = onExtendRound,
                        shape = RoundedCornerShape(50),
                        color = TesseraSpatialPalette.PrimaryBlue.copy(alpha = if (isDark) 0.18f else 0.10f),
                        border = BorderStroke(0.6.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.42f)),
                        modifier = Modifier.testTag("konsey_verdict_extend_button"),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Add,
                                contentDescription = null,
                                tint = TesseraSpatialPalette.PrimaryBlue,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                "1 Tur Daha Tartışın",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = TesseraSpatialPalette.PrimaryBlue,
                            )
                        }
                    }
                }

                val sentId = verdict.sentToKodcuMissionId
                Surface(
                    onClick = onSendToKodcu,
                    shape = RoundedCornerShape(50),
                    color =
                        if (sentId != null) {
                            TesseraSpatialPalette.PrimaryBlue.copy(alpha = if (isDark) 0.20f else 0.11f)
                        } else {
                            if (isDark) MaterialTheme.colorScheme.surfaceVariant else Color(0xFFF0F1F3)
                        },
                    border = if (sentId != null) BorderStroke(0.6.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.4f)) else null,
                    modifier = Modifier.testTag("konsey_send_kodcu_button"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Send,
                            contentDescription = null,
                            tint = if (sentId != null) TesseraSpatialPalette.PrimaryBlue else ink,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            if (sentId != null) "@kodcu'ya Gönderildi ✓" else "Kararı @kodcu'ya Gönder",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (sentId != null) TesseraSpatialPalette.PrimaryBlue else ink,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KonseyLiveStatusBar(
    state: KonseyState,
    isDark: Boolean,
    onTogglePause: () -> Unit,
    onExtendRound: () -> Unit,
    onChairmanNow: () -> Unit,
) {
    val speakerModel = state.activeSpeakerModel
    val speakerName = state.activeSpeakerName
    val roundPrefix =
        if (
            (state.phase == KonseyPhase.ROUND_1_INITIAL || state.phase == KonseyPhase.ROUND_2_DEBATE) &&
            state.currentRound > 0 && state.targetRounds > 0
        ) {
            "Tur ${state.currentRound}/${state.targetRounds} · "
        } else {
            ""
        }
    val activeLabel =
        when {
            state.paused -> "${roundPrefix}Duraklatıldı · müdahale yazabilirsin"

            state.phase == KonseyPhase.ROUND_3_RANKING -> "Anonim oylama yapılıyor..."

            state.phase == KonseyPhase.CHAIRMAN_SYNTHESIS -> "Başkan (${speakerModel?.substringAfterLast(
                '/',
            ) ?: "Chairman"}) kararı yazıyor..."

            !speakerModel.isNullOrBlank() -> "$roundPrefix${speakerModel.substringAfterLast('/')} yanıtlıyor..."

            !speakerName.isNullOrBlank() -> "$roundPrefix$speakerName yanıtlıyor..."

            else -> "$roundPrefix${state.phase.label}..."
        }

    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!state.paused) {
                CircularProgressIndicator(
                    modifier = Modifier.size(13.dp),
                    strokeWidth = 1.8.dp,
                    color = TesseraSpatialPalette.PrimaryBlue,
                )
            }
            Text(
                text = activeLabel,
                style = MaterialTheme.typography.labelMedium,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("konsey_live_status_text"),
            )
            Surface(
                onClick = onTogglePause,
                shape = RoundedCornerShape(50),
                color = if (isDark) SapphirePalette.Interactive else Color(0xFFF2F3F5),
            ) {
                Row(
                    Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(
                        if (state.paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        if (state.paused) "Devam" else "Duraklat",
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }

        if (state.phase != KonseyPhase.ROUND_3_RANKING && state.phase != KonseyPhase.CHAIRMAN_SYNTHESIS) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (state.phase == KonseyPhase.ROUND_1_INITIAL || state.phase == KonseyPhase.ROUND_2_DEBATE) {
                    Surface(
                        onClick = onExtendRound,
                        shape = RoundedCornerShape(50),
                        color = TesseraSpatialPalette.PrimaryBlue.copy(alpha = if (isDark) 0.22f else 0.11f),
                        border = BorderStroke(0.6.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.42f)),
                        modifier = Modifier.testTag("konsey_extend_round_chip"),
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                Icons.Rounded.Add,
                                contentDescription = null,
                                tint = TesseraSpatialPalette.PrimaryBlue,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                "1 Tur Daha Tartışın",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TesseraSpatialPalette.PrimaryBlue,
                            )
                        }
                    }
                }
                Surface(
                    onClick = onChairmanNow,
                    shape = RoundedCornerShape(50),
                    color = Color(0xFFF59E0B).copy(alpha = if (isDark) 0.24f else 0.14f),
                    border = BorderStroke(0.6.dp, Color(0xFFF59E0B).copy(alpha = 0.45f)),
                    modifier = Modifier.testTag("konsey_chairman_now_chip"),
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = Color(0xFFD97706),
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            "Başkan Karar Versin",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFB45309),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KonseyComposerBar(
    input: String,
    isDebateActive: Boolean,
    isRevisionMode: Boolean,
    isDark: Boolean,
    focusRequester: FocusRequester,
    dockClearance: Dp,
    onInputChanged: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    val placeholder =
        when {
            isDebateActive -> "Müdahil ol: konseye mesaj gönder…"
            isRevisionMode -> "Revize notunu yaz…"
            else -> "Konseye fikrini yaz; incelensin diye GitHub linki ya da kaynak: github sahip/repo ekle…"
        }
    Surface(
        shape = shape,
        color = if (isDark) SapphirePalette.Panel.copy(alpha = 0.92f) else Color.White,
        border = BorderStroke(0.6.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
        shadowElevation = 8.dp,
        modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = dockClearance),
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = onInputChanged,
                enabled = true, // ALWAYS unlocked so user can intervene mid-debate anytime
                modifier =
                    Modifier
                        .weight(1f)
                        .heightIn(max = 140.dp)
                        .focusRequester(focusRequester)
                        .testTag("konsey_input_field"),
                placeholder = {
                    Text(
                        placeholder,
                        style = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                        color = coder.muted,
                    )
                },
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontSize = 15.sp),
                maxLines = 5,
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        disabledBorderColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                    ),
            )
            val actionColors =
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = if (isDark) SapphirePalette.SapphireAccent else TesseraSpatialPalette.PrimaryBlue,
                    contentColor = if (isDark) SapphirePalette.Obsidian else Color.White,
                    disabledContainerColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.RecessedSurface,
                    disabledContentColor = coder.muted,
                )
            if (input.isNotBlank() || !isDebateActive) {
                FilledIconButton(
                    onClick = onSend,
                    enabled = input.isNotBlank(),
                    shape = CircleShape,
                    colors = actionColors,
                    modifier =
                        Modifier
                            .size(36.dp)
                            .pressScale(enabled = input.isNotBlank(), hapticOnPress = false)
                            .testTag("konsey_send_button"),
                ) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = if (isDebateActive) "Müdahil Ol" else "Gönder",
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
            if (isDebateActive) {
                Spacer(Modifier.width(4.dp))
                FilledIconButton(
                    onClick = onStop,
                    shape = CircleShape,
                    colors =
                        IconButtonDefaults.filledIconButtonColors(
                            containerColor = coder.warn.copy(alpha = 0.22f),
                            contentColor = coder.warn,
                        ),
                    modifier = Modifier.size(36.dp).testTag("konsey_stop_button"),
                ) {
                    Icon(Icons.Rounded.Stop, contentDescription = "Durdur", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}
