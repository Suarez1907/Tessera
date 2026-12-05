package com.suarez.coder.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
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
import com.suarez.coder.evolution.EvolutionAutoTriageJudge
import com.suarez.coder.evolution.EvolutionProposalStore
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

/** Ham `[sched:…]` öneklerini ve `**markdown**` vurgularını temizleyip okunabilir başlık üretir. */
internal fun cleanBotText(raw: String): String {
    var t = raw.trim()
    t = t.replace(Regex("\\[sched:[^\\]]*\\]", RegexOption.IGNORE_CASE), " ")
    t = t.replace(Regex("^\\[[^\\]]{1,80}\\]\\s*"), "")
    t = t.replace("**", "").replace("__", "")
    t = t.replace(Regex("^#{1,6}\\s*"), "")
    t = t.replace(Regex("\\s+"), " ").trim()
    return t.ifBlank { raw.replace("**", "").trim() }
}

/** Liste kartı için URL'siz, markdown'suz, düz cümle özeti. Tam metin makale okuyucuda kalır. */
internal fun researchArticlePreview(summary: String, findingsMarkdown: String): String {
    val source = summary.trim().ifBlank { findingsMarkdown }
    var t = source
    t = t.replace(Regex("\\[[^\\]]+\\]\\((https?://[^)]+)\\)"), " ")
    t = t.replace(Regex("https?://\\S+"), " ")
    t = t.replace(Regex("\\[sched:[^\\]]*\\]", RegexOption.IGNORE_CASE), " ")
    t = t.replace(Regex("^#{1,6}\\s*", RegexOption.MULTILINE), "")
    t = t.replace("**", "").replace("__", "").replace("`", "")
    t = t.replace(Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE), "")
    t = t.replace(Regex("\\s+"), " ").trim()
    return t.ifBlank { "Özet henüz yok. Tam raporu açarak okuyabilirsiniz." }
}

@Composable
fun ProactiveBriefingCard(
    briefing: ProactiveBriefingEngine.BriefingCard,
    onTestNotification: () -> Unit,
    onApproveEvolutionCandidate: (String) -> Unit = {},
    onRejectEvolutionCandidate: (String) -> Unit = {},
    activeProposals: List<EvolutionProposalStore.UnifiedEvolutionProposal> = emptyList(),
    showInlineEvolutionCards: Boolean = true,
) {
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var inspectingProposal by remember { mutableStateOf<EvolutionProposalStore.UnifiedEvolutionProposal?>(null) }

    val inlineProposals = remember(activeProposals, briefing.evolutionCards, showInlineEvolutionCards) {
        if (!showInlineEvolutionCards) emptyList()
        else if (activeProposals.isNotEmpty()) activeProposals
        else briefing.evolutionCards.map { card ->
            EvolutionProposalStore.UnifiedEvolutionProposal(
                proposalId = card.proposalId.ifBlank { card.candidateId },
                rawCandidateId = card.candidateId,
                source = when {
                    card.proposalId.startsWith("alpha:") -> EvolutionProposalStore.ProposalSource.ALPHA_EVOLVE
                    card.proposalId.startsWith("v3:") -> EvolutionProposalStore.ProposalSource.V3_META_EVOLUTION
                    card.proposalId.startsWith("v2:") -> EvolutionProposalStore.ProposalSource.V2_MAP_ELITES
                    else -> EvolutionProposalStore.ProposalSource.V1_TRAJECTORY_GUIDED
                },
                indexNumber = card.indexNumber,
                title = card.title,
                branchName = card.branchName,
                summaryLine = card.summaryLine,
                diffSummary = card.diffSummary,
                selectionVsHeldOutSummary = card.selectionVsHeldOutSummary,
                prNumber = card.prNumber,
                prUrl = card.prUrl,
                allowAutoMerge = false,
            )
        }
    }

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
                    "• ${cleanBotText(line)}",
                    style = Mono.micro,
                    color = Color.White.copy(alpha = 0.80f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (inlineProposals.isNotEmpty()) {
                HorizontalDivider(color = Color.White.copy(alpha = 0.14f))
                inlineProposals.forEach { evo ->
                    EvolutionProposalCard(
                        proposal = evo,
                        darkSapphireSurface = true,
                        onInspectDiff = { inspectingProposal = evo },
                        onApprovePr = { onApproveEvolutionCandidate(evo.proposalId) },
                        onReject = { onRejectEvolutionCandidate(evo.proposalId) },
                    )
                }
            }
        }
    }
    inspectingProposal?.let { card ->
        EvolutionDiffInspectDialog(
            proposal = card,
            onOpenUrl = { url -> uriHandler.openUri(url) },
            onDismiss = { inspectingProposal = null },
        )
    }
}

