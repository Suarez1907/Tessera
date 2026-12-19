package com.suarez.coder.ui.components

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import com.suarez.coder.ui.controlActiveVpsJob
import com.suarez.coder.ui.cancelPlan
import com.suarez.coder.ui.pausePlan
import com.suarez.coder.ui.startPlan
import com.suarez.coder.ui.stop
import android.annotation.SuppressLint
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.cost.Pricing
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.LocalDeveloperTelemetry
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.cleanStatusLabel
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.ObsidianNebulaMesh.obsidianNebula
import com.suarez.coder.ui.shader.ShaderTelemetryState
import com.suarez.coder.ui.theme.SapphireMotion
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraFacetSwitchMetrics
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSpatialShapes
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.ui.theme.TesseraTypographyTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Gruplanmış `#F2F2F7` tuvali üzerine çok hafif nefes alan mekansal aurora (`#0071E3` %10 ve
 * `#BF5AF2` %7 radial gradient) çizer. Koyu/OLED modlarda mevcut `ObsidianNebulaMesh`'i korur.
 */
@Composable
fun Modifier.tesseraSpatialCanvas(
    isDark: Boolean,
    telemetry: ShaderTelemetryState,
    scrollOffset: Float = 0f,
    aura: AuraState = AuraState.IDLE,
): Modifier {
    if (isDark) {
        return this.obsidianNebula(telemetry, scrollOffset = scrollOffset, aura = aura)
    }
    // Saat yalnızca çizim önbelleğinde okunur: kare başına ekran yeniden oluşturulmaz, sadece yeniden çizilir.
    return this.drawWithCache {
        val breathPhase = if (telemetry.clockRunning) telemetry.frameTimeSec.toFloat() else 0f
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val driftX = if (telemetry.clockRunning) sin(breathPhase * 0.45f) * w * 0.04f else 0f
        val driftY = if (telemetry.clockRunning) cos(breathPhase * 0.35f) * h * 0.03f else 0f

        val blueAurora = Brush.radialGradient(
            colors = listOf(
                TesseraSpatialPalette.AuroraBlue.copy(alpha = TesseraSpatialPalette.AuroraBlueAlpha),
                Color.Transparent,
            ),
            center = Offset(w * 0.18f + driftX, h * 0.12f - driftY),
            radius = w * 0.85f,
        )
        val violetAurora = Brush.radialGradient(
            colors = listOf(
                TesseraSpatialPalette.AuroraViolet.copy(alpha = TesseraSpatialPalette.AuroraVioletAlpha),
                Color.Transparent,
            ),
            center = Offset(w * 0.84f - driftX, h * 0.82f + driftY),
            radius = w * 0.88f,
        )
        onDrawBehind {
            drawRect(color = TesseraSpatialPalette.CanvasGrouped)
            drawRect(brush = blueAurora)
            drawRect(brush = violetAurora)
        }
    }
}

/**
 * Pastel duotone vektör ikon kutusu (`10dp` köşe yuvarlaklıklı pastel arka plan + keskin vektör ikon).
 */
@Composable
fun TesseraDuotoneIcon(
    icon: ImageVector,
    tone: TesseraTone,
    modifier: Modifier = Modifier,
    boxSize: Dp = 36.dp,
    iconSize: Dp = 19.dp,
    contentDescription: String? = null,
) {
    val isDark = LocalIsDark.current
    Box(
        modifier = modifier
            .size(boxSize)
            .clip(TesseraSpatialShapes.IconBoxShape)
            .background(tone.containerColor(isDark)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = tone.fg,
            modifier = Modifier.size(iconSize),
        )
    }
}

/**
 * Özgün `TesseraFacetSwitch`:
 * - `46dp × 24dp`, `9dp` köşe yuvarlaklıklı dikdörtgen kanal
 * - `18dp × 16dp` (`5dp` köşe) squircle kaydırıcı
 * - Tam ortasında `4dp` dairesel durum noktası
 */
