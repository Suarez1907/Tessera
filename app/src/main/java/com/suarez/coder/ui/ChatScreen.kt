@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Report
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.RemoveCircleOutline
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.suarez.coder.R
import com.suarez.coder.agent.Agent
import com.suarez.coder.agent.DurationFormatter
import com.suarez.coder.apk.ApkInstaller
import com.suarez.coder.apk.ApkLinks
import com.suarez.coder.cost.Pricing
import com.suarez.coder.execution.ChatMark
import com.suarez.coder.execution.JobTranscript
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.ToolCall
import com.suarez.coder.media.ImagePrep
import com.suarez.coder.omni.OmniCapability
import com.suarez.coder.orchestrator.PlanState
import com.suarez.coder.orchestrator.TaskStatus
import com.suarez.coder.report.ReportStatus
import com.suarez.coder.report.ResultSummaryFormatter
import com.suarez.coder.ui.components.EffortChips
import com.suarez.coder.ui.components.ResultSummaryCard
import com.suarez.coder.ui.components.TesseraCircularProgressRing
import com.suarez.coder.ui.components.TesseraDarkSapphireCard
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraTopBarStatus
import com.suarez.coder.ui.components.TesseraMulticolorBorderCard
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.chat.CiTone
import com.suarez.coder.ui.chat.ChatComposerBar
import com.suarez.coder.ui.chat.ChatEmptyState
import com.suarez.coder.ui.chat.ChatMarkLine
import com.suarez.coder.ui.chat.DeliveryCard
import com.suarez.coder.ui.chat.GoingBackDialog
import com.suarez.coder.ui.chat.WayBack
import com.suarez.coder.ui.chat.WorkStory
import com.suarez.coder.ui.chat.WorkStoryView
import com.suarez.coder.ui.chat.ciWords
import com.suarez.coder.ui.chat.phaseOf
import com.suarez.coder.ui.chat.storyOf
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.ObsidianNebulaMesh.obsidianNebula
import com.suarez.coder.ui.shader.ShaderTelemetryState
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.shader.streamingTypeReveal
import com.suarez.coder.ui.theme.SapphireMotion
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSurfaces
import com.suarez.coder.ui.theme.TesseraTone
import com.suarez.coder.wheel.NpuImpactTelemetry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

// ---- Display model: all technical intermediate steps per turn collapsed into a single calm capsule ----

private sealed class TraceStep {
    data class Route(
        val m: ChatMessage.RouteInfo,
        val isLatest: Boolean,
    ) : TraceStep()

    data class Notice(
        val title: String,
        val detail: String?,
        val isCost: Boolean = false,
        val isMap: Boolean = false,
    ) : TraceStep()

    data class Tool(
        val call: ToolCall,
        val result: ChatMessage.ToolResult?,
    ) : TraceStep()
}

private data class TurnImpact(
    val stepCount: Int,
    val toolCount: Int,
    val durationLabel: String?,
    val costUsd: Double,
    val kvCachePercent: Int? = null,
    val hasDiff: Boolean,
    val npuBadge: String? = null,
    val deliveryReport: VpsDeliveryReport? = null,
    val changedFiles: List<String> = emptyList(),
) {
    /** A greeting or an answer has nothing to report on. */
    val changedSomething: Boolean get() = hasDiff || changedFiles.isNotEmpty() || deliveryReport != null
}

private sealed class DItem {
    abstract val key: String

    data class Msg(
        val m: ChatMessage,
        override val key: String,
        val impact: TurnImpact? = null,
        /** How long the answer took and what it cost, when no other line says so. */
        val meta: String = "",
        /** Later messages of the chat did not deliver to the same pull request again. */
        val isNewestDelivery: Boolean = false,
    ) : DItem()

    /** The work of a job that told its steps. */
    data class Story(
        override val key: String,
        val story: WorkStory,
        /** Nothing came after it. It goes on as long as the chat runs; without a run it was stopped here. */
        val isOpen: Boolean,
        val isInLastTurn: Boolean,
        val elapsedMs: Long = 0,
        val costUsd: Double = 0.0,
    ) : DItem()

    /** The user went back to here, or this chat was split off here. */
    data class Mark(
        override val key: String,
        val mark: ChatMessage.Notice,
    ) : DItem()

    data class OmniRouteChip(
        override val key: String,
        val route: ChatMessage.RouteInfo,
    ) : DItem()

    data class TraceCapsule(
        override val key: String,
        val steps: List<TraceStep>,
        val durationLabel: String?,
        val costUsd: Double,
        val kvCachePercent: Int? = null,
        val apkText: String,
    ) : DItem()
}

private fun extractDurationLabel(steps: List<TraceStep>): String? {
    for (s in steps.asReversed()) {
        val txt =
            when (s) {
                is TraceStep.Notice -> s.title
                is TraceStep.Route -> s.m.text
                is TraceStep.Tool -> continue
            }
        Regex("""Süre\s+((?:\d+\s*sa(?:\s+\d+\s*dk)?)|(?:\d+\s*dk(?:\s+\d+\s*sn)?)|(?:\d+\s*sn))""").find(txt)?.let { m ->
            return m.groupValues[1]
        }
    }
    for (s in steps) {
        val txt =
            when (s) {
                is TraceStep.Route -> s.m.text
                is TraceStep.Notice -> s.title
                is TraceStep.Tool -> continue
            }
        Regex("""(\d+(?:[.,]\d+)?)\s*ms\b""", RegexOption.IGNORE_CASE).find(txt)?.let { m ->
            val ms = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return@let
            return String.format(Locale.US, "%.1fs", (ms / 1000.0).coerceAtLeast(0.1))
        }
        Regex("""(\d+(?:[.,]\d+)?)\s*(?:s|sn)\b""", RegexOption.IGNORE_CASE).find(txt)?.let { m ->
            return "${m.groupValues[1].replace(',', '.')}s"
        }
    }
    return null
}

private fun extractKvCachePercent(
    usages: List<ChatMessage.UsageRecord>,
    steps: List<TraceStep>,
): Int? {
    val callUsages = usages.filter { it.role != "cache" && it.role != "decision" }
    val totalInput = callUsages.sumOf { it.usage.input }
    if (totalInput > 0L) {
        val totalCached = callUsages.sumOf { it.usage.cached }.coerceIn(0L, totalInput)
        return ((totalCached * 100.0) / totalInput).roundToInt().coerceIn(0, 100)
    }
    for (s in steps.asReversed()) {
        if (s is TraceStep.Notice) {
            Regex("""(?:KV|önbellek)\s*%(\d+)""", RegexOption.IGNORE_CASE).find(s.title)?.let { m ->
                return m.groupValues[1].toIntOrNull()?.coerceIn(0, 100)
            }
        }
    }
    return null
}