@Composable
private fun JudgeVerdictBanner(
    proposal: EvolutionProposalStore.UnifiedEvolutionProposal,
    darkSapphireSurface: Boolean,
    dim: Color,
) {
    val judge = proposal.judgeRecommendation
    val isApprove = judge?.verdict == "ONAYLA"
    val verdictLabel = when {
        judge == null -> "Hakem bekleniyor"
        isApprove -> "Onayla"
        else -> "Reddet"
    }
    val accent = when {
        judge == null -> TesseraSpatialPalette.AccentAzure
        isApprove -> TesseraSpatialPalette.SuccessEmerald
        else -> Color(0xFFE11D48)
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = accent.copy(alpha = if (darkSapphireSurface) 0.22f else 0.12f),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.7f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(shape = RoundedCornerShape(10.dp), color = accent) {
                Text(
                    verdictLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Katman 2 Hakem",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (darkSapphireSurface) Color.White.copy(alpha = 0.84f) else dim,
                    maxLines = 1,
                    softWrap = false,
                )
                Text(
                    judge?.formattedHeader() ?: "Karar henüz yazılmadı",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = if (darkSapphireSurface) Color.White else accent,
                )
            }
        }
    }
}

private fun prettyReportDate(iso: String): String {
    val parsed = runCatching { java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).parse(iso) }.getOrNull()
        ?: return iso
    return java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale("tr")).format(parsed)
}