@Composable
fun TesseraFacetSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    activeColor: Color = TesseraSpatialPalette.PrimaryBlue,
    contentDescription: String? = null,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }

    val offTrackColor = if (isDark) TesseraSpatialPalette.SwitchOffTrackDark else TesseraSpatialPalette.SwitchOffTrackLight
    val trackColor by animateColorAsState(
        targetValue = if (checked) activeColor else offTrackColor,
        label = "facetSwitchTrack",
    )
    val thumbOffsetX by animateDpAsState(
        targetValue = if (checked) {
            TesseraFacetSwitchMetrics.TrackWidth -
                TesseraFacetSwitchMetrics.ThumbWidth -
                TesseraFacetSwitchMetrics.HorizontalPadding
        } else {
            TesseraFacetSwitchMetrics.HorizontalPadding
        },
        animationSpec = androidx.compose.animation.core.spring(
            dampingRatio = 0.82f,
            stiffness = 420f,
        ),
        label = "facetSwitchThumbX",
    )
    val dotColor by animateColorAsState(
        targetValue = if (checked) activeColor else TesseraSpatialPalette.SwitchOffDot,
        label = "facetSwitchDot",
    )

    Box(
        modifier = modifier
            .size(
                width = TesseraFacetSwitchMetrics.TrackWidth,
                height = TesseraFacetSwitchMetrics.TrackHeight,
            )
            .alpha(if (enabled) 1f else 0.45f)
            .clip(TesseraSpatialShapes.SwitchTrackShape)
            .background(trackColor)
            .border(
                width = 0.5.dp,
                color = if (checked) activeColor.copy(alpha = 0.35f) else coder.border,
                shape = TesseraSpatialShapes.SwitchTrackShape,
            )
            .semantics(mergeDescendants = true) {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
            }
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                interactionSource = interactionSource,
                indication = null,
                onValueChange = { next ->
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onCheckedChange(next)
                },
            ),
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .offset(x = thumbOffsetX)
                .size(
                    width = TesseraFacetSwitchMetrics.ThumbWidth,
                    height = TesseraFacetSwitchMetrics.ThumbHeight,
                )
                .clip(TesseraSpatialShapes.SwitchThumbShape)
                .background(Color.White)
                .border(
                    width = 0.5.dp,
                    color = Color.Black.copy(alpha = 0.08f),
                    shape = TesseraSpatialShapes.SwitchThumbShape,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(TesseraFacetSwitchMetrics.StatusDotSize)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
    }
}

/**
 * Standart Tessera Spatial kart (`22dp` köşe yuvarlaklığı, `#FFFFFF` yüzey, yumuşak gölge).
 */
@Composable
fun TesseraSurfaceCard(
    modifier: Modifier = Modifier,
    shadowElevation: Dp? = null,
    borderColor: Color? = null,
    containerColor: Color? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = LocalIsDark.current
    val resolvedSurface = containerColor ?: if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface
    val resolvedBorder = borderColor ?: if (isDark) SapphirePalette.SpecularRim else TesseraSpatialPalette.CardBorder
    val resolvedShadow = shadowElevation ?: if (isDark) 0.dp else 4.dp

    Surface(
        shape = TesseraSpatialShapes.CardShape,
        color = resolvedSurface,
        border = BorderStroke(0.5.dp, resolvedBorder),
        shadowElevation = resolvedShadow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(content = content)
    }
}

/**
 * Koyu safir vurgu kartı (`#0B132B → #1C2541 → #0071E3`) ve ince geometrik mozaik ızgara.
 */