private fun extractCostFromText(steps: List<TraceStep>): Double {
    for (s in steps.asReversed()) {
        if (s is TraceStep.Notice) {
            Regex("""Toplam\s*\$(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE).find(s.title)?.let { m ->
                return m.groupValues[1].toDoubleOrNull() ?: 0.0
            }
        }
    }
    return 0.0
}

/**
 * A turn in which a job told its steps. The work between the message and the answer becomes a story; what the job said when
 * it delivered or ended stays an answer of its own.
 */
private fun addStoryTurn(
    turn: List<Pair<Int, ChatMessage>>,
    isLastTurn: Boolean,
    agent: Agent,
    out: MutableList<DItem>,
) {
    val from = out.size
    val lastStep = turn.indexOfLast { (_, m) -> (m as? ChatMessage.Notice)?.step != null }
    val part = ArrayList<Pair<Int, ChatMessage>>()

    fun closePart(isOpen: Boolean) {
        val story = storyOf(part.map { it.second })
        if (story != null) {
            out += DItem.Story("story-${part.first().first}", story, isOpen, isLastTurn)
        } else {
            part.forEach { (idx, m) -> out += DItem.Msg(m, "p$idx") }
        }
        part.clear()
    }

    turn.forEachIndexed { at, (idx, m) ->
        when {
            m is ChatMessage.User -> out += DItem.Msg(m, "m$idx")
            m is ChatMessage.Assistant && m.text.isNotBlank() && (m.delivery != null || at > lastStep) -> {
                closePart(isOpen = false)
                out += DItem.Msg(m, "a$idx")
            }
            m is ChatMessage.Notice && m.isError -> {
                closePart(isOpen = false)
                out += DItem.Msg(m, "err$idx")
            }
            m is ChatMessage.RouteInfo && m.omniCapability != null -> out += DItem.OmniRouteChip(key = "omni-$idx", route = m)
            m is ChatMessage.Notice && NpuImpactTelemetry.parseBadgeNotice(m.text) != null -> Unit
            m is ChatMessage.Notice || m is ChatMessage.Assistant || m is ChatMessage.Summary -> part += idx to m
        }
    }
    closePart(isOpen = true)
    val last = out.indexOfLast { it is DItem.Story }
    if (last < from) return
    val usages = turn.mapNotNull { it.second as? ChatMessage.UsageRecord }
    out[last] = (out[last] as DItem.Story).copy(elapsedMs = usages.sumOf { it.elapsedMs }, costUsd = agent.sessionCost(usages))
}

/** Time and price of an answer that a job gave without any step. */
private fun metaOf(
    usages: List<ChatMessage.UsageRecord>,
    agent: Agent,
): String =
    usages.filter { it.elapsedMs > 0 }.let { jobs ->
        listOfNotNull(
            jobs.sumOf { it.elapsedMs }.takeIf { it > 0 }?.let { DurationFormatter.formatDurationTr(it) },
            agent.sessionCost(jobs).takeIf { it > 0 }?.let { Pricing.formatUsd(it) },
        ).joinToString(" · ")
    }

private fun buildItems(
    messages: List<ChatMessage>,
    agent: Agent,
): List<DItem> {
    val results = messages.filterIsInstance<ChatMessage.ToolResult>().associateBy { it.callId }
    val latestRoute = messages.lastOrNull { it is ChatMessage.RouteInfo }
    val out = ArrayList<DItem>()

    // Split into turns anchored by ChatMessage.User so intermediate steps (including trailing cost notices)
    // collapse into one calm TraceCapsule immediately above the turn's final assistant reply.
    val chunks = ArrayList<List<Pair<Int, ChatMessage>>>()
    var current = ArrayList<Pair<Int, ChatMessage>>()
    messages.forEachIndexed { idx, msg ->
        // What stands behind a mark is no part of the turn above it.
        val isBorder = msg is ChatMessage.User || ChatMark.isMark(msg) || ChatMark.isMark(current.lastOrNull()?.second)
        if (isBorder && current.isNotEmpty()) {
            chunks += current
            current = ArrayList()
        }
        current += idx to msg
    }
    if (current.isNotEmpty()) chunks += current

    for (chunk in chunks) {
        val (at, first) = chunk.first()
        if (ChatMark.isMark(first)) {
            out += DItem.Mark("mark$at", first as ChatMessage.Notice)
            continue
        }
        if (chunk.any { (_, m) -> (m as? ChatMessage.Notice)?.step != null }) {
            addStoryTurn(chunk, isLastTurn = chunk === chunks.last(), agent, out)
            continue
        }
        val userEntry = chunk.firstOrNull()?.takeIf { it.second is ChatMessage.User }
        if (userEntry != null) {
            out += DItem.Msg(userEntry.second, "m${userEntry.first}")
        }
        val body = if (userEntry != null) chunk.drop(1) else chunk
        val steps = ArrayList<TraceStep>()
        val usages = ArrayList<ChatMessage.UsageRecord>()
        val assistantEntries = ArrayList<Pair<Int, ChatMessage.Assistant>>()
        val errorNotices = ArrayList<Pair<Int, ChatMessage.Notice>>()
        var firstTraceIdx = -1
        var npuBadge: String? = null

        for ((idx, m) in body) {
            when (m) {
                is ChatMessage.ToolResult, ChatMessage.CompactMark -> {
                    Unit
                }

                is ChatMessage.UsageRecord -> {
                    usages += m
                }

                is ChatMessage.RouteInfo -> {
                    if (m.omniCapability != null) {
                        out += DItem.OmniRouteChip(key = "omni-$idx", route = m)
                    } else {
                        if (firstTraceIdx < 0) firstTraceIdx = idx
                        steps += TraceStep.Route(m, isLatest = m === latestRoute)
                    }
                }

                is ChatMessage.ContextBlock -> {
                    if (firstTraceIdx < 0) firstTraceIdx = idx
                    steps += TraceStep.Notice("Bağlam: ${m.label}", m.text.take(20_000))
                }

                is ChatMessage.Summary -> {
                    if (firstTraceIdx < 0) firstTraceIdx = idx
                    steps += TraceStep.Notice("Eski mesajlar özetlendi", m.text)
                }

                is ChatMessage.Notice -> {
                    val npuLine = NpuImpactTelemetry.parseBadgeNotice(m.text)
                    if (npuLine != null) {
                        npuBadge = npuLine
                    } else if (m.isError) {
                        errorNotices += idx to m
                    } else {
                        if (firstTraceIdx < 0) firstTraceIdx = idx
                        val clean = stripLeadingEmoji(m.text)
                        val isCost =
                            m.text.startsWith("\uD83D\uDCB0") || clean.startsWith("Maliyet", ignoreCase = true) ||
                                clean.startsWith("Karar", ignoreCase = true)
                        val isMap = m.text.startsWith("\uD83D\uDDFA")
                        steps += TraceStep.Notice(clean, m.detail, isCost = isCost, isMap = isMap)
                    }
                }

                is ChatMessage.Assistant -> {
                    if (m.toolCalls.isNotEmpty()) {
                        if (firstTraceIdx < 0) firstTraceIdx = idx
                        m.toolCalls.forEach { c -> steps += TraceStep.Tool(c, results[c.id]) }
                    }
                    if (m.text.isNotBlank()) {
                        assistantEntries += idx to m.copy(toolCalls = emptyList())
                    }
                }

                is ChatMessage.User -> {
                    out += DItem.Msg(m, "m$idx")
                }
            }
        }

        // Intermediate assistant messages (if any before final reply) go before capsule,
        // final assistant prose sits directly below the single TraceCapsule.
        if (assistantEntries.size > 1) {
            assistantEntries.dropLast(1).forEach { (idx, a) ->
                out += DItem.Msg(a, "a$idx")
            }
        }

        var turnImpact: TurnImpact? = null
        if (steps.isNotEmpty() || !npuBadge.isNullOrBlank()) {
            val usageCost = if (usages.isNotEmpty()) agent.sessionCost(usages) else 0.0
            val costUsd = if (usageCost > 0.0) usageCost else extractCostFromText(steps)
            val durationLabel = extractDurationLabel(steps)
            val kvCachePercent = extractKvCachePercent(usages, steps)
            val toolSteps = steps.filterIsInstance<TraceStep.Tool>()
            val hasDiff =
                toolSteps.any { diffFilesFor(it.call.name, it.call.args) != null } ||
                    steps.filterIsInstance<TraceStep.Notice>().any { !it.detail.isNullOrBlank() && it.detail.contains("@@") }
            val changedFiles =
                toolSteps
                    .flatMap { s -> diffFilesFor(s.call.name, s.call.args)?.map { it.path } ?: emptyList() }
                    .filter { it.isNotBlank() }
                    .distinct()
            val deliveryReport =
                assistantEntries.lastOrNull()?.second?.deliveryReport as? VpsDeliveryReport
            turnImpact =
                TurnImpact(
                    stepCount = steps.size,
                    toolCount = toolSteps.size,
                    durationLabel = durationLabel,
                    costUsd = costUsd,
                    kvCachePercent = kvCachePercent,
                    hasDiff = hasDiff,
                    npuBadge = npuBadge,
                    deliveryReport = deliveryReport,
                    changedFiles = changedFiles,
                )
            val apkText =
                toolSteps
                    .mapNotNull { it.result?.content }
                    .joinToString("\n")
            if (steps.isNotEmpty()) {
                out +=
                    DItem.TraceCapsule(
                        key = "trace-$firstTraceIdx-${steps.size}",
                        steps = steps,
                        durationLabel = durationLabel,
                        costUsd = costUsd,
                        kvCachePercent = kvCachePercent,
                        apkText = apkText,
                    )
            }
        }

        errorNotices.forEach { (idx, n) ->
            out += DItem.Msg(n, "err$idx")
        }

        assistantEntries.lastOrNull()?.let { (idx, a) ->
            out += DItem.Msg(a, "a$idx", impact = turnImpact, meta = metaOf(usages, agent))
        }
    }
    val delivered = HashSet<String>()
    for (i in out.indices.reversed()) {
        // The pull requests above a split belong to the other chat.
        if (ChatMark.sourceOf((out[i] as? DItem.Mark)?.mark) != null) break
        val item = out[i] as? DItem.Msg ?: continue
        val delivery = (item.m as? ChatMessage.Assistant)?.delivery ?: continue
        if (delivered.add(delivery.prUrl)) out[i] = item.copy(isNewestDelivery = true)
    }
    return out
}

// ---- Screen ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    vm: ChatViewModel,
    onOpenDrawer: (() -> Unit)? = null,
    dockVisible: Boolean = false,
    onOpenSettings: () -> Unit = {},
    onOpenBotSettings: () -> Unit = {},
) {
    var input by rememberSaveable { mutableStateOf("") }
    vm.consentPendingText?.let {
        DataConsentDialog(
            destinations = vm.dataDestinations(),
            onAccept = { vm.acceptDataConsent() },
            onDecline = { vm.declineDataConsent() },
        )
    }
    vm.returnedDraft?.let { words ->
        LaunchedEffect(words) {
            // What was typed in the meantime stays below it.
            input = listOf(words, input).filter { it.isNotBlank() }.joinToString("\n\n")
            vm.onInputChanged(input)
            vm.returnedDraft = null
        }
    }
    var wayBack by remember { mutableStateOf<WayBack?>(null) }
    wayBack?.let { way ->
        GoingBackDialog(way, stopsWork = vm.running, onDismiss = { wayBack = null }) { withCode ->
            wayBack = null
            vm.goBackTo(way.turn, withCode)
        }
    }
    var showContext by remember { mutableStateOf(false) }
    var showSheet by remember { mutableStateOf(false) }
    var showProfiles by remember { mutableStateOf(false) }
    var showDashboard by remember { mutableStateOf(false) }
    val fallbackDrawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val isDark = LocalIsDark.current

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion

    val telemetry = rememberShaderTelemetryState(vm.settings)
    LaunchedEffect(vm.settingsVersion) {
        telemetry.qualityMode = vm.settings.agslQualityMode
    }
    LaunchedEffect(vm.settings.sandboxUrl) {
        if (vm.settings.sandboxUrl.isNotBlank() && vm.vpsTelemetry == null) {
            vm.fetchSandboxTelemetry {}
        }
    }
    val activeAura =
        when {
            vm.running && vm.settings.architectMode &&
                (vm.status?.contains("Mimar", ignoreCase = true) == true || vm.agent.isEvolutionSession) -> AuraState.ARCHITECT_TAKEOVER

            vm.running -> AuraState.STREAMING

            else -> AuraState.IDLE
        }
    LaunchedEffect(activeAura, vm.running) {
        telemetry.syncActiveJobs(
            activeJobs = if (vm.running) 1 else 0,
            running = vm.running,
            architectTakeover = activeAura == AuraState.ARCHITECT_TAKEOVER,
        )
    }

    val scrollOffset by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex * 0.14f + (listState.firstVisibleItemScrollOffset / 1800f)
        }
    }

    val items by remember(vm.messages) { derivedStateOf { buildItems(vm.messages, vm.agent) } }
    val userTurnByMsg by remember(vm.messages) {
        derivedStateOf {
            val map = java.util.IdentityHashMap<ChatMessage, Int>()
            var turn = 0
            for (msg in vm.messages) {
                if (msg is ChatMessage.User) map[msg] = turn++
            }
            map
        }
    }
    val lastCapsuleKey = items.lastOrNull { it is DItem.TraceCapsule }?.key
    val shownApkUrls =
        remember(items) {
            items
                .filterIsInstance<DItem.Msg>()
                .mapNotNull { (it.m as? ChatMessage.Assistant)?.text }
                .flatMap { ApkLinks.find(it) }
                .map { it.first }
                .toSet()
        }

    val followsEnd = rememberFollowsEnd(listState, jumpOn = vm.messages.count { it is ChatMessage.User })

    val openMenu: () -> Unit = onOpenDrawer ?: { scope.launch { fallbackDrawer.open() } }

    val screenBody: @Composable () -> Unit = {
        val canvasModifier =
            if (isDark) {
                Modifier.obsidianNebula(telemetry, scrollOffset = scrollOffset, aura = activeAura)
            } else {
                Modifier.background(Color.White)
            }
        Box(
            Modifier
                .fillMaxSize()
                .then(canvasModifier),
        ) {
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onBackground,
                topBar = {
                    ChatTopBar(
                        vm = vm,
                        telemetry = telemetry,
                        onOpenSettings = onOpenSettings,
                        onOpenBotSettings = onOpenBotSettings,
                        onMenu = openMenu,
                        onRepo = { showProfiles = true },
                    )
                },
            ) { pad ->
                Column(Modifier.padding(pad).fillMaxSize().imePadding()) {
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (vm.showsPlanCards) {
                                item(key = "chat-neural-flow") {
                                    AutonomousNeuralFlowCard(
                                        vm = vm,
                                        telemetry = telemetry,
                                        hasCompletedTurn = lastCapsuleKey != null,
                                    )
                                }
                                item(key = "chat-bento-widgets") {
                                    ChatBentoOverviewRow(vm = vm)
                                }
                            }
                            if (items.isEmpty() && vm.crashBanner == null && vm.webhookEvents.isEmpty() && vm.pendingSpec == null) {
                                item {
                                    ChatEmptyState(onPickStarter = { starter ->
                                        input = starter.prompt
                                        vm.onInputChanged(starter.prompt)
                                    })
                                }
                            }
                            vm.crashBanner?.let { item(key = "crash-banner") { CrashRecoveryBanner(it, onFix = { vm.fixLastCrash() }, onDismiss = vm::dismissCrash) } }
                            vm.runError?.let { err ->
                                item(key = "run-error-banner") {
                                    RunErrorBanner(err, onRetry = vm::compressAndRetry, onDismiss = vm::dismissRunError)
                                }
                            }
                            if (vm.webhookEvents.isNotEmpty()) {
                                item(key = "webhook-banner") {
                                    WebhookEventsBanner(vm.webhookEvents, onFix = vm::resolveWebhookEvent, onDismiss = vm::dismissWebhookEvents)
                                }
                            }
                            vm.pendingSpec?.let { card -> item(key = "spec-card") { SpecCard(card, vm::approveSpec, vm::cancelSpec) } }
                            items(items, key = { it.key }) { item ->
                                when (item) {
                                    is DItem.OmniRouteChip -> {
                                        OmniRoutingChipRow(item.route)
                                    }

                                    is DItem.TraceCapsule -> {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TraceCapsuleRow(
                                                item = item,
                                                active = vm.running && item.key == lastCapsuleKey,
                                                onOverrideArchitect = { vm.rerunAsArchitect() },
                                            )
                                            ApkActions(vm, item.apkText, skipUrls = shownApkUrls)
                                        }
                                    }

                                    is DItem.Story -> {
                                        val running = vm.running && item.isOpen && item.isInLastTurn
                                        WorkStoryView(item.story, running, stopped = item.isOpen && !running, item.elapsedMs, item.costUsd, vm::loadSight)
                                    }

                                    is DItem.Mark -> {
                                        ChatMarkLine(item.mark)
                                    }

                                    is DItem.Msg -> {
                                        when (val m = item.m) {
                                            is ChatMessage.User -> {
                                                val turn = userTurnByMsg[m]
                                                UserBubble(
                                                    m.text,
                                                    m.images,
                                                    onRewind = {
                                                        val way = turn?.let { WayBack.of(vm.messages, it) }
                                                        if (way?.changesCode == true) wayBack = way else if (way != null) vm.goBackTo(way.turn)
                                                    },
                                                    onFork = { if (turn != null) vm.splitAt(turn) },
                                                )
                                            }

                                            is ChatMessage.Assistant -> {
                                                AnswerView(vm, m, item)
                                            }

                                            is ChatMessage.Notice -> {
                                                NoticeItem(m.text, m.detail, m.isError)
                                            }

                                            is ChatMessage.Summary -> {
                                                NoticeItem("Eski mesajlar özetlendi", m.text, false)
                                            }

                                            is ChatMessage.RouteInfo -> {
                                                Unit
                                            }

                                            is ChatMessage.ContextBlock -> {
                                                Unit
                                            }

                                            else -> {
                                                Unit
                                            }
                                        }
                                    }
                                }
                            }
                            vm.activePlan?.let { plan -> item(key = "plan-${plan.id}") { PlanCard(vm, plan) } }
                            val liveStream = vm.streamingText
                            if (vm.running && !liveStream.isNullOrBlank()) {
                                item(key = "streaming-assistant") {
                                    StreamingAssistantView(
                                        text = liveStream,
                                        aura = if (activeAura == AuraState.IDLE) AuraState.STREAMING else activeAura,
                                    )
                                }
                            }
                            if (vm.running) item(key = "running") { RunningRow(vm) }
                            item(key = END_KEY) { Spacer(Modifier.height(1.dp)) }
                        }
                        if (!followsEnd.value) JumpToEnd(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)) { followsEnd.value = true }
                    }

                    vm.pending?.let { p ->
                        Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
                            GlassApprovalCard(
                                pending = p,
                                architectShort = shortModel(vm.agent.architectRef().model),
                                architectOpinion = vm.architectOpinion,
                                askingArchitect = vm.askingArchitect,
                                onApprove = { vm.answer(true) },
                                onAskArchitect = { vm.askLockedArchitectOnPending() },
                                onReject = { vm.answer(false) },
                            )
                        }
                    }

                    val context = LocalContext.current
                    val picker =
                        rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(ImagePrep.MAX_IMAGES)) { uris ->
                            vm.addImages(uris)
                        }
                    val docPicker =
                        rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
                            if (uris.isNotEmpty()) vm.addDocuments(uris)
                        }
                    val speech =
                        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
                            r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { spoken ->
                                val polished = vm.polishVoice(spoken)
                                vm.captureVoiceTranscript(polished)
                                input = (input.trimEnd() + " " + polished).trim()
                                vm.onInputChanged(input)
                            }
                        }

                    val dockClearance by animateDpAsState(
                        targetValue = if (dockVisible) 76.dp else 10.dp,
                        animationSpec = TesseraMotion.dockSpring,
                        label = "composerDockClearance",
                    )

                    val composerShape = RoundedCornerShape(24.dp)
                    Surface(
                        shape = composerShape,
                        color =
                            if (isDark) {
                                SapphirePalette.Panel.copy(
                                    alpha = 0.88f,
                                )
                            } else {
                                MaterialTheme.colorScheme.surface.copy(alpha = 0.96f)
                            },
                        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
                        shadowElevation = 10.dp,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(start = 16.dp, end = 16.dp, bottom = dockClearance)
                                .clip(composerShape)
                                .let { if (isDark) it.liquidGlass(blurRadius = 22.dp, refractionPx = 1.1f) else it }
                                .let {
                                    if (vm.running && telemetry.qualityMode != AgslQualityMode.POWER_SAVE_0FPS) {
                                        it.conicAura(state = activeAura, cornerRadius = SapphireShapes.LargeCorner, borderWidth = 1.1.dp)
                                    } else {
                                        it
                                    }
                                },
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        ) {
                            vm.preview?.let {
                                Text(
                                    it,
                                    style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                    color = coder.muted,
                                    maxLines = 2,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                                )
                            }
                            if (vm.attachments.isNotEmpty()) AttachmentRow(vm.attachments) { vm.removeImage(it) }
                            if (vm.docs.isNotEmpty()) {
                                ChatDocChips(vm.docs.map { it.name }) { name ->
                                    vm.docs.firstOrNull { it.name == name }?.let { vm.removeDocument(it.id) }
                                }
                            }
                            SlashSuggestions(input, vm.settings.promptTemplates) { text ->
                                input = text
                                vm.onInputChanged(text)
                            }
                            InputRow(
                                text = input,
                                running = vm.running,
                                hasAttachments = vm.attachments.isNotEmpty() || vm.docs.any { it.text != null },
                                jobListens = vm.running && vm.currentSessionId in vm.vpsChats,
                                options = { ComposerOptions(vm, onOpenSheet = { showSheet = true }) },
                                queuedPrompts = vm.pendingChatPrompts.toList(),
                                pendingRuns = vm.pendingRunsForCurrentSession,
                                onCancelPendingRun = { vm.cancelPendingRun(it) },
                                chatQueuePaused = vm.chatQueuePaused,
                                chatQueuePauseReason = vm.chatQueuePauseReason,
                                onRemoveQueued = { vm.removeQueuedChatPrompt(it) },
                                onResumeQueue = { vm.resumeChatQueue() },
                                onClearQueue = { vm.clearChatQueue() },
                                pendingVoiceTranscript = vm.pendingVoiceTranscript,
                                onClearVoiceTranscript = { vm.clearPendingVoiceTranscript() },
                                onChange = {
                                    input = it
                                    vm.onInputChanged(it)
                                },
                                onSend = { if (vm.send(input)) input = "" },
                                onStop = { vm.stop() },
                                onPick = {
                                    val msg = photoRoomMessage(vm.attachments.size)
                                    if (msg != null) {
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                    } else {
                                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    }
                                },
                                onPickDocument = { docPicker.launch(ChatTranscriptExporter.DOCUMENT_MIME_TYPES) },
                                onMic = {
                                    val lang = if (Locale.getDefault().language == "tr") "tr-TR" else Locale.getDefault().toLanguageTag()
                                    val intent =
                                        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                                            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Görevini söyle")
                                    try {
                                        speech.launch(intent)
                                    } catch (_: ActivityNotFoundException) {
                                        Toast.makeText(context, "Bu cihazda ses tanıma bulunamadı", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (onOpenDrawer == null) {
        ModalNavigationDrawer(
            drawerState = fallbackDrawer,
            gesturesEnabled = fallbackDrawer.isOpen,
            drawerContent = {
                HistoryDrawer(
                    vm = vm,
                    onOpen = { id ->
                        vm.closeKonsey()
                        vm.openSession(id)
                        scope.launch { fallbackDrawer.close() }
                    },
                    onNewChat = {
                        vm.closeKonsey()
                        vm.newChat()
                        scope.launch { fallbackDrawer.close() }
                    },
                    onDashboard = {
                        showDashboard = true
                        scope.launch { fallbackDrawer.close() }
                    },
                    onOpenKonsey = {
                        vm.openKonsey()
                        scope.launch { fallbackDrawer.close() }
                    },
                )
            },
        ) {
            screenBody()
        }
    } else {
        screenBody()
    }

    if (showProfiles) {
        ModalBottomSheet(
            onDismissRequest = { showProfiles = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            ProfileSheet(vm, onDone = { showProfiles = false })
        }
    }
    if (showDashboard) CostDashboard(vm, onDismiss = { showDashboard = false })
    if (showSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SystemBarsEffect()
            ControlSheet(vm, onOpenContext = {
                showSheet = false
                showContext = true
            })
        }
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(vm.askNotificationPermission) {
        if (vm.askNotificationPermission) {
            vm.notificationPermissionAsked()
            if (android.os.Build.VERSION.SDK_INT >= 33) notifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    vm.visionWarning?.let { w ->
        AlertDialog(
            onDismissRequest = { vm.answerVisionWarning(false) },
            title = { Text(stringResource(R.string.ui_model_gorselleri_goremiyor)) },
            text = { Text(w) },
            confirmButton = {
                TextButton(onClick = {
                    vm.answerVisionWarning(true)
                    input = ""
                }) { Text(stringResource(R.string.ui_yine_de_gonder)) }
            },
            dismissButton = { TextButton(onClick = { vm.answerVisionWarning(false) }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
    if (showContext) ContextDialog(vm, onDismiss = { showContext = false })
}

@Composable
private fun ChatTopBar(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    onOpenSettings: () -> Unit,
    onOpenBotSettings: () -> Unit,
    onMenu: () -> Unit = {},
    onRepo: () -> Unit = {},
) {
    var overflowMenu by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val s = vm.settings
    val isDark = LocalIsDark.current
    val repo = vm.headerRepo.substringAfterLast('/').ifBlank { "coder" }
    val branch = vm.headerBranch
    val isVps = s.executionMode != com.suarez.coder.execution.ExecutionMode.ZERO_VPS_ACTIONS && s.sandboxUrl.isNotBlank()
    val vpsOk = vm.vpsTelemetry?.ok == true
    val dotColor =
        when {
            vpsOk -> SapphirePalette.EmeraldLive
            isVps && vm.vpsTelemetry == null -> SapphirePalette.EmeraldLive.copy(alpha = 0.72f)
            isVps -> coder.cacheMid
            else -> coder.muted
        }

    Column(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onMenu,
                modifier =
                    Modifier
                        .size(38.dp)
                        .background(if (isDark) SapphirePalette.Interactive else Color(0xFFF0F2F5), CircleShape)
                        .pressScale(hapticOnPress = false),
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    "Sohbetler",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    modifier = Modifier.size(20.dp),
                )
            }

            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                val avatarColors = listOf(Color(0xFF1D6BFF), Color(0xFF7357E8), Color(0xFF0F9D76), Color(0xFFE57936))
                val avatarColor =
                    remember(vm.currentSessionId) {
                        avatarColors[Math.floorMod(vm.currentSessionId.hashCode(), avatarColors.size)]
                    }
                Surface(
                    onClick = onRepo,
                    shape = RoundedCornerShape(50),
                    color = if (isDark) SapphirePalette.Panel else Color.White,
                    border = BorderStroke(0.7.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.fillMaxWidth(0.96f),
                ) {
                    Row(
                        Modifier.padding(start = 6.dp, end = 10.dp, top = 5.dp, bottom = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier.size(34.dp).clip(CircleShape).background(avatarColor.copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(vm.headerTitle.take(1).uppercase(), color = avatarColor, fontWeight = FontWeight.Bold)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                            Text(
                                vm.headerTitle,
                                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "$repo${branch.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
                                style = MaterialTheme.typography.labelSmall,
                                color = coder.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(stringResource(R.string.ui_text_5), style = MaterialTheme.typography.titleLarge, color = coder.muted)
                    }
                }
            }

            IconButton(
                onClick = { vm.newChat() },
                modifier =
                    Modifier
                        .size(38.dp)
                        .background(if (isDark) SapphirePalette.Interactive else Color(0xFFF0F2F5), CircleShape)
                        .pressScale(hapticOnPress = false),
            ) {
                Icon(
                    Icons.Rounded.Add,
                    "Yeni sohbet",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    modifier = Modifier.size(20.dp),
                )
            }
            IconButton(
                onClick = { overflowMenu = true },
                modifier =
                    Modifier
                        .size(38.dp)
                        .background(if (isDark) SapphirePalette.Interactive else Color(0xFFF0F2F5), CircleShape)
                        .pressScale(hapticOnPress = false),
            ) {
                Icon(
                    Icons.Filled.MoreVert,
                    "Daha fazla",
                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                    modifier = Modifier.size(20.dp),
                )
            }
            DropdownMenu(expanded = overflowMenu, onDismissRequest = { overflowMenu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_bot_profillerini_yonet)) },
                    onClick = {
                        overflowMenu = false
                        onOpenBotSettings()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_sohbeti_dosya_olarak_paylas)) },
                    onClick = {
                        overflowMenu = false
                        Toast.makeText(context, vm.shareChatTranscript(), Toast.LENGTH_SHORT).show()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_ayarlar)) },
                    onClick = {
                        overflowMenu = false
                        onOpenSettings()
                    },
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                if (s.architectMode) {
                    "Mimar · ${shortModel(
                        vm.agent.architectRef().model,
                    )}"
                } else {
                    "Tek Model · ${shortModel(vm.agent.singleRef().model)}"
                },
                style = Mono.micro,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            TesseraTopBarStatus(vm = vm, telemetry = telemetry)
        }
    }
}

@Composable
private fun AutonomousNeuralFlowCard(
    vm: ChatViewModel,
    telemetry: ShaderTelemetryState,
    hasCompletedTurn: Boolean,
) {
    val plan = vm.activePlan
    val activeStageIdx =
        when {
            plan?.state == PlanState.DONE || (!vm.running && hasCompletedTurn && plan == null) -> {
                3
            }

            plan?.state == PlanState.RUNNING -> {
                val done = plan.tasks.count { it.status == TaskStatus.DONE }
                when {
                    done >= plan.tasks.size && plan.tasks.isNotEmpty() -> 2
                    done > 0 -> 1
                    else -> 0
                }
            }

            vm.running -> {
                if (vm.status?.contains("Gate", ignoreCase = true) == true) 2 else 1
            }

            else -> {
                0
            }
        }
    val stages = listOf("Plan", "İşçi", "Gate", "PR ✓")
    val animate = telemetry.clockRunning && telemetry.qualityMode != AgslQualityMode.POWER_SAVE_0FPS

    TesseraDarkSapphireCard(showMosaicGrid = false) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Otonom Sinir Ağı Akışı",
                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                Text(
                    when {
                        plan != null -> plan.mode.label
                        vm.running -> "Canlı Yürütme"
                        hasCompletedTurn -> "Doğrulandı"
                        else -> "Beklemede"
                    },
                    style = Mono.micro,
                    color = Color.White.copy(alpha = 0.78f),
                )
            }
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp)
                            .height(14.dp),
                ) {
                    // Kesik çizgi fazı çizim aşamasında okunur; kart her karede yeniden oluşturulmaz.
                    val dashPhase = if (animate) (telemetry.frameTimeSec.toFloat() * 28f) else 0f
                    val y = size.height * 0.5f
                    drawLine(
                        color = Color.White.copy(alpha = 0.25f),
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 1.6.dp.toPx(),
                        cap = StrokeCap.Round,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), -dashPhase),
                    )
                    val activeFrac = ((activeStageIdx).toFloat() / 3f).coerceIn(0f, 1f)
                    if (activeFrac > 0f) {
                        drawLine(
                            color = TesseraSpatialPalette.SuccessEmerald,
                            start = Offset(0f, y),
                            end = Offset(size.width * activeFrac, y),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    stages.forEachIndexed { idx, label ->
                        val reached = idx <= activeStageIdx && (hasCompletedTurn || vm.running || plan != null)
                        val current = idx == activeStageIdx && (vm.running || plan?.state == PlanState.RUNNING)
                        val chipColor =
                            when {
                                current -> TesseraSpatialPalette.AccentAzure
                                reached -> TesseraSpatialPalette.SuccessEmerald
                                else -> Color.White.copy(alpha = 0.14f)
                            }
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = chipColor,
                            border = BorderStroke(0.6.dp, Color.White.copy(alpha = if (reached || current) 0.48f else 0.18f)),
                        ) {
                            Text(
                                text = label,
                                style = Mono.micro.copy(fontWeight = FontWeight.SemiBold),
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
            val wt = vm.wheelTelemetry
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                WheelTelemetryPill(wt.activeGear.shortLabel)
                WheelTelemetryPill("L2 Sayfa: ${wt.l2PagedCount}")
                WheelTelemetryPill("LOW:${wt.effortLowCount} MED:${wt.effortMediumCount} HIGH:${wt.highCombinedCount}")
                WheelTelemetryPill("${wt.activeRing.shortLabel} · İşçi:${wt.parallelWorkerCount}")
                if (wt.failureChordCount > 0) {
                    WheelTelemetryPill("FailureChord: ${wt.failureChordCount}")
                }
                if (wt.activePrefixHash.isNotBlank()) {
                    WheelTelemetryPill("Önek #${wt.activePrefixHash.take(6)} · %${wt.prefixCacheReusePercent}")
                }
            }
        }
    }
}

@Composable
private fun WheelTelemetryPill(text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = Color.White.copy(alpha = 0.12f),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.24f)),
    ) {
        Text(
            text = text,
            style = Mono.micro,
            color = Color.White.copy(alpha = 0.92f),
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
        )
    }
}

@Composable
private fun ChatBentoOverviewRow(vm: ChatViewModel) {
    val isDark = LocalIsDark.current
    val plan = vm.activePlan
    val totalTasks = plan?.tasks?.size ?: 0
    val doneTasks = plan?.tasks?.count { it.status == TaskStatus.DONE } ?: 0
    val dagProgress = if (totalTasks > 0) doneTasks.toFloat() / totalTasks.toFloat() else 0f

    val usageRecords = vm.messages.filterIsInstance<ChatMessage.UsageRecord>()
    val totalInput = usageRecords.sumOf { it.usage.input }
    val totalCached = usageRecords.sumOf { it.usage.cached }
    val cacheHitPct = if (totalInput > 0L) ((totalCached.toFloat() / totalInput.toFloat()) * 100f).toInt().coerceIn(0, 100) else 0
    val sessionCost = vm.agent.sessionCost(vm.messages)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TesseraSurfaceCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraCircularProgressRing(
                    progress = dagProgress,
                    progressColor = TesseraSpatialPalette.PrimaryBlue,
                    trackColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.ChatBg,
                    centerLabel = if (totalTasks > 0) "$doneTasks/$totalTasks" else "0/0",
                    size = 46.dp,
                    strokeWidth = 4.5.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "DAG İlerleme",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        plan?.state?.label ?: "Hazır",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        TesseraSurfaceCard(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.AccountBalanceWallet,
                    tone = TesseraTone.COCKPIT,
                    boxSize = 42.dp,
                    iconSize = 19.dp,
                )
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        "FinOps KV-Cache",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "%$cacheHitPct · ${Pricing.formatUsd(sessionCost)}",
                        style = Mono.micro.copy(fontWeight = FontWeight.SemiBold),
                        color = TesseraSpatialPalette.CockpitFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val wt = vm.wheelTelemetry
                    Text(
                        "${wt.activeGear.shortLabel} · L2 Sayfa: ${wt.l2PagedCount} · L${wt.effortLowCount}/M${wt.effortMediumCount}/H${wt.highCombinedCount}",
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun AutonomousImpactReportBlock(impact: TurnImpact) {
    val report = impact.deliveryReport
    // Birincil yüzey: temiz Türkçe özet (Ne yapıldı / Değişen dosyalar / Sonuç·PR).
    // Tüm teknik telemetri (KV-cache, model kırılımı, NPU rozeti, süre/maliyet ham dökümü)
    // katlanık "Detaylar" bölümüne taşınır.
    val clean =
        remember(impact) {
            val rawDetails =
                buildString {
                    appendLine("${impact.stepCount} adım · ${impact.toolCount} araç çağrısı")
                    (report?.durationLabel ?: impact.durationLabel)?.let { appendLine("Süre: $it") }
                    if (impact.costUsd > 0.0) appendLine("Maliyet: ${Pricing.formatUsd(impact.costUsd)}")
                    impact.kvCachePercent?.let { appendLine("KV-cache %$it") }
                    if (impact.hasDiff) appendLine("Diff doğrulandı")
                    report?.modelBreakdown?.forEach { appendLine(it.displayLine()) }
                    report?.visualProof?.let { appendLine(it.displayLine()) }
                    impact.npuBadge?.let { appendLine(it) }
                }.trim()
            ResultSummaryFormatter.fromRun(
                whatHappened =
                    report?.whatWasDone?.takeIf { it.isNotBlank() }
                        ?: if (impact.hasDiff) {
                            "Kod değişikliği yapıldı ve çalışma özeti doğrulandı."
                        } else {
                            "Asistan bu turdaki işlemleri tamamladı."
                        },
                changedFiles = impact.changedFiles,
                status = ReportStatus.SUCCESS,
                rawDetails = rawDetails,
            )
        }
    ResultSummaryCard(
        report = clean,
        title = "Otonom Çözüm ve Etki Raporu",
    )
}

@Composable
private fun TraceCapsuleRow(
    item: DItem.TraceCapsule,
    active: Boolean,
    onOverrideArchitect: () -> Unit,
) {
    val isDark = LocalIsDark.current
    var expanded by remember(item.key) { mutableStateOf(false) }

    val summaryText =
        buildString {
            if (active) {
                append("✦ ${item.steps.size} adımda çözülüyor…")
            } else {
                val worked = item.steps.any { it is TraceStep.Tool }
                append(if (worked) "✦ ${item.steps.size} adımda çözüldü" else "✦ Ayrıntılar")
            }
            item.durationLabel?.let { append(" · ").append(it) }
            if (item.costUsd > 0.0) {
                append(" · ").append(Pricing.formatUsd(item.costUsd))
            }
            // KV-cache yüzdesi birincil yüzeyde gösterilmez; açık "Detaylar" panelindeki
            // telemetri satırında kalır.
            append(if (expanded) " ▴" else " ▾")
        }

    Column(
        Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = TesseraMotion.expandSpring),
    ) {
        Row(
            Modifier
                .clip(CircleShape)
                .pressScale(targetScale = 0.97f, hapticOnPress = false)
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (active) {
                CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp, color = SapphirePalette.SapphireAccent)
            }
            Text(
                summaryText,
                style =
                    MaterialTheme.typography.bodySmall.copy(
                        fontSize = 12.5.sp,
                        fontFeatureSettings = "tnum",
                    ),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        if (expanded) {
            Spacer(Modifier.height(6.dp))
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    // Teknik telemetri yalnızca açık detay panelinde görünür.
                    val telemetryLine =
                        buildString {
                            item.durationLabel?.let { append("Süre: ").append(it) }
                            if (item.costUsd > 0.0) {
                                if (isNotEmpty()) append(" · ")
                                append("Maliyet: ").append(Pricing.formatUsd(item.costUsd))
                            }
                            item.kvCachePercent?.let {
                                if (isNotEmpty()) append(" · ")
                                append("KV-cache %").append(it)
                            }
                        }
                    if (telemetryLine.isNotBlank()) {
                        Text(
                            telemetryLine,
                            style = Mono.tiny,
                            color = coder.muted,
                            modifier = Modifier.testTag("trace_telemetry_line"),
                        )
                    }
                    item.steps.forEach { step ->
                        when (step) {
                            is TraceStep.Route -> TraceRouteRow(step.m, step.isLatest, onOverrideArchitect)
                            is TraceStep.Notice -> TraceNoticeRow(step)
                            is TraceStep.Tool -> ToolRow(step.call, step.result, isActive = active && step.result == null)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OmniRoutingChipRow(route: ChatMessage.RouteInfo) {
    val isDark = LocalIsDark.current
    var detailOpen by remember(route) { mutableStateOf(false) }
    val cap = remember(route.omniCapability) { OmniCapability.fromNameOrNull(route.omniCapability) }
    val accent =
        when (cap) {
            OmniCapability.RESEARCH_READ_ONLY -> TesseraSpatialPalette.SuccessEmerald
            OmniCapability.CODE_BUILD_VPS -> TesseraSpatialPalette.PrimaryBlue
            OmniCapability.UI_VERIFY_WEB -> SapphirePalette.SapphireAccent
            OmniCapability.ADVERSARIAL_REVIEW -> TesseraSpatialPalette.WarningAmber
            OmniCapability.COUNCIL_DEBATE -> SapphirePalette.ChampagneGold
            OmniCapability.DIRECT_CHAT, null -> MaterialTheme.colorScheme.primary
        }
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = TesseraMotion.expandSpring),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Surface(
            onClick = { if (!route.detail.isNullOrBlank()) detailOpen = !detailOpen },
            shape = CircleShape,
            color = accent.copy(alpha = if (isDark) 0.16f else 0.10f),
            border = BorderStroke(0.6.dp, accent.copy(alpha = 0.40f)),
            modifier =
                Modifier
                    .pressScale(targetScale = 0.98f, hapticOnPress = false)
                    .testTag("omni_routing_chip"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(13.dp),
                )
                if (route.omniReadOnly) {
                    Icon(
                        imageVector = Icons.Outlined.Lock,
                        contentDescription = "Salt-Okunur",
                        tint = accent,
                        modifier = Modifier.size(12.dp),
                    )
                }
                Text(
                    text = route.text + if (!route.detail.isNullOrBlank()) (if (detailOpen) " ▴" else " ▾") else "",
                    style = Mono.micro.copy(fontWeight = FontWeight.Medium),
                    color = if (isDark) Color.White.copy(alpha = 0.92f) else accent,
                    maxLines = if (detailOpen) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val detail = route.detail
        if (detailOpen && !detail.isNullOrBlank()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, accent.copy(alpha = 0.28f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = detail,
                    style = Mono.tiny,
                    color = coder.muted,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun TraceRouteRow(
    m: ChatMessage.RouteInfo,
    isLatest: Boolean,
    onOverride: () -> Unit,
) {
    var detailOpen by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = TesseraMotion.expandSpring)
            .clickable(enabled = m.detail != null) { detailOpen = !detailOpen },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stripLeadingEmoji(m.text) + if (m.detail != null) (if (detailOpen) " ▴" else " ▾") else "",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
        )
        val routeDetail = m.detail
        if (detailOpen && routeDetail != null) {
            Text(routeDetail, style = Mono.tiny, color = coder.muted)
        }
        if (isLatest && m.canOverride) {
            TextButton(onClick = onOverride, contentPadding = PaddingValues(0.dp)) {
                Text(
                    stringResource(R.string.ui_mimar_modu_nda_yeniden_calistir),
                    style = MaterialTheme.typography.labelMedium,
                    color = coder.architect,
                )
            }
        }
    }
}

@Composable
private fun TraceNoticeRow(step: TraceStep.Notice) {
    var open by remember { mutableStateOf(false) }
    val diff = rememberDiffFiles(step.detail)
    var showDiff by remember { mutableStateOf(false) }
    if (showDiff && diff != null) DiffViewer(diff) { showDiff = false }
    Column(
        Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = TesseraMotion.expandSpring)
            .clickable(enabled = step.detail != null) { open = !open },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                when {
                    step.isCost -> Icons.Outlined.AccountBalanceWallet
                    step.isMap -> Icons.Outlined.Layers
                    else -> Icons.Outlined.Info
                },
                contentDescription = null,
                tint = coder.muted,
                modifier = Modifier.size(14.dp),
            )
            Text(
                step.title + if (step.detail != null) (if (open) " ▴" else " ▾") else "",
                style = if (step.isCost) Mono.tiny else MaterialTheme.typography.bodySmall,
                color = coder.muted,
                maxLines = if (open) 6 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (diff != null) {
            TextButton(onClick = { showDiff = true }, contentPadding = PaddingValues(0.dp)) {
                Text(stringResource(R.string.ui_diff_i_goruntule), style = MaterialTheme.typography.labelMedium, color = coder.editor)
            }
        }
        if (open && step.detail != null) {
            CodeBox(step.detail.take(30_000))
        }
    }
}

/** What the assistant said, on the plain canvas like the live text before it, and what it delivered. */
@Composable
private fun AnswerView(
    vm: ChatViewModel,
    message: ChatMessage.Assistant,
    item: DItem.Msg,
) {
    val words = remember(message) { JobTranscript.wordsOf(message) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (words.isNotBlank()) MarkdownText(words)
        ApkActions(vm, message.text)
        message.delivery?.let { delivery ->
            if (item.isNewestDelivery && delivery.isOpen && !vm.running) KeepCurrent(vm, delivery)
            DeliveryCard(
                delivery = delivery,
                newest = item.isNewestDelivery,
                loadDiff = { vm.diffOf(delivery) },
                onRefresh = { vm.refreshDelivery(delivery) },
                onMerge = { vm.mergeDelivery(delivery) },
                onSay = if (vm.running) null else vm::sendForTap,
            )
        }
        item.impact?.takeIf { it.changedSomething }?.let { AutonomousImpactReportBlock(it) }
        if (words.isNotBlank()) AnswerFoot(words, item.meta)
    }
}

private const val ASK_GITHUB_AGAIN_MS = 30_000L

/**
 * Asks GitHub how the pull request stands when its card comes into sight, and again and again while its checks run. Checks
 * that have ended start again when the code goes back.
 */
@Composable
private fun KeepCurrent(
    vm: ChatViewModel,
    delivery: Delivery,
) {
    val number = delivery.prNumber ?: return
    val owner = LocalLifecycleOwner.current
    var askedAt by rememberSaveable(delivery.prUrl) { mutableLongStateOf(0L) }
    LaunchedEffect(delivery.prUrl) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(askedAt + ASK_GITHUB_AGAIN_MS - System.currentTimeMillis())
                askedAt = System.currentTimeMillis()
                vm.refreshDelivery(vm.lastDelivery(number) ?: break)
                snapshotFlow { vm.lastDelivery(number) }.first { it != null && it.isOpen && ciWords(it).second == CiTone.OPEN }
            }
        }
    }
}

@Composable
private fun AnswerFoot(
    words: String,
    meta: String,
) {
    val clipboard = LocalClipboardManager.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onClick = { clipboard.setText(AnnotatedString(words)) }, modifier = Modifier.offset(x = (-7).dp).size(28.dp)) {
            Icon(Icons.Outlined.ContentCopy, "Yanıtı kopyala", tint = coder.muted.copy(alpha = 0.75f), modifier = Modifier.size(14.dp))
        }
        if (meta.isNotEmpty()) Text(meta, style = SapphireType.numericStyle.copy(fontSize = 11.sp), color = coder.muted, maxLines = 1)
    }
}

private const val END_KEY = "chat-end"

/**
 * Keeps the end of the chat in view while new text and steps arrive. A drag of the user stops that, so nobody is pulled
 * away while reading; coming back to the end or a new message ([jumpOn]) starts it again.
 */
@Composable
private fun rememberFollowsEnd(
    state: LazyListState,
    jumpOn: Int,
): MutableState<Boolean> {
    val follows = remember { mutableStateOf(true) }
    LaunchedEffect(jumpOn) { follows.value = true }
    LaunchedEffect(state) { state.interactionSource.interactions.collect { if (it is DragInteraction.Start) follows.value = false } }
    LaunchedEffect(state) {
        snapshotFlow { !state.canScrollForward && !state.isScrollInProgress }.collect { isAtEnd -> if (isAtEnd) follows.value = true }
    }
    LaunchedEffect(state) {
        snapshotFlow { follows.value && state.canScrollForward }.collect { isBehind ->
            if (!isBehind) return@collect
            try {
                state.animateScrollToItem(state.layoutInfo.totalItemsCount - 1)
            } catch (_: CancellationException) {
                // The user took over the scrolling. Only the end of the screen itself ends this.
                currentCoroutineContext().ensureActive()
            }
        }
    }
    return follows
}

@Composable
private fun JumpToEnd(
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val isDark = LocalIsDark.current
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = TesseraSurfaces.elevated(isDark),
        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
        shadowElevation = 4.dp,
        modifier = modifier.testTag("chat_jump_to_end"),
    ) {
        Icon(Icons.Rounded.ArrowDownward, "En sona git", tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f), modifier = Modifier.padding(9.dp).size(18.dp))
    }
}

@Composable
private fun StreamingAssistantView(
    text: String,
    aura: AuraState,
) {
    val lastBreak = text.lastIndexOf('\n')
    val settled = if (lastBreak > 0) text.substring(0, lastBreak) else ""
    val tail = if (lastBreak > 0) text.substring(lastBreak + 1) else text
    val revealTarget = if (tail.isEmpty() || text.endsWith('\n')) 1f else 0.90f
    val revealProgress by animateFloatAsState(
        targetValue = revealTarget,
        animationSpec = SapphireMotion.soft,
        label = "streamReveal",
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (settled.isNotBlank()) {
            MarkdownText(settled)
        }
        if (tail.isNotBlank()) {
            Box(Modifier.fillMaxWidth().streamingTypeReveal(progress = revealProgress, glow = aura.colorA)) {
                MarkdownText(tail)
            }
        }
    }
}

@Composable
private fun GlassApprovalCard(
    pending: PendingConfirm,
    architectShort: String,
    architectOpinion: String?,
    askingArchitect: Boolean,
    onApprove: () -> Unit,
    onAskArchitect: () -> Unit,
    onReject: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    val emerald = SapphirePalette.EmeraldLive
    val gold = SapphirePalette.ChampagneGold
    val coral = Color(0xFFFB7185)
    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface,
        border = BorderStroke(0.5.dp, gold.copy(alpha = 0.40f)),
        modifier =
            Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = TesseraMotion.expandSpring)
                .clip(SapphireShapes.CardShape)
                .let { if (isDark) it.liquidGlass(blurRadius = 20.dp, refractionPx = 1.1f) else it },
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(pending.title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
            Box(Modifier.heightIn(max = 150.dp)) {
                CodeBox(pending.body)
            }
            if (askingArchitect) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp, color = gold)
                    Text(
                        stringResource(R.string.uif_kilitli_mimar_inceliyor, architectShort),
                        style = MaterialTheme.typography.bodySmall,
                        color = gold,
                    )
                }
            } else if (!architectOpinion.isNullOrBlank()) {
                Surface(
                    shape = SapphireShapes.ChipShape,
                    color = gold.copy(alpha = 0.10f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        "Mimar ($architectShort): $architectOpinion",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onApprove()
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Text(pending.okText.ifBlank { "Onayla" }, style = MaterialTheme.typography.labelLarge, color = emerald)
                }
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onAskArchitect()
                    },
                    enabled = !askingArchitect,
                    border = BorderStroke(0.5.dp, gold.copy(alpha = 0.45f)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Text(stringResource(R.string.ui_mimara_sor), style = MaterialTheme.typography.labelLarge, color = gold)
                }
                OutlinedButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onReject()
                    },
                    border = BorderStroke(0.5.dp, coral.copy(alpha = 0.45f)),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    Text(pending.cancelText.ifBlank { "Reddet" }, style = MaterialTheme.typography.labelLarge, color = coral)
                }
            }
        }
    }
}

/** What the next message goes to and how: the model, the router and the visual proof. */
@Composable
private fun ComposerOptions(
    vm: ChatViewModel,
    onOpenSheet: () -> Unit,
) {
    val s = vm.settings
    val model =
        if (s.architectMode) {
            "${shortModel(vm.agent.architectRef().model)} · ${shortModel(vm.agent.editorRef().model)}"
        } else {
            shortModel(vm.agent.singleRef().model)
        }
    ComposerChip(model, active = false, trailing = Icons.Rounded.ExpandMore, onClick = onOpenSheet)
    ComposerChip(
        "@tessera",
        active = vm.isOmniModeActive(),
        Modifier.testTag("omni_mode_toggle"),
        leading = Icons.Outlined.AutoAwesome,
        onClick = { vm.setOmniRouterEnabled(!vm.settings.omniRouterEnabled) },
    )
    ComposerChip(
        stringResource(R.string.ui_gorsel_kanit),
        active = vm.visualProofEnabled || vm.attachments.isNotEmpty(),
        enabled = !vm.running,
        onClick = { vm.toggleVisualProof() },
    )
    if (s.contextFiles.isNotEmpty()) {
        Text("${s.contextFiles.size} dosya", style = SapphireType.numericStyle.copy(fontSize = 11.sp), color = coder.muted, maxLines = 1)
    }
}

@Composable
private fun ComposerChip(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leading: ImageVector? = null,
    trailing: ImageVector? = null,
    onClick: () -> Unit,
) {
    val accent = if (LocalIsDark.current) SapphirePalette.SapphireAccent else TesseraSpatialPalette.PrimaryBlue
    val ink = (if (active) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f)).let { if (enabled) it else it.copy(alpha = 0.40f) }
    val idle = if (LocalIsDark.current) SapphirePalette.Interactive else MaterialTheme.colorScheme.surfaceVariant
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = if (active) accent.copy(alpha = 0.14f) else idle,
        modifier = modifier.pressScale(targetScale = 0.95f, hapticOnPress = false),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            leading?.let { Icon(it, contentDescription = null, tint = ink, modifier = Modifier.size(13.dp)) }
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium),
                color = ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 132.dp),
            )
            trailing?.let { Icon(it, contentDescription = null, tint = ink, modifier = Modifier.size(15.dp)) }
        }
    }
}

@Composable
private fun InputRow(
    text: String,
    running: Boolean,
    hasAttachments: Boolean,
    jobListens: Boolean = false,
    onChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onPick: () -> Unit,
    onMic: () -> Unit,
    onPickDocument: () -> Unit = {},
    options: @Composable RowScope.() -> Unit = {},
    pendingVoiceTranscript: String = "",
    onClearVoiceTranscript: () -> Unit = {},
    queuedPrompts: List<String> = emptyList(),
    chatQueuePaused: Boolean = false,
    chatQueuePauseReason: String = "",
    onRemoveQueued: (Int) -> Unit = {},
    onResumeQueue: () -> Unit = {},
    onClearQueue: () -> Unit = {},
    pendingRuns: List<com.suarez.coder.data.PendingRunRecord> = emptyList(),
    onCancelPendingRun: (String) -> Unit = {},
) {
    Column(Modifier.fillMaxWidth()) {
        pendingRuns.forEachIndexed { index, record ->
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Sırada (${index + 1}. sıra)",
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onCancelPendingRun(record.queueId) }) { Text("İptal et") }
            }
        }
        if (queuedPrompts.isNotEmpty() || chatQueuePaused) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                queuedPrompts.forEachIndexed { index, prompt ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "#${index + 1} $prompt",
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(onClick = { onRemoveQueued(index) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Outlined.Close, "Sıradaki promptu kaldır", tint = coder.muted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
                if (chatQueuePaused) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            chatQueuePauseReason.ifBlank { "Kuyruk duraklatıldı" },
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.warn,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onResumeQueue) { Text(stringResource(R.string.ui_devam_et)) }
                        TextButton(onClick = onClearQueue) { Text(stringResource(R.string.ui_temizle)) }
                    }
                }
            }
        }
        if (pendingVoiceTranscript.isNotBlank()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Sesli Özet Hazır: " + pendingVoiceTranscript.trim().take(80),
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClearVoiceTranscript, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Outlined.Close, "Sesli özeti temizle", tint = coder.muted, modifier = Modifier.size(16.dp))
                }
            }
        }
        ChatComposerBar(
            text = text,
            running = running,
            hasAttachments = hasAttachments,
            jobListens = jobListens,
            onChange = onChange,
            onSend = onSend,
            onStop = onStop,
            onPickImage = onPick,
            onPickDocument = onPickDocument,
            onMic = onMic,
            options = options,
        )
    }
}

@Composable
private fun SlashSuggestions(
    input: String,
    templates: List<Pair<String, String>>,
    onPick: (String) -> Unit,
) {
    if (!input.startsWith("/") || input.contains(' ') || input.contains('\n')) return
    val query = input.removePrefix("/").lowercase()
    val matches = templates.filter { it.first.lowercase().startsWith(query) }
    if (matches.isEmpty()) return
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CardSurface,
        border = BorderStroke(0.5.dp, coder.border),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(vertical = 4.dp)) {
            matches.forEach { (name, text) ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPick(text) }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("/$name", style = Mono.small, color = coder.architect, modifier = Modifier.width(96.dp))
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun Thumb(
    path: String,
    size: Int,
    modifier: Modifier = Modifier,
) {
    val bmpState =
        produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, path) {
            value =
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
                    }.getOrNull()
                }
        }
    val bmp = bmpState.value
    if (bmp != null) {
        Image(
            bmp,
            null,
            contentScale = ContentScale.Crop,
            modifier = modifier.size(size.dp).clip(RoundedCornerShape(10.dp)),
        )
    } else {
        Box(
            modifier.size(size.dp).clip(RoundedCornerShape(10.dp)).background(SapphirePalette.Interactive),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.Image, null, tint = coder.muted, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AttachmentRow(
    paths: List<String>,
    onRemove: (String) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        paths.forEach { p ->
            Box {
                Thumb(p, 56)
                Text(
                    "×",
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier =
                        Modifier
                            .align(Alignment.TopEnd)
                            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                            .clickable { onRemove(p) }
                            .padding(horizontal = 6.dp),
                )
            }
        }
        Text(
            "${paths.size}/${ImagePrep.MAX_IMAGES}",
            style = Mono.tiny,
            color = coder.muted,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
    }
}

@Composable
fun ApkActions(
    vm: ChatViewModel,
    text: String,
    skipUrls: Set<String> = emptySet(),
) {
    if (!text.contains("http")) return
    val links = remember(text, skipUrls) { ApkLinks.find(text).filter { it.first !in skipUrls } }
    if (links.isEmpty()) return
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        links.forEach { (url, target) ->
            val state = vm.downloads[url]
            val label =
                when (state) {
                    null -> "İndir ve Kur"
                    is DownloadState.Running -> "İndiriliyor %${state.percent}"
                    is DownloadState.Ready -> "Kur"
                    is DownloadState.Failed -> "Tekrar dene"
                }
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(
                    onClick = {
                        when (state) {
                            is DownloadState.Ready -> {
                                val started = runCatching { ApkInstaller.install(context, File(state.path)) }.getOrElse { false }
                                if (!started) {
                                    Toast
                                        .makeText(
                                            context,
                                            "Tessera'ya uygulama yükleme izni verin, sonra tekrar dokunun",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                }
                            }

                            is DownloadState.Running -> {
                                Unit
                            }

                            else -> {
                                vm.downloadApk(url, target)
                            }
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                    modifier = Modifier.pressScale(hapticOnPress = false),
                ) {
                    if (state is DownloadState.Running) {
                        CircularProgressIndicator(
                            progress = { state.percent / 100f },
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = coder.editor,
                        )
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(label, style = MaterialTheme.typography.labelLarge, color = SapphirePalette.SapphireAccent)
                }
                Spacer(Modifier.width(10.dp))
                Text(
                    (state as? DownloadState.Failed)?.message ?: url.substringAfter("github.com/").take(48),
                    style = Mono.tiny,
                    color = if (state is DownloadState.Failed) coder.warn else coder.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---- Bottom sheet: every control within thumb reach ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ControlSheet(
    vm: ChatViewModel,
    onOpenContext: () -> Unit,
) {
    val s = vm.settings

    @Suppress("UNUSED_VARIABLE")
    val version = vm.settingsVersion
    val options = vm.modelOptions()
    val priceOf: (ModelRef) -> String = { ref ->
        val p = vm.agent.price(ref.model)
        String.format(Locale.US, "$%.2f / $%.2f 1M", p.input, p.output) + if (vm.agent.supportsVision(ref)) " · görsel" else ""
    }
    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.ui_calisma_ayarlari), style = MaterialTheme.typography.headlineSmall)
        SheetSwitch("Mimar Modu", "Planı güçlü model, kodu ucuz model yazar", s.architectMode) { vm.setArchitectMode(it) }
        SheetSwitch("Akıllı Yönlendirme", "Yerel kural → Decision 1 → ucuz model", s.smartRouting) { vm.setSmartRouting(it) }
        SheetSwitch("Ekonomi (Flex %50)", "Yarı fiyat; yanıtlar dakikalar sürebilir", s.economyMode) { vm.setEconomy(it) }

        HorizontalDivider(color = coder.border)
        if (s.architectMode) {
            ModelSelect("Mimar", vm.agent.architectRef(), coder.architect, options, priceOf) { vm.selectArchitect(it) }
            ModelSelect("Uygulayıcı", vm.agent.editorRef(), coder.editor, options, priceOf) { vm.selectEditor(it) }
        } else {
            ModelSelect("Model", vm.agent.singleRef(), coder.architect, options, priceOf) { vm.selectSingle(it) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { vm.refreshCatalog() }) { Text(stringResource(R.string.ui_model_listesini_guncelle)) }
            vm.catalogStatus?.let { Text(it, style = Mono.tiny, color = coder.muted) }
        }

        Text(stringResource(R.string.ui_orkestrator), style = MaterialTheme.typography.labelLarge, color = coder.muted)
        val modes = com.suarez.coder.orchestrator.OrchestratorMode.entries
        val orch =
            com.suarez.coder.orchestrator.OrchestratorMode
                .of(s.orchestratorMode)
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            modes.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = orch == m,
                    onClick = { vm.setOrchestratorMode(m) },
                    shape = SegmentedButtonDefaults.itemShape(i, modes.size),
                    colors =
                        SegmentedButtonDefaults.colors(
                            activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
                            activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            inactiveContainerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            activeBorderColor = Color.Transparent,
                            inactiveBorderColor = Color.Transparent,
                        ),
                ) { Text(stringResource(R.string.ui_ork) + m.short) }
            }
        }
        Text(
            when (orch) {
                com.suarez.coder.orchestrator.OrchestratorMode.OFF -> {
                    "Normal akış; ek çağrı yok."
                }

                com.suarez.coder.orchestrator.OrchestratorMode.LIGHT_SEQUENTIAL -> {
                    "Mimar'a giden işler alt görevlere bölünür, sırayla ve ayrı commit'lerle yapılır."
                }

                com.suarez.coder.orchestrator.OrchestratorMode.FULL_MULTI_AGENT -> {
                    "Tam mod daha pahalıdır: Planlayıcı + paralel işçiler + İnceleyici ayrı çağrılar yapar."
                }

                com.suarez.coder.orchestrator.OrchestratorMode.CONTRACT_DAG -> {
                    "Kontratlı DAG: kilitli Mimar tek kontrat yazar, kesişmeyen alt görevler paralel yürür, tek commit atılır."
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (orch == com.suarez.coder.orchestrator.OrchestratorMode.FULL_MULTI_AGENT) coder.cost else coder.muted,
        )

        Text(stringResource(R.string.ui_dusunme), style = MaterialTheme.typography.labelLarge, color = coder.muted)
        EffortChips(s.thinkingLevel, vm.workerModel(), onSelect = vm::setThinking)

        HorizontalDivider(color = coder.border)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_baglam_dosyalari), style = MaterialTheme.typography.bodyLarge)
                Text(
                    if (s.contextFiles.isEmpty()) "Seçili dosya yok" else "${s.contextFiles.size} dosya sabitlendi",
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                )
            }
            FilledTonalButton(onClick = onOpenContext) { Text(stringResource(R.string.ui_baglami_duzenle)) }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_onbellek), style = MaterialTheme.typography.bodyLarge)
                Text(vm.agent.cacheStatus, style = Mono.tiny, color = coder.muted, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            FilledTonalButton(onClick = { vm.clearCache() }, enabled = !vm.running) { Text(stringResource(R.string.ui_temizle)) }
        }
    }
}

@Composable
private fun SheetSwitch(
    title: String,
    subtitle: String,
    value: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!value) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TesseraFacetSwitch(
            checked = value,
            onCheckedChange = onChange,
            activeColor = TesseraSpatialPalette.PrimaryBlue,
            contentDescription = title,
        )
    }
}

@Composable
private fun ModelSelect(
    label: String,
    current: ModelRef,
    accent: Color,
    options: List<ModelRef>,
    priceOf: (ModelRef) -> String,
    onPick: (ModelRef) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Surface(
        onClick = { open = true },
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth().pressScale(hapticOnPress = false),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = coder.muted, modifier = Modifier.width(88.dp))
            Text(
                current.model,
                style = Mono.body,
                color = accent,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text("${current.provider.label} ▾", style = MaterialTheme.typography.labelSmall, color = coder.muted)
        }
    }
    if (open) {
        var q by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.uif_modeli, label)) },
            text = {
                Column {
                    if (options.size > 12) {
                        OutlinedTextField(
                            q,
                            { q = it },
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.ui_ara_claude_flash_openrouter)) },
                            textStyle = Mono.small,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.size(8.dp))
                    }
                    val shown =
                        options.filter {
                            q.isBlank() || it.key.contains(q.trim(), ignoreCase = true) ||
                                it.provider.label.contains(q.trim(), true)
                        }
                    LazyColumn(Modifier.heightIn(max = 420.dp)) {
                        items(shown, key = { it.key }) { ref ->
                            val selected = ref.key == current.key
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                    .clickable {
                                        onPick(ref)
                                        open = false
                                    }.padding(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Text(
                                    ref.model,
                                    style = Mono.small,
                                    color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text("${ref.provider.label} · ${priceOf(ref)}", style = Mono.tiny, color = coder.muted)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.ui_kapat)) } },
        )
    }
}

// ---- Message items ----

/** Tells of a crash. Reading or closing it costs nothing; only the repair starts a job. */
@Composable
internal fun CrashRecoveryBanner(
    crash: com.suarez.coder.qa.CrashLoopRecorder.Record,
    onFix: () -> Unit,
    onDismiss: () -> Unit,
) {
    var open by remember(crash.at) { mutableStateOf(false) }
    val since = remember(crash.at) { crashLine(crash) }
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = coder.warn.copy(alpha = 0.10f),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Report, null, tint = coder.warn, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        com.suarez.coder.qa.CrashLoopRecorder.BANNER,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    if (since.isNotBlank()) Text(since, style = MaterialTheme.typography.labelSmall, color = coder.muted)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, "Uyarıyı kapat", tint = coder.muted, modifier = Modifier.size(18.dp))
                }
            }
            Row {
                TextButton(onClick = { open = true }) {
                    Text("Ayrıntı", style = MaterialTheme.typography.labelMedium, color = coder.muted)
                }
                TextButton(onClick = onFix) {
                    Text(com.suarez.coder.qa.CrashLoopRecorder.FIX, style = MaterialTheme.typography.labelMedium, color = coder.warn)
                }
            }
        }
    }
    if (open) CrashDetails(crash, since, onClose = { open = false })
}

@Composable
private fun CrashDetails(
    crash: com.suarez.coder.qa.CrashLoopRecorder.Record,
    since: String,
    onClose: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Çökme ayrıntısı") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (since.isNotBlank()) Text(since, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                Text(crash.trace.take(CRASH_SHOWN_CHARS), style = Mono.tiny)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                clipboard.setText(AnnotatedString("$since\n${crash.trace}"))
                onClose()
            }) { Text("Kopyala") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.ui_kapat)) } },
    )
}

private const val CRASH_SHOWN_CHARS = 6_000

/** When it happened and in which version, so that an old crash is not taken for one of the new version. */
internal fun crashLine(crash: com.suarez.coder.qa.CrashLoopRecorder.Record): String {
    val time = java.text.SimpleDateFormat("d MMMM HH:mm", java.util.Locale.forLanguageTag("tr"))
    return listOf(
        crash.version.takeIf { it.isNotBlank() }?.let { "Sürüm $it" },
        crash.at.takeIf { it > 0 }?.let { time.format(java.util.Date(it)) },
    ).filterNotNull().joinToString(" · ")
}

@Composable
private fun WebhookEventsBanner(
    events: List<String>,
    onFix: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val latest = events.firstOrNull() ?: return
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (LocalIsDark.current) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface,
        border = BorderStroke(0.5.dp, coder.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Notifications, null, tint = coder.accentCyan, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text(
                "Webhook (${events.size}): $latest",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = { onFix(latest) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Text(stringResource(R.string.ui_coz), style = MaterialTheme.typography.labelMedium, color = coder.accentCyan)
            }
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp)) {
                Text(stringResource(R.string.ui_kapat), style = MaterialTheme.typography.labelSmall, color = coder.muted)
            }
        }
    }
}

@Composable
private fun UserBubble(
    text: String,
    images: List<String> = emptyList(),
    onRewind: () -> Unit = {},
    onFork: () -> Unit = {},
) {
    var menu by remember { mutableStateOf(false) }
    var expanded by rememberSaveable(text) { mutableStateOf(false) }
    val isDark = LocalIsDark.current
    val clipboard = LocalClipboardManager.current
    val isLongPaste = text.length > 600
    val sizeKb = text.toByteArray(Charsets.UTF_8).size / 1024.0
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
        if (images.isNotEmpty()) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
                images.forEach { Thumb(it, 72) }
            }
        }
        Box {
            Surface(
                shape = RoundedCornerShape(20.dp, 20.dp, 6.dp, 20.dp),
                color = if (isDark) SapphirePalette.UserBubble else Color(0xFF1684F8),
                modifier =
                    Modifier
                        .padding(start = 42.dp)
                        .semantics(mergeDescendants = true) {
                            onLongClick("Geri sar, buradan yeni sohbet başlat veya kopyala") {
                                menu = true
                                true
                            }
                        }.pointerInput(text) {
                            detectTapGestures(onLongPress = { menu = true })
                        },
            ) {
                if (isLongPaste && !expanded) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(15.dp))
                            .clickable { expanded = true }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Layers,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.9f),
                            modifier = Modifier.size(20.dp),
                        )
                        Column {
                            Text(
                                "pasted_content.txt · ${String.format(Locale.US, "%.1f", sizeKb)} KB",
                                style = MaterialTheme.typography.labelLarge,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                stringResource(R.string.ui_acmak_icin_dokun),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.78f),
                            )
                        }
                    }
                } else {
                    Column {
                        if (isLongPaste) {
                            Row(
                                Modifier.fillMaxWidth().clickable { expanded = false }.padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    Icons.Outlined.Layers,
                                    contentDescription = null,
                                    tint = Color.White.copy(alpha = 0.9f),
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    "pasted_content.txt · ${String.format(Locale.US, "%.1f", sizeKb)} KB",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                        SelectionContainer {
                            Text(
                                text,
                                Modifier
                                    .padding(
                                        horizontal = 16.dp,
                                        vertical = if (isLongPaste) 2.dp else 11.dp,
                                    ).padding(bottom = if (isLongPaste) 12.dp else 0.dp),
                                style = MaterialTheme.typography.bodyLarge,
                                color = if (isDark) SapphirePalette.TextPrimary else Color.White,
                            )
                        }
                    }
                }
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_buraya_geri_sar), style = MaterialTheme.typography.bodyMedium) },
                    leadingIcon = { Icon(Icons.Outlined.History, null) },
                    onClick = {
                        menu = false
                        onRewind()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_buradan_catalla_fork), style = MaterialTheme.typography.bodyMedium) },
                    leadingIcon = { Icon(Icons.Outlined.AccountTree, null) },
                    onClick = {
                        menu = false
                        onFork()
                    },
                )
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.ui_metni_kopyala), style = MaterialTheme.typography.bodyMedium) },
                    leadingIcon = { Icon(Icons.Outlined.ContentCopy, null) },
                    onClick = {
                        menu = false
                        clipboard.setText(AnnotatedString(text))
                    },
                )
            }
        }
    }
}

@Composable
private fun RunningRow(vm: ChatViewModel) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp).testTag("chat_running_row")) {
        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.architect)
        Spacer(Modifier.width(8.dp))
        var now by remember { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(vm.running, vm.runStartedAtMs, vm.lastMeaningfulProgressMs, vm.liveStepCount, vm.liveToolName, vm.status) {
            while (true) {
                now = System.currentTimeMillis()
                kotlinx.coroutines.delay(1_000L)
            }
        }
        val runStart = vm.runStartedAtMs.takeIf { it > 0L } ?: vm.statusSince.takeIf { it > 0L } ?: now
        val clockText = DurationFormatter.formatLiveClock((now - runStart).coerceAtLeast(0L))
        val progressRef = vm.lastMeaningfulProgressMs.takeIf { it > 0L } ?: runStart
        val sinceText = DurationFormatter.formatSinceTr((now - progressRef).coerceAtLeast(0L))
        // A job that tells its steps shows them above this line, so what it does right now is all that is left to say.
        val turn = vm.messages.takeLastWhile { it !is ChatMessage.User }
        val tellsSteps = turn.any { (it as? ChatMessage.Notice)?.step != null }
        val status = vm.status?.trim()?.takeIf { it.isNotBlank() }
        val text =
            when {
                vm.pending != null -> "Onay bekleniyor… · $clockText"
                tellsSteps -> "${runningStepOf(turn)?.let { phaseOf(it) } ?: status ?: "Çalışıyor"} · $clockText"
                vm.liveStepCount == 0 -> "${status ?: "Çalışıyor"} · $clockText"
                else -> "${vm.liveToolName?.takeIf { it.isNotBlank() } ?: status ?: "Çalışıyor"} · Adım ${vm.liveStepCount} · $clockText · Son ilerleme $sinceText"
            }
        Text(
            text,
            style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
            color = coder.muted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun stripLeadingEmoji(s: String): String {
    var i = 0
    while (i < s.length) {
        val cp = s.codePointAt(i)
        val isEmoji =
            cp >= 0x1F000 || cp in 0x2600..0x27BF || cp in 0x2190..0x21FF ||
                cp == 0xFE0F || cp == 0x200D || cp == 0x20E3
        if (isEmoji) i += Character.charCount(cp) else break
    }
    return s.substring(i).trimStart()
}

@Composable
private fun RunErrorBanner(
    error: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = coder.warn.copy(alpha = 0.10f),
        modifier = Modifier.fillMaxWidth().testTag("chat_run_error_banner"),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Report, null, tint = coder.warn, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    stringResource(R.string.ui_calisma_yarida_kaldi),
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.warn,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                    Text(stringResource(R.string.ui_kapat), style = MaterialTheme.typography.labelMedium, color = coder.muted)
                }
            }
            Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
            TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                Text(stringResource(R.string.ui_sikistir_tekrar_dene), style = MaterialTheme.typography.labelMedium, color = coder.warn)
            }
        }
    }
}

@Composable
private fun NoticeItem(
    text: String,
    detail: String?,
    isError: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val clean = remember(text) { stripLeadingEmoji(text) }
    val diff = rememberDiffFiles(detail)
    var showDiff by remember { mutableStateOf(false) }
    if (showDiff && diff != null) DiffViewer(diff) { showDiff = false }
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = if (isError) coder.warn.copy(alpha = 0.08f) else (if (isDark) SapphirePalette.Panel else TesseraSpatialPalette.CardSurface),
        border = BorderStroke(0.5.dp, coder.border),
        modifier =
            Modifier
                .fillMaxWidth()
                .animateContentSize(animationSpec = TesseraMotion.expandSpring)
                .clickable(enabled = detail != null) { open = !open },
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (isError) Icons.Rounded.ErrorOutline else Icons.Outlined.Info,
                    null,
                    tint = if (isError) coder.warn else coder.muted,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    clean + if (detail != null) (if (open) " ▴" else " ▾") else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isError) coder.warn else coder.muted,
                )
            }
            if (diff != null) {
                TextButton(onClick = { showDiff = true }, contentPadding = PaddingValues(0.dp)) {
                    Text(stringResource(R.string.ui_diff_i_goruntule), style = MaterialTheme.typography.labelMedium, color = coder.editor)
                }
            }
            if (open && detail != null) {
                CodeBox(detail.take(30_000))
            }
        }
    }
}

private fun summarize(call: ToolCall): String {
    val a = call.args
    return listOf("path", "query", "url", "method", "title", "branch", "commit_message", "workflow")
        .mapNotNull { k -> a.optString(k).takeIf { a.has(k) && it.isNotBlank() } }
        .joinToString("  ")
        .ifBlank {
            a.optJSONArray("paths")?.let { p -> (0 until p.length()).joinToString(", ") { p.optString(it) } } ?: ""
        }
}

@Composable
private fun ToolRow(
    call: ToolCall,
    result: ChatMessage.ToolResult?,
    isActive: Boolean,
) {
    var open by remember(call.id) { mutableStateOf(false) }
    val diff = remember(call.id) { diffFilesFor(call.name, call.args) }
    var showDiff by remember(call.id) { mutableStateOf(false) }
    if (showDiff && diff != null) DiffViewer(diff) { showDiff = false }
    val failed = result?.isError == true
    val stepIcon =
        when {
            failed -> Icons.Rounded.ErrorOutline
            result != null -> Icons.Rounded.CheckCircleOutline
            isActive -> Icons.Rounded.PlayCircleOutline
            else -> Icons.Rounded.AccountTree
        }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable { if (diff != null) showDiff = true else open = !open },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isActive) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = coder.architect)
            } else {
                Icon(
                    stepIcon,
                    null,
                    tint =
                        when {
                            failed -> coder.warn
                            result != null -> coder.cacheGood
                            else -> coder.muted
                        },
                    modifier = Modifier.size(14.dp),
                )
            }
            Spacer(Modifier.width(8.dp))
            Text(call.name, style = Mono.small, color = coder.editor)
            Spacer(Modifier.width(8.dp))
            Text(
                summarize(call),
                style = Mono.tiny,
                color = coder.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (diff != null) {
                TextButton(onClick = { showDiff = true }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Icon(Icons.Rounded.Difference, null, tint = coder.editor, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_diff_i_goruntule), style = MaterialTheme.typography.labelSmall, color = coder.editor)
                }
            }
        }
        if (diff != null && failed) Text(result!!.content.take(300), style = Mono.tiny, color = coder.warn)
        if (open) {
            Spacer(Modifier.size(4.dp))
            Text(stringResource(R.string.ui_parametreler), style = MaterialTheme.typography.labelSmall, color = coder.muted)
            CodeBox(call.args.toString(2).take(6000))
            if (result != null) {
                Spacer(Modifier.size(4.dp))
                Text(
                    if (result.isError) "Hata" else "Sonuç",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (result.isError) coder.warn else coder.muted,
                )
                CodeBox(result.content.take(8000))
            }
        }
    }
}

@Composable
fun CodeBox(text: String) {
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isDark) SapphirePalette.Interactive else coder.codeBg,
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                text,
                style = Mono.tiny,
                modifier =
                    Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(10.dp),
            )
        }
    }
}

/** Shown once before the first message leaves the device. */
@Composable
private fun DataConsentDialog(
    destinations: List<String>,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDecline,
        title = { Text(stringResource(R.string.ui_verilerin_nereye_gidiyor)) },
        text = {
            Text(
                "Mesajların, ilgili depo kodu ve gereken erişim anahtarları yalnızca senin ayarladığın servislere gönderilir:\n" +
                    destinations.ifEmpty { listOf("(henüz servis ayarlanmadı)") }.joinToString("\n") { "- $it" } +
                    "\n\nTessera kendi sunucusuna veri göndermez. Ayrıntılar PRIVACY.md'de. Bu onayı Ayarlar'dan geri alabilirsin.",
            )
        },
        confirmButton = {
            androidx.compose.material3.TextButton(
                onClick = onAccept,
            ) { Text(stringResource(R.string.ui_kabul_et_ve_gonder)) }
        },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDecline) { Text(stringResource(R.string.ui_vazgec)) } },
    )
}