@Composable
private fun ConfidenceBadge(confidence: String) {
    val key = confidence.trim().uppercase(java.util.Locale("tr"))
    val (label, accent) = when {
        key.startsWith("YÜKSEK") || key.startsWith("YUKSEK") || key == "HIGH" -> "Yüksek güven" to TesseraSpatialPalette.SuccessEmerald
        key.startsWith("DÜŞÜK") || key.startsWith("DUSUK") || key == "LOW" -> "Düşük güven" to TesseraSpatialPalette.AlertCoral
        else -> "Orta güven" to TesseraSpatialPalette.WarningAmber
    }
    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.14f)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun EvolutionProposalCard(
    proposal: EvolutionProposalStore.UnifiedEvolutionProposal,
    darkSapphireSurface: Boolean = false,
    onInspectDiff: () -> Unit,
    onApprovePr: () -> Unit,
    onReject: () -> Unit,
) {
    val isDark = LocalIsDark.current || darkSapphireSurface
    val ink = if (darkSapphireSurface) Color.White else MaterialTheme.colorScheme.onSurface
    val dim = if (darkSapphireSurface) Color.White.copy(alpha = 0.74f) else MaterialTheme.colorScheme.onSurfaceVariant
    val accentBlue = if (darkSapphireSurface) Color(0xFF93C5FD) else TesseraSpatialPalette.PrimaryBlue
    val isOpening = proposal.prStatus == EvolutionProposalStore.PrSubmissionStatus.OPENING
    val isError = proposal.prStatus == EvolutionProposalStore.PrSubmissionStatus.ERROR

    val cardContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .padding(if (darkSapphireSurface) 12.dp else 16.dp)
                .animateContentSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (darkSapphireSurface) Color.White.copy(alpha = 0.14f) else TesseraTone.BOTS.containerColor(isDark),
                ) {
                    Text(
                        proposal.source.badge,
                        style = Mono.micro,
                        color = if (darkSapphireSurface) Color.White else TesseraSpatialPalette.BotsFg,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
            }

            Text(
                cleanBotText(proposal.summaryLine),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = ink,
            )

            JudgeVerdictBanner(proposal = proposal, darkSapphireSurface = darkSapphireSurface, dim = dim)

            if (proposal.selectionVsHeldOutSummary.isNotBlank()) {
                Text(
                    proposal.selectionVsHeldOutSummary,
                    style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                    color = accentBlue,
                )
            }

            Text(
                "${proposal.title} (${proposal.branchName}) · Taslak PR (autoMerge=false)",
                style = Mono.tiny,
                color = dim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            proposal.judgeRecommendation?.let { judge ->
                Text(
                    "Gerekçe",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (darkSapphireSurface) Color.White else ink,
                )
                Text(
                    judge.reasonTr,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (darkSapphireSurface) Color.White.copy(alpha = 0.92f) else ink,
                    lineHeight = 22.sp,
                )
            }

            if (isOpening) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = accentBlue.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, accentBlue.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = accentBlue,
                        )
                        Text(
                            "GitHub'da taslak PR açılıyor...",
                            style = Mono.tiny,
                            fontWeight = FontWeight.SemiBold,
                            color = ink,
                        )
                    }
                }
            }

            if (isError) {
                val errCoral = Color(0xFFFB7185)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = errCoral.copy(alpha = 0.14f),
                    border = BorderStroke(0.8.dp, errCoral.copy(alpha = 0.55f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = errCoral,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            proposal.prErrorMessage?.ifBlank { "Taslak PR açılamadı." } ?: "Taslak PR açılamadı.",
                            style = Mono.micro,
                            color = if (darkSapphireSurface) Color(0xFFFDA4AF) else Color(0xFFBE123C),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onInspectDiff,
                    enabled = !isOpening,
                    border = BorderStroke(
                        0.7.dp,
                        if (darkSapphireSurface) Color.White.copy(alpha = 0.35f) else coder.border,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        "Diff İncele",
                        style = Mono.tiny,
                        color = if (darkSapphireSurface) Color.White else ink,
                    )
                }
                Button(
                    onClick = onApprovePr,
                    enabled = !isOpening,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isError) Color(0xFFDC2626) else TesseraSpatialPalette.PrimaryBlue,
                        contentColor = Color.White,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(if (isError) "Tekrar Dene" else "PR Onayla", style = Mono.tiny)
                }
                OutlinedButton(
                    onClick = onReject,
                    enabled = !isOpening,
                    border = BorderStroke(
                        0.7.dp,
                        if (darkSapphireSurface) Color.White.copy(alpha = 0.35f) else coder.border,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        "Reddet",
                        style = Mono.tiny,
                        color = if (darkSapphireSurface) Color.White else ink,
                    )
                }
            }
        }
    }

    if (darkSapphireSurface) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.White.copy(alpha = 0.09f),
            border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.16f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            cardContent()
        }
    } else {
        TesseraSurfaceCard {
            cardContent()
        }
    }
}

@Composable
fun OpenedEvolutionPrCard(
    pr: EvolutionProposalStore.OpenedEvolutionPr,
    onOpenUrl: (String) -> Unit,
) {
    val isDark = LocalIsDark.current
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    TesseraSurfaceCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = TesseraSpatialPalette.SuccessEmerald,
                    modifier = Modifier.size(18.dp),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Taslak PR #${pr.prNumber} · ${pr.title}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "${pr.source.badge} · ${pr.headBranch} → ${pr.baseBranch} · allowAutoMerge=false",
                        style = Mono.micro,
                        color = dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (pr.touchedFiles.isNotEmpty()) {
                Text(
                    "Dosyalar: ${pr.touchedFiles.joinToString(", ")}",
                    style = Mono.micro,
                    color = dim,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Surface(
                onClick = { onOpenUrl(pr.prUrl) },
                shape = RoundedCornerShape(10.dp),
                color = TesseraTone.CHAT.containerColor(isDark),
                border = BorderStroke(0.7.dp, TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        Icons.AutoMirrored.Outlined.OpenInNew,
                        contentDescription = null,
                        tint = TesseraSpatialPalette.PrimaryBlue,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        "GitHub'da Aç (#${pr.prNumber}) · ${pr.headBranch}",
                        style = Mono.tiny,
                        fontWeight = FontWeight.SemiBold,
                        color = TesseraSpatialPalette.PrimaryBlue,
                    )
                }
            }
        }
    }
}