@Composable
fun TesseraDarkSapphireCard(
    modifier: Modifier = Modifier,
    showMosaicGrid: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        shape = TesseraSpatialShapes.CardShape,
        color = TesseraSpatialPalette.SapphireDeepStart,
        border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.14f)),
        shadowElevation = 8.dp,
        modifier = modifier
            .fillMaxWidth()
            .clip(TesseraSpatialShapes.CardShape),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.linearGradient(
                        colors = TesseraSpatialPalette.DarkSapphireGradient,
                    ),
                ),
        ) {
            if (showMosaicGrid) {
                Canvas(modifier = Modifier.matchParentSize()) {
                    val step = 22.dp.toPx()
                    val lineColor = Color.White.copy(alpha = 0.055f)
                    var x = step
                    while (x < size.width) {
                        drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                        x += step
                    }
                    var y = step
                    while (y < size.height) {
                        drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                        y += step
                    }
                    // İnce geometrik mozaik köşe aksanı
                    val nodeColor = Color.White.copy(alpha = 0.09f)
                    var gx = step
                    while (gx < size.width) {
                        var gy = step
                        while (gy < size.height) {
                            if (((gx / step).toInt() + (gy / step).toInt()) % 3 == 0) {
                                drawCircle(nodeColor, radius = 1.6f, center = Offset(gx, gy))
                            }
                            gy += step
                        }
                        gx += step
                    }
                }
            }
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

/**
 * 2'li / N'li Tessera Segmented Control.
 */
@Composable
fun TesseraSegmentedControl(
    options: List<Pair<String, String>>,
    selectedKey: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = TesseraSpatialPalette.PrimaryBlue,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    Surface(
        shape = TesseraSpatialShapes.SegmentShape,
        color = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.RecessedSurface,
        border = BorderStroke(0.5.dp, coder.border),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (key, label) ->
                val selected = key == selectedKey
                Surface(
                    onClick = {
                        if (!selected) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelect(key)
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) {
                        if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface
                    } else {
                        Color.Transparent
                    },
                    shadowElevation = if (selected && !isDark) 2.dp else 0.dp,
                    modifier = Modifier
                        .weight(1f)
                        .pressScale(targetScale = 0.97f, hapticOnPress = false),
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            fontSize = if (options.size >= 4) 12.sp else MaterialTheme.typography.labelMedium.fontSize,
                        ),
                        color = if (selected) {
                            if (isDark) SapphirePalette.TextPrimary else accentColor
                        } else {
                            coder.muted
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(horizontal = if (options.size >= 4) 2.dp else 10.dp, vertical = 8.dp)
                            .align(Alignment.CenterVertically),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
        }
    }
}

/**
 * Aktif DAG görevini ve maliyeti gösteren, çalışırken 3 çubuklu dalga animasyonu yapan
 * tıklanabilir canlı durum hapı (tıklanınca duraklat/sürdür/iptal menüsü açılır).
 */
@Composable
fun TesseraLiveStatusPill(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    var menuOpen by remember { mutableStateOf(false) }

    val plan = vm.activePlan
    val execMode = remember(vm.effectiveExecutionMode, vm.settingsVersion) { vm.effectiveExecutionMode }
    val hasActiveVpsJob = !vm.activeVpsJobId.isNullOrBlank()
    val isWorking = vm.running || plan?.state == PlanState.RUNNING || hasActiveVpsJob
    val isPaused = plan?.state == PlanState.PAUSED || vm.pauseRequested || vm.activeVpsJobPaused
    val sessionCost = remember(vm.messages.size, plan?.totalCost) {
        maxOf(plan?.totalCost ?: 0.0, vm.agent.sessionCost(vm.messages))
    }

    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(isWorking, vm.runStartedAtMs) {
        if (isWorking) {
            while (true) {
                nowMs = System.currentTimeMillis()
                kotlinx.coroutines.delay(1_000L)
            }
        }
    }
    val elapsedClock = remember(isWorking, nowMs, vm.runStartedAtMs, vm.statusSince) {
        if (!isWorking) null
        else {
            val startRef = vm.runStartedAtMs.takeIf { it > 0L } ?: vm.statusSince.takeIf { it > 0L } ?: nowMs
            com.suarez.coder.agent.DurationFormatter.formatLiveClock(nowMs - startRef)
        }
    }

    val statusText = when {
        plan != null && isWorking -> {
            val done = plan.tasks.count { it.status == TaskStatus.DONE }
            "● DAG $done/${plan.tasks.size} · ${elapsedClock ?: "00:00"}"
        }
        plan != null -> {
            val done = plan.tasks.count { it.status == TaskStatus.DONE }
            val stateTag = when {
                isPaused -> "Duraklatıldı"
                plan.state == PlanState.AWAITING_APPROVAL -> "Onay $done/${plan.tasks.size}"
                else -> "DAG $done/${plan.tasks.size}"
            }
            "$stateTag · ${Pricing.formatUsd(sessionCost)}"
        }
        hasActiveVpsJob -> if (isPaused) "VPS Duraklatıldı" else "● VPS · ${elapsedClock ?: "00:00"}"
        vm.running -> "● Çalışıyor · ${elapsedClock ?: "00:00"}"
        else -> "Hazır · ${Pricing.formatUsd(sessionCost)}"
    }

    val accent = when {
        isPaused -> TesseraSpatialPalette.WarningAmber
        isWorking -> TesseraSpatialPalette.PrimaryBlue
        else -> TesseraSpatialPalette.SuccessEmerald
    }

    Box(modifier = modifier) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = accent.copy(alpha = if (isDark) 0.18f else 0.11f),
            border = BorderStroke(0.6.dp, accent.copy(alpha = 0.28f)),
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .pressScale(targetScale = 0.96f, hapticOnPress = false)
                .clickable {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    menuOpen = true
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ThreeBarWaveEqualizer(
                    active = isWorking,
                    animate = isWorking && telemetry.clockRunning,
                    timeSec = { telemetry.frameTimeSec.toFloat() },
                    color = accent,
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent.copy(alpha = if (isDark) 0.24f else 0.15f),
                ) {
                    Text(
                        text = execMode.badgeLabel,
                        style = Mono.micro.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                        color = if (isDark) SapphirePalette.TextPrimary else accent,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp).testTag("live_status_exec_mode_badge"),
                    )
                }
                Text(
                    text = statusText,
                    style = Mono.micro.copy(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"),
                    color = if (isDark) SapphirePalette.TextPrimary else accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("live_status_state_text"),
                )
            }
        }

        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
            containerColor = if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface,
        ) {
            DropdownMenuItem(
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            if (plan != null) "DAG: ${plan.state.label}"
                            else if (hasActiveVpsJob) "VPS Persistent: ${vm.activeVpsJobId}"
                            else if (vm.running) "Aktif Oturum Çalışıyor"
                            else "Oturum Hazır",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            "Mod: ${execMode.badgeLabel} · Maliyet: ${Pricing.formatUsd(sessionCost)} (${Pricing.formatTry(sessionCost * vm.settings.usdTry)})" +
                                (elapsedClock?.let { " · Süre $it" } ?: ""),
                            style = Mono.tiny.copy(fontFeatureSettings = "tnum"),
                            color = coder.muted,
                        )
                        if (!vm.executionModeNotice.isNullOrBlank()) {
                            Text(
                                vm.executionModeNotice.orEmpty(),
                                style = Mono.micro,
                                color = TesseraSpatialPalette.WarningAmber,
                            )
                        }
                    }
                },
                onClick = { menuOpen = false },
            )
            if (hasActiveVpsJob && !vm.activeVpsJobPaused) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.Pause, contentDescription = null, tint = TesseraSpatialPalette.WarningAmber) },
                    text = { Text(stringResource(R.string.ui_vps_gorevini_duraklat)) },
                    onClick = {
                        vm.controlActiveVpsJob(com.suarez.coder.execution.PersistentVpsRunnerClient.JobControlAction.PAUSE)
                        menuOpen = false
                    },
                )
            }
            if (hasActiveVpsJob && vm.activeVpsJobPaused) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.PlayArrow, contentDescription = null, tint = TesseraSpatialPalette.SuccessEmerald) },
                    text = { Text(stringResource(R.string.ui_vps_gorevini_surdur)) },
                    onClick = {
                        vm.controlActiveVpsJob(com.suarez.coder.execution.PersistentVpsRunnerClient.JobControlAction.RESUME)
                        menuOpen = false
                    },
                )
            }
            if (hasActiveVpsJob) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.Close, contentDescription = null, tint = TesseraSpatialPalette.AlertCoral) },
                    text = { Text(stringResource(R.string.ui_vps_gorevini_iptal_et)) },
                    onClick = {
                        vm.controlActiveVpsJob(com.suarez.coder.execution.PersistentVpsRunnerClient.JobControlAction.CANCEL)
                        menuOpen = false
                    },
                )
            }
            if (plan?.state == PlanState.RUNNING && !vm.pauseRequested) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.Pause, contentDescription = null, tint = TesseraSpatialPalette.WarningAmber) },
                    text = { Text(stringResource(R.string.ui_gorevi_duraklat)) },
                    onClick = {
                        vm.pausePlan()
                        menuOpen = false
                    },
                )
            }
            if (plan?.state == PlanState.PAUSED || plan?.state == PlanState.AWAITING_APPROVAL) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.PlayArrow, contentDescription = null, tint = TesseraSpatialPalette.SuccessEmerald) },
                    text = { Text(stringResource(R.string.ui_gorevi_surdur)) },
                    onClick = {
                        vm.startPlan()
                        menuOpen = false
                    },
                )
            }
            if (vm.running) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.Close, contentDescription = null, tint = TesseraSpatialPalette.AlertCoral) },
                    text = { Text(stringResource(R.string.ui_calismayi_durdur)) },
                    onClick = {
                        vm.stop()
                        menuOpen = false
                    },
                )
            }
            if (plan != null && (plan.state == PlanState.RUNNING || plan.state == PlanState.PAUSED || plan.state == PlanState.AWAITING_APPROVAL)) {
                DropdownMenuItem(
                    leadingIcon = { Icon(Icons.Outlined.Close, contentDescription = null, tint = TesseraSpatialPalette.AlertCoral) },
                    text = { Text(stringResource(R.string.ui_plani_iptal_et)) },
                    onClick = {
                        vm.cancelPlan()
                        menuOpen = false
                    },
                )
            }
        }
    }
}

