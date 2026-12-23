@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.rounded.CheckCircleOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.agent.DurationFormatter
import com.suarez.coder.cost.Pricing
import com.suarez.coder.diff.DiffLines
import com.suarez.coder.llm.WorkStep
import com.suarez.coder.ui.CodeBox
import com.suarez.coder.ui.DiffViewer
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.MarkdownText
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.shortModel
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTypographyTokens
import java.io.File

/** So many lines show while a job runs. The older ones wait behind a tap. */
private const val VISIBLE_LINES = 7
private const val MAX_OUTPUT = 30_000
private const val MAX_PROBLEMS = 3

/**
 * The work behind an answer. While it goes on, the newest lines show. When it is over, one line is left that says how much
 * it was and opens the rest. [loadSight] finds the file with something the agent saw.
 */
@Composable
internal fun WorkStoryView(
    story: WorkStory,
    running: Boolean,
    stopped: Boolean,
    elapsedMs: Long,
    costUsd: Double,
    loadSight: suspend (String) -> File?,
    modifier: Modifier = Modifier,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    val older = (story.lines.size - VISIBLE_LINES).coerceAtLeast(0)
    Column(modifier.fillMaxWidth().animateContentSize(TesseraMotion.expandSpring).testTag("work_story")) {
        when {
            !running -> StoryHead(headlineOf(story, stopped, elapsedMs, costUsd), open) { open = !open }
            older > 0 -> StoryHead(if (open) "Önceki adımları gizle" else "$older önceki adım", open) { open = !open }
        }
        val shown =
            when {
                open -> story.lines
                running -> story.lines.takeLast(VISIBLE_LINES)
                else -> emptyList()
            }
        shown.forEachIndexed { i, line ->
            val rail = shown.getOrNull(i + 1).let { it != null && it !is StoryLine.Words }
            if (line is StoryLine.Sight) SightLine(line, rail, isNewest = line === story.lastSight, loadSight) else StoryLineView(line, rail)
        }
        if (!running && !open) story.lastSight?.step?.picture?.let { SightPicture(it, loadSight, Modifier.padding(top = 4.dp)) }
    }
}

internal fun headlineOf(
    story: WorkStory,
    stopped: Boolean,
    elapsedMs: Long,
    costUsd: Double,
): String =
    listOfNotNull(
        if (stopped) "${story.steps} adımda durdu" else "${story.steps} adım",
        story.changedFiles.takeIf { it > 0 }?.let { "$it dosya değişti" },
        elapsedMs.takeIf { it >= 1_000 }?.let { DurationFormatter.formatDurationTr(it) },
        costUsd.takeIf { it > 0 }?.let { Pricing.formatUsd(it) },
    ).joinToString(" · ")