@Composable
fun AutoRejectedProposalsSection(
    items: List<EvolutionAutoTriageJudge.AutoRejectedProposal>,
) {
    var expanded by remember { mutableStateOf(false) }
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    TesseraSurfaceCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .animateContentSize()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "Otomatik Elenenler (${items.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ink,
                    )
                    Text(
                        "Katman 1 deterministik filtre (\$0) · Ana listeyi temiz tutar",
                        style = Mono.micro,
                        color = dim,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Daralt" else "Genişlet",
                    tint = dim,
                )
            }

            if (expanded) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                items.forEach { entry ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.40f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    entry.proposal.source.badge,
                                    style = Mono.micro,
                                    color = TesseraSpatialPalette.BotsFg,
                                )
                                Text("·", style = Mono.micro, color = dim)
                                Text(
                                    entry.rule.label,
                                    style = Mono.micro,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFD97706),
                                )
                            }
                            Text(
                                entry.proposal.title,
                                style = Mono.tiny,
                                fontWeight = FontWeight.SemiBold,
                                color = ink,
                            )
                            Text(
                                entry.reasonTr,
                                style = Mono.micro,
                                color = dim,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun EvolutionDiffInspectDialog(
    proposal: EvolutionProposalStore.UnifiedEvolutionProposal,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Evrim Adayı #${proposal.indexNumber} · ${proposal.source.badge}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(proposal.summaryLine, style = Mono.small, fontWeight = FontWeight.SemiBold)
                if (proposal.selectionVsHeldOutSummary.isNotBlank()) {
                    Text(proposal.selectionVsHeldOutSummary, style = Mono.tiny, color = TesseraSpatialPalette.PrimaryBlue)
                }
                Text("Dal: ${proposal.branchName}", style = Mono.tiny, color = coder.muted)
                Text(proposal.diffSummary, style = Mono.tiny)
                proposal.judgeRecommendation?.let { judge ->
                    Text(
                        "${judge.formattedHeader()} — ${judge.reasonTr}",
                        style = Mono.tiny,
                        color = if (judge.verdict == "ONAYLA") TesseraSpatialPalette.SuccessEmerald else Color(0xFFFB7185),
                    )
                }
                Text(
                    "Güvenlik: allowAutoMerge = ${proposal.allowAutoMerge} (insan onayı zorunlu)",
                    style = Mono.micro,
                    color = coder.muted,
                )
            }
        },
        confirmButton = {
            if (!proposal.prUrl.isNullOrBlank()) {
                TextButton(onClick = { onOpenUrl(proposal.prUrl) }) { Text("GitHub'da Aç") }
            } else {
                TextButton(onClick = onDismiss) { Text("Tamam") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Kapat") }
        },
    )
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
                                    Text(cleanBotText(job.title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(4.dp))
                                    Surface(shape = RoundedCornerShape(50), color = SapphirePalette.SapphireAccent.copy(alpha = 0.12f)) {
                                        Text(
                                            String.format(java.util.Locale.US, "Saat %02d:%02d · Her %dsa", job.hourOfDay, job.minute, job.intervalHours),
                                            style = Mono.micro,
                                            color = SapphirePalette.SapphireAccent,
                                            maxLines = 1,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        )
                                    }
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
                            Text(cleanBotText(job.prompt), style = MaterialTheme.typography.bodySmall, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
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
                        val statusLabel = when (task.status) {
                            com.suarez.coder.bots.BoardTaskStatus.OPEN -> "Açık"
                            com.suarez.coder.bots.BoardTaskStatus.CLAIMED -> "Alındı"
                            com.suarez.coder.bots.BoardTaskStatus.IN_PROGRESS -> "Çalışıyor"
                            com.suarez.coder.bots.BoardTaskStatus.DONE -> "Bitti"
                            com.suarez.coder.bots.BoardTaskStatus.BLOCKED -> "Blokeli"
                        }
                        val statusColor = when (task.status) {
                            com.suarez.coder.bots.BoardTaskStatus.DONE -> TesseraSpatialPalette.SuccessEmerald
                            com.suarez.coder.bots.BoardTaskStatus.BLOCKED -> Color(0xFFFB7185)
                            com.suarez.coder.bots.BoardTaskStatus.IN_PROGRESS, com.suarez.coder.bots.BoardTaskStatus.CLAIMED -> SapphirePalette.SapphireAccent
                            else -> dim
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Surface(shape = RoundedCornerShape(50), color = statusColor.copy(alpha = 0.14f)) {
                                Text(statusLabel, style = Mono.micro, color = statusColor, maxLines = 1, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                            }
                            Text(
                                "$ownerName · ${cleanBotText(task.title)}",
                                style = MaterialTheme.typography.bodySmall, color = ink,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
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
                        label = {
                            Text(
                                "${bot.handle} (${bot.name})",
                                style = Mono.tiny,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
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
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant
    var syncStatus by remember { mutableStateOf("") }
    var indexCount by remember { mutableStateOf(0) }
    var readingReport by remember { mutableStateOf<ResearchReport?>(null) }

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

        val validReports = remember(reports) {
            reports.filterNot { r ->
                r.findingsMarkdown.startsWith("Zamanlı görev çalıştırıldı") ||
                    r.summary.contains("Aynı olay zaten kuyrukta")
            }
        }
        if (validReports.isEmpty()) {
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
            validReports.forEach { report ->
                // Temiz 3 satırlık özet kartı: ham markdown / URL listesi yok; tam makale okuyucuda açılır.
                TesseraSurfaceCard(
                    modifier = Modifier.clickable { readingReport = report },
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    cleanBotText(report.title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ink,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(prettyReportDate(report.dateIso), style = MaterialTheme.typography.labelMedium, color = dim, maxLines = 1, softWrap = false)
                                    ConfidenceBadge(report.confidence)
                                }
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
                        Text(
                            researchArticlePreview(report.summary, report.findingsMarkdown),
                            style = MaterialTheme.typography.bodyMedium,
                            color = ink,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 20.sp,
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Surface(shape = RoundedCornerShape(50), color = TesseraSpatialPalette.SuccessEmerald.copy(alpha = 0.12f)) {
                                Text(
                                    "${report.sourceUrls.size} kaynak",
                                    style = Mono.micro,
                                    color = TesseraSpatialPalette.SuccessEmerald,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                            FilledTonalButton(
                                onClick = { readingReport = report },
                                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Text("Raporu Oku", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
    readingReport?.let { report ->
        ResearchArticleReader(report = report, onDismiss = { readingReport = null })
    }
}

/** Tam ekran Markdown render'lı makale okuyucu + altta kompakt tıklanabilir kaynak çipleri. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ResearchArticleReader(report: ResearchReport, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        SystemBarsEffect()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 6.dp, top = 8.dp, end = 14.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = "Kapat") }
                    Spacer(Modifier.width(4.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            cleanBotText(report.title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(prettyReportDate(report.dateIso), style = Mono.tiny, color = dim, maxLines = 1, softWrap = false)
                            ConfidenceBadge(report.confidence)
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    MarkdownText(
                        report.findingsMarkdown.ifBlank { report.summary },
                        prose = true,
                    )
                    if (report.sourceUrls.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Text(
                            "Kaynaklar (${report.sourceUrls.size})",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = ink,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            report.sourceUrls.forEachIndexed { i, url ->
                                val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()
                                    ?.removePrefix("www.")?.ifBlank { null } ?: "kaynak"
                                Surface(
                                    onClick = { runCatching { uriHandler.openUri(url) } },
                                    shape = RoundedCornerShape(50),
                                    color = SapphirePalette.SapphireAccent.copy(alpha = 0.10f),
                                    border = BorderStroke(0.7.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.35f)),
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            Icons.AutoMirrored.Outlined.OpenInNew,
                                            contentDescription = null,
                                            tint = SapphirePalette.SapphireAccent,
                                            modifier = Modifier.size(12.dp),
                                        )
                                        Text("${i + 1} · $host", style = Mono.tiny, color = SapphirePalette.SapphireAccent, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}