@Composable
private fun ThreeBarWaveEqualizer(
    active: Boolean,
    animate: Boolean,
    timeSec: () -> Float,
    color: Color,
) {
    Canvas(modifier = Modifier.size(width = 13.dp, height = 11.dp)) {
        val t = if (animate) timeSec() else 0f
        val barWidth = 2.4.dp.toPx()
        val gap = (size.width - barWidth * 3f) / 2f
        val baseFracs = if (active) floatArrayOf(0.55f, 0.95f, 0.65f) else floatArrayOf(0.38f, 0.58f, 0.38f)
        for (i in 0 until 3) {
            val frac = if (animate) {
                (0.45f + 0.50f * (0.5f + 0.5f * sin(t * 8f + i * 1.45f))).coerceIn(0.25f, 1f)
            } else {
                baseFracs[i]
            }
            val barH = (size.height * frac).coerceAtLeast(3f)
            val top = (size.height - barH) * 0.5f
            val x = i * (barWidth + gap)
            drawRoundRect(
                color = color,
                topLeft = Offset(x, top),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth * 0.5f, barWidth * 0.5f),
            )
        }
    }
}

/**
 * Varsayılan üst çubuk durum etiketi: yalnızca "Çalışıyor", "VPS Hazır" veya "Hazır".
 * Maliyet ve AGSL kare hızı gibi geliştirici telemetrisi içermez.
 */