@Composable
private fun StoryHead(
    text: String,
    open: Boolean,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(end = 6.dp, top = 6.dp, bottom = 6.dp)
            .testTag("work_story_head"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(text, style = stepStyle().copy(fontFeatureSettings = "tnum"), color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(
            if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            contentDescription = if (open) "Adımları gizle" else "Adımları göster",
            tint = coder.muted,
            modifier = Modifier.size(18.dp),
        )
    }
}

@Composable
private fun StoryLineView(
    line: StoryLine,
    rail: Boolean,
) {
    when (line) {
        is StoryLine.Words -> MarkdownText(line.text, Modifier.padding(vertical = 8.dp))
        is StoryLine.Look -> LookLine(line, rail)
        is StoryLine.Web -> WebLine(line, rail)
        is StoryLine.Sight -> Unit
        is StoryLine.Edit -> EditLine(line, rail)
        is StoryLine.Command -> CommandLine(line, rail)
        is StoryLine.Picture -> PictureLine(line, rail)
        is StoryLine.Check -> CheckLine(line, rail)
        is StoryLine.Gap -> StepRow(Icons.Outlined.Info, coder.cacheMid, plain("Bitirmeden önce eksik bulundu"), rail) { Remark(line.text) }
        is StoryLine.Note -> {
            var open by remember { mutableStateOf(false) }
            StepRow(Icons.Outlined.Info, coder.muted, plain(line.text), rail, onClick = line.detail?.let { { open = !open } }) {
                if (open) CodeBox(line.detail.orEmpty().take(MAX_OUTPUT))
            }
        }
    }
}

@Composable
private fun LookLine(
    line: StoryLine.Look,
    rail: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val icon = if (line.files.isEmpty()) Icons.Outlined.Search else Icons.Outlined.Description
    StepRow(icon, stepTint(line.isRunning), plain(lookTitle(line)), rail, onClick = { open = !open }) {
        if (open) Remark((line.files + line.searches.map { "Arama: $it" }).joinToString("\n"), mono = true, maxLines = 40)
    }
}

internal fun lookTitle(line: StoryLine.Look): String {
    val file = line.files.singleOrNull()?.substringAfterLast('/')
    val done = !line.isRunning
    return when {
        file != null && line.searches.isEmpty() -> "$file ${if (done) "okundu" else "okunuyor"}"
        line.files.isEmpty() && line.searches.size == 1 -> "“${line.searches.single()}” ${if (done) "arandı" else "aranıyor"}"
        else -> listOfNotNull(line.files.size.takeIf { it > 0 }?.let { "$it dosya okundu" }, line.searches.size.takeIf { it > 0 }?.let { "$it arama" }).joinToString(" · ")
    }
}

@Composable
private fun WebLine(
    line: StoryLine.Web,
    rail: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val browser = LocalUriHandler.current
    StepRow(Icons.Outlined.Language, stepTint(line.isRunning), plain(webTitle(line)), rail, onClick = { open = !open }) {
        if (open) {
            line.searches.forEach { Remark("Arama: $it") }
            line.pages.forEach { page ->
                if (page in line.closed) {
                    Remark("$page (açılamadı)", mono = true, maxLines = 2)
                } else {
                    val link = Modifier.clickable { runCatching { browser.openUri(page) } }.padding(vertical = 3.dp)
                    Text(page, style = Mono.tiny, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = link)
                }
            }
        }
    }
}

internal fun webTitle(line: StoryLine.Web): String {
    val done = !line.isRunning
    val site = line.pages.singleOrNull()?.substringAfter("://")?.substringBefore('/')?.removePrefix("www.")
    return when {
        line.pages.isEmpty() && line.searches.size == 1 -> "“${line.searches.single()}” internette ${if (done) "arandı" else "aranıyor"}"
        line.searches.isEmpty() && site != null -> if (line.closed.isEmpty()) "$site ${if (done) "okundu" else "okunuyor"}" else "$site açılamadı"
        else ->
            "İnternete bakıldı · " +
                listOfNotNull(line.searches.size.takeIf { it > 0 }?.let { "$it arama" }, line.pages.size.takeIf { it > 0 }?.let { "$it sayfa" }).joinToString(" · ")
    }
}

@Composable
private fun SightLine(
    line: StoryLine.Sight,
    rail: Boolean,
    isNewest: Boolean,
    loadSight: suspend (String) -> File?,
) {
    var open by remember { mutableStateOf(false) }
    val failed = line.step.state == WorkStep.State.FAILED
    val isPage = line.step.tool == WorkStep.VIEW_PAGE
    val title =
        when {
            failed -> "${line.name} açılamadı"
            line.step.state == WorkStep.State.RUNNING -> "${line.name} sayfasına bakılıyor"
            isPage -> "${line.name} sayfasına bakıldı"
            else -> "${line.name} görseline bakıldı"
        }
    StepRow(
        icon = Icons.Outlined.Visibility,
        tint = if (failed) coder.warn else stepTint(line.step.state == WorkStep.State.RUNNING),
        title = plain(title),
        rail = rail,
        onClick = line.report?.takeIf { isPage }?.let { { open = !open } },
        end = { if (line.width.isNotEmpty()) Quiet(line.width) },
    ) {
        line.problems.take(MAX_PROBLEMS).forEach { Remark(it, color = coder.warn, maxLines = 2) }
        if (open) CodeBox(line.report.orEmpty().take(MAX_OUTPUT))
        // What it saw before is small, so that the newest state stands out.
        val height = if (isNewest) SIGHT_HEIGHT else SIGHT_HEIGHT / 2
        line.step.picture?.let { SightPicture(it, loadSight, Modifier.padding(top = 2.dp, bottom = 4.dp), height) }
    }
}

@Composable
private fun EditLine(
    line: StoryLine.Edit,
    rail: Boolean,
) {
    var showDiff by remember { mutableStateOf(false) }
    var showError by remember { mutableStateOf(false) }
    if (showDiff) DiffViewer(remember(line.diffs) { DiffLines.fromUnified(line.diffs) }) { showDiff = false }
    val failed = line.state == WorkStep.State.FAILED
    StepRow(
        icon = Icons.Outlined.Edit,
        tint = if (failed) coder.warn else stepTint(line.state == WorkStep.State.RUNNING),
        title = pathTitle(line.path),
        rail = rail,
        onClick =
            when {
                line.diffs.isNotEmpty() -> ({ showDiff = true })
                line.error != null -> ({ showError = !showError })
                else -> null
            },
        end = { LineCounts(line.added, line.removed) },
    ) {
        if (failed) Remark("Düzenleme uygulanamadı", color = coder.warn)
        if (showError) CodeBox(line.error.orEmpty().take(MAX_OUTPUT))
    }
}

@Composable
private fun CommandLine(
    line: StoryLine.Command,
    rail: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val step = line.step
    val failed = step.state == WorkStep.State.FAILED
    StepRow(
        icon = if (step.tool == WorkStep.COLAB) Icons.Outlined.Cloud else Icons.Outlined.Terminal,
        tint = if (failed) coder.warn else stepTint(step.state == WorkStep.State.RUNNING),
        title = AnnotatedString(step.target.ifBlank { step.tool }.lineSequence().first()),
        titleStyle = Mono.small,
        rail = rail,
        onClick = line.output?.let { { open = !open } },
        end = { if (step.durationMs >= 1_000) Quiet(DurationFormatter.formatDurationTr(step.durationMs)) },
    ) {
        val verdict = line.verdict ?: if (failed) step.exitCode?.let { "Çıkış kodu $it" } ?: "Başarısız" else null
        verdict?.let { Remark(it, color = if (failed) coder.warn else goodColor()) }
        if (open) CodeBox(line.output.orEmpty().take(MAX_OUTPUT))
    }
}

@Composable
private fun PictureLine(
    line: StoryLine.Picture,
    rail: Boolean,
) {
    var open by remember { mutableStateOf(false) }
    val failed = line.step.state == WorkStep.State.FAILED
    StepRow(
        icon = Icons.Outlined.Image,
        tint = if (failed) coder.warn else coder.muted,
        title = plain(if (failed) "Görsel okunamadı" else "Görsel okundu"),
        rail = rail,
        onClick = { open = !open },
        end = { if (line.step.target.isNotEmpty()) Quiet(shortModel(line.step.target)) },
    ) { if (failed || open) Remark(line.words, color = if (failed) coder.warn else coder.muted, maxLines = 200) }
}

@Composable
private fun CheckLine(
    line: StoryLine.Check,
    rail: Boolean,
) {
    val passed = line.step.state == WorkStep.State.DONE
    StepRow(
        icon = if (passed) Icons.Rounded.CheckCircleOutline else Icons.Rounded.ErrorOutline,
        tint = if (passed) goodColor() else coder.warn,
        title = plain(if (passed) "Bitirmeden önce denetlendi" else "Denetim geçmedi" + line.note?.let { ": $it" }.orEmpty()),
        rail = rail,
    ) { Remark(line.step.target, mono = true, maxLines = 2) }
}

// ---- pieces ----------------------------------------------------------------------------------------------------------

/** An icon on a thin rail, a title, what stands at its end, and what belongs below it. */
@Composable
private fun StepRow(
    icon: ImageVector,
    tint: Color,
    title: AnnotatedString,
    rail: Boolean,
    onClick: (() -> Unit)? = null,
    titleStyle: TextStyle = stepStyle(),
    end: @Composable RowScope.() -> Unit = {},
    below: @Composable ColumnScope.() -> Unit = {},
) {
    val railColor = coder.border
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind { if (rail) drawLine(railColor, Offset(8.dp.toPx(), 27.dp.toPx()), Offset(8.dp.toPx(), size.height + 4.dp.toPx()), 1.dp.toPx()) }
            .let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(vertical = 6.dp),
    ) {
        Box(Modifier.width(26.dp).padding(top = 2.dp)) { Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp)) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    title,
                    style = titleStyle,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.86f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                end()
            }
            below()
        }
    }
}