@Composable
fun TesseraCleanStatusChip(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDark.current
    val plan = vm.activePlan
    val working = vm.running || plan?.state == PlanState.RUNNING || !vm.activeVpsJobId.isNullOrBlank()
    val label = cleanStatusLabel(working = working, vpsReady = vm.vpsTelemetry?.ok == true)
    val accent = if (working) TesseraSpatialPalette.PrimaryBlue else TesseraSpatialPalette.SuccessEmerald
    Surface(
        shape = RoundedCornerShape(50),
        color = accent.copy(alpha = if (isDark) 0.18f else 0.11f),
        border = BorderStroke(0.6.dp, accent.copy(alpha = 0.28f)),
        modifier = modifier,
    ) {
        Text(
            text = label,
            style = Mono.micro.copy(fontWeight = FontWeight.SemiBold),
            color = if (isDark) SapphirePalette.TextPrimary else accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp).testTag("clean_status_chip"),
        )
    }
}

/**
 * Üst çubuk durum alanı. Geliştirici telemetrisi açıkken eski canlı hap (kare hızı + maliyet),
 * kapalıyken [TesseraCleanStatusChip] gösterilir.
 */
@Composable
fun TesseraTopBarStatus(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    modifier: Modifier = Modifier,
) {
    if (LocalDeveloperTelemetry.current) {
        TesseraLiveStatusPill(vm = vm, telemetry = telemetry, modifier = modifier)
    } else {
        TesseraCleanStatusChip(vm = vm, modifier = modifier)
    }
}

/**
 * Büyük `26sp–28sp` ekran başlığı + alt başlık + tıklanabilir canlı durum hapı.
 */
@Composable
fun TesseraScreenHeader(
    title: String,
    subtitle: String,
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    // İki satırlı düzen: başlık asla canlı durum hapı / ikonlar tarafından ezilmez ("B..." sorunu).
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 12.dp, top = 12.dp, bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (leading != null) {
                leading()
            }
            Text(
                text = title,
                style = TesseraTypographyTokens.ScreenTitle.copy(fontSize = 27.sp, lineHeight = 32.sp),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (trailing != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    content = trailing,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = subtitle,
                style = Mono.tiny,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            TesseraTopBarStatus(vm = vm, telemetry = telemetry)
        }
    }
}

/**
 * Yüzen Buzlu Cam Alt Dock:
 * - `16dp` yatay kenar boşluğu
 * - `22dp` yumuşak köşe yuvarlaklığı (tam kapsül değil)
 * - Arka plan katmanında `RenderEffect` blur (ön plan ikon ve yazılar %100 keskin kalır)
 * - 5 sekme (`Sohbet`, `Botlar`, `Kokpit`, `NPU`, `Ayarlar`) için pastel duotone vektör ikonlar
 */
@SuppressLint("NewApi")
@Composable
fun TesseraFrostedFloatingDock(
    selectedTab: Int,
    isDark: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    horizontalMargin: Dp = 16.dp,
) {
    val haptic = LocalHapticFeedback.current
    val items = listOf(
        DockTabItem(0, "Sohbet", Icons.Outlined.ChatBubbleOutline, TesseraTone.CHAT),
        DockTabItem(1, "Botlar", Icons.Outlined.SmartToy, TesseraTone.BOTS),
        DockTabItem(2, "Kokpit", Icons.Outlined.Hub, TesseraTone.COCKPIT),
        DockTabItem(3, "NPU", Icons.Outlined.Memory, TesseraTone.NPU),
        DockTabItem(4, "Ayarlar", Icons.Outlined.Tune, TesseraTone.SETTINGS),
    )

    val blurEffect = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                RenderEffect.createBlurEffect(18f, 18f, Shader.TileMode.CLAMP).asComposeRenderEffect()
            }.getOrNull()
        } else {
            null
        }
    }

    val backdropBrush = remember(isDark) {
        if (isDark) {
            Brush.verticalGradient(
                listOf(
                    SapphirePalette.Panel.copy(alpha = 0.88f),
                    SapphirePalette.Obsidian.copy(alpha = 0.92f),
                ),
            )
        } else {
            Brush.verticalGradient(
                listOf(
                    Color.White.copy(alpha = 0.92f),
                    Color(0xFFF6F8FC).copy(alpha = 0.86f),
                ),
            )
        }
    }

    Surface(
        shape = TesseraSpatialShapes.DockShape,
        color = Color.Transparent,
        border = BorderStroke(
            width = 0.7.dp,
            color = if (isDark) SapphirePalette.SpecularRim else Color.White.copy(alpha = 0.85f),
        ),
        shadowElevation = 12.dp,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalMargin)
            .clip(TesseraSpatialShapes.DockShape),
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            // Buzlu cam arka plan katmanı — RenderEffect yalnızca arka plan kutusuna uygulanır.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        if (blurEffect != null) renderEffect = blurEffect
                    }
                    .background(backdropBrush),
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.forEach { tab ->
                    val selected = selectedTab == tab.index
                    val pillBg = if (selected) tab.tone.containerColor(isDark) else Color.Transparent
                    val labelColor = if (selected) tab.tone.fg else coder.muted

                    Surface(
                        onClick = {
                            if (!selected) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(tab.index)
                            }
                        },
                        shape = RoundedCornerShape(15.dp),
                        color = pillBg,
                        modifier = Modifier
                            .weight(1f)
                            .pressScale(targetScale = 0.94f, hapticOnPress = false),
                    ) {
                        Column(
                            modifier = Modifier.padding(vertical = 5.dp, horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(26.dp)
                                    .clip(TesseraSpatialShapes.IconBoxShape)
                                    .background(
                                        if (selected) {
                                            tab.tone.fg.copy(alpha = if (isDark) 0.24f else 0.16f)
                                        } else {
                                            tab.tone.containerColor(isDark).copy(alpha = if (isDark) 0.55f else 0.75f)
                                        },
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    tint = if (selected) tab.tone.fg else tab.tone.fg.copy(alpha = 0.85f),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = labelColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class DockTabItem(
    val index: Int,
    val label: String,
    val icon: ImageVector,
    val tone: TesseraTone,
)

/**
 * Canvas dairesel ilerleme / önbellek / bütçe halkası.
 */
@Composable
fun TesseraCircularProgressRing(
    progress: Float,
    progressColor: Color,
    trackColor: Color,
    centerLabel: String,
    modifier: Modifier = Modifier,
    subLabel: String? = null,
    size: Dp = 60.dp,
    strokeWidth: Dp = 5.5.dp,
) {
    val clamped = progress.coerceIn(0f, 1f)
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val strokePx = strokeWidth.toPx()
            val inset = strokePx * 0.5f
            val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
            drawArc(
                color = trackColor,
                startAngle = -90f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = strokePx, cap = StrokeCap.Round),
            )
            if (clamped > 0.005f) {
                drawArc(
                    color = progressColor,
                    startAngle = -90f,
                    sweepAngle = 360f * clamped,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = strokePx, cap = StrokeCap.Round),
                )
            }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = centerLabel,
                style = Mono.small.copy(fontWeight = FontWeight.SemiBold, fontSize = 11.5.sp),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            if (!subLabel.isNullOrBlank()) {
                Text(
                    text = subLabel,
                    style = Mono.micro.copy(fontSize = 9.sp),
                    color = coder.muted,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Asistan yanıt kartı için yavaşça akan çok renkli ince kenar ışıması.
 */
@Composable
fun TesseraMulticolorBorderCard(
    phaseSec: Float,
    animate: Boolean,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val isDark = LocalIsDark.current
    val surfaceColor = if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface
    val shift = if (animate) (phaseSec * 0.45f) else 0f

    Surface(
        shape = TesseraSpatialShapes.CardShape,
        color = surfaceColor,
        shadowElevation = if (isDark) 0.dp else 4.dp,
        modifier = modifier
            .fillMaxWidth()
            .drawWithCache {
                val strokePx = 1.4.dp.toPx()
                val radiusPx = TesseraSpatialShapes.CardCorner.toPx()
                val corner = CornerRadius(radiusPx, radiusPx)
                val half = strokePx * 0.5f
                val angle = (shift % (2f * PI.toFloat()))
                val startOffset = Offset(
                    x = size.width * (0.5f + 0.5f * cos(angle)),
                    y = size.height * (0.5f + 0.5f * sin(angle)),
                )
                val endOffset = Offset(
                    x = size.width - startOffset.x,
                    y = size.height - startOffset.y,
                )
                val borderBrush = Brush.linearGradient(
                    colors = TesseraSpatialPalette.AssistantAuraStops.map {
                        it.copy(alpha = if (isDark) 0.55f else 0.42f)
                    },
                    start = startOffset,
                    end = endOffset,
                )
                onDrawWithContent {
                    drawContent()
                    drawRoundRect(
                        brush = borderBrush,
                        topLeft = Offset(half, half),
                        size = Size(size.width - strokePx, size.height - strokePx),
                        cornerRadius = corner,
                        style = Stroke(width = strokePx),
                    )
                }
            },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(contentPadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}