@Composable
private fun Remark(
    text: String,
    color: Color = coder.muted,
    mono: Boolean = false,
    maxLines: Int = 6,
) {
    Text(
        text,
        style = if (mono) Mono.tiny else MaterialTheme.typography.bodySmall,
        color = color,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun Quiet(text: String) = Text(text, style = TesseraTypographyTokens.NumericSmall, color = coder.muted, maxLines = 1)

/** `+12 −3`, in the colors of a diff. */
@Composable
internal fun LineCounts(
    added: Int,
    removed: Int,
) {
    if (added == 0 && removed == 0) return
    Text(
        buildAnnotatedString {
            if (added > 0) withStyle(SpanStyle(color = goodColor())) { append("+$added") }
            if (added > 0 && removed > 0) append(" ")
            if (removed > 0) withStyle(SpanStyle(color = coder.warn)) { append("−$removed") }
        },
        style = TesseraTypographyTokens.NumericSmall,
        maxLines = 1,
    )
}

/** The name first, because the end of a long path is what tells files apart. */
@Composable
internal fun pathTitle(path: String): AnnotatedString =
    buildAnnotatedString {
        withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(path.substringAfterLast('/')) }
        path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.let { withStyle(SpanStyle(color = coder.muted)) { append("  $it") } }
    }

private fun plain(text: String) = AnnotatedString(text)

@Composable
@ReadOnlyComposable
private fun stepStyle(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.5.sp, lineHeight = 20.sp)

@Composable
private fun stepTint(running: Boolean): Color = if (running) MaterialTheme.colorScheme.primary else coder.muted

@Composable
internal fun goodColor(): Color = if (LocalIsDark.current) SapphirePalette.EmeraldLive else TesseraSpatialPalette.SuccessEmerald
