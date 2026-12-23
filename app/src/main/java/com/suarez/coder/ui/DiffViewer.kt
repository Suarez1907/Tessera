package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Difference
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.diff.DiffFile
import com.suarez.coder.diff.DiffLine
import com.suarez.coder.diff.DiffLines
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.touchCaustic
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes
import com.suarez.coder.ui.theme.SapphireType

private val DiffEmerald = Color(0xFF10B981)
private val DiffCoral = Color(0xFFFB7185)

private sealed interface DiffListRow {
    data class FileHeader(
        val fileIndex: Int,
        val file: DiffFile,
        val added: Int,
        val removed: Int,
        val expanded: Boolean,
    ) : DiffListRow

    data class HunkHeader(val key: String, val label: String) : DiffListRow

    data class Line(val key: String, val line: DiffLine) : DiffListRow

    data class FileSpacer(val key: String) : DiffListRow
}

/**
 * Stüdyo Diff Motoru: LazyColumn tabanlı, daraltılabilir dosya bloklu,
 * zümrüt (+) ve mercan (-) şeritli, tek dokunuş kopyalamalı fark görüntüleyici.
 */
@Composable
fun DiffViewer(files: List<DiffFile>, onDismiss: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val isDark = LocalIsDark.current
    val added = remember(files) { files.sumOf { f -> f.blocks.sumOf { b -> b.count { it.kind == '+' } } } }
    val removed = remember(files) { files.sumOf { f -> f.blocks.sumOf { b -> b.count { it.kind == '-' } } } }
    val expanded = remember(files) {
        mutableStateMapOf<Int, Boolean>().apply {
            files.indices.forEach { put(it, true) }
        }
    }
    val sharedHScroll = rememberScrollState()

    val rows = remember(files, expanded.toMap()) {
        buildList {
            files.forEachIndexed { idx, file ->
                val fileAdd = file.blocks.sumOf { b -> b.count { it.kind == '+' } }
                val fileDel = file.blocks.sumOf { b -> b.count { it.kind == '-' } }
                val isOpen = expanded[idx] ?: true
                add(DiffListRow.FileHeader(idx, file, fileAdd, fileDel, isOpen))
                if (isOpen) {
                    file.blocks.forEachIndexed { bIdx, block ->
                        if (file.blocks.size > 1) {
                            add(DiffListRow.HunkHeader("hunk-$idx-$bIdx", "@@ blok ${bIdx + 1}"))
                        }
                        block.forEachIndexed { lIdx, diffLine ->
                            add(DiffListRow.Line("line-$idx-$bIdx-$lIdx", diffLine))
                        }
                    }
                    add(DiffListRow.FileSpacer("sp-$idx"))
                }
            }
        }
    }

    val surfaceBg = if (isDark) SapphirePalette.Obsidian else MaterialTheme.colorScheme.background
    val cardBg = if (isDark) SapphirePalette.Panel else MaterialTheme.colorScheme.surface
    val primaryInk = if (isDark) SapphirePalette.TextPrimary else MaterialTheme.colorScheme.onSurface
    val mutedInk = if (isDark) SapphirePalette.TextSecondary else coder.muted

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        SystemBarsEffect()
        Surface(Modifier.fillMaxSize(), color = surfaceBg) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                // Liquid Glass Studio Header
                val headerShape = RoundedCornerShape(bottomStart = SapphireShapes.MediumCorner, bottomEnd = SapphireShapes.MediumCorner)
                Surface(
                    shape = headerShape,
                    color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.85f) else MaterialTheme.colorScheme.surface,
                    border = BorderStroke(0.8.dp, if (isDark) SapphirePalette.SapphireAccent.copy(alpha = 0.22f) else coder.border),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(headerShape)
                        .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.1f) else it },
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 6.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Rounded.Close, "Kapat", tint = primaryInk)
                        }
                        Icon(Icons.Rounded.Difference, contentDescription = null, tint = SapphirePalette.SapphireAccent, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.ui_diff), style = MaterialTheme.typography.titleMedium, color = primaryInk)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    "${files.size} dosya",
                                    style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                    color = mutedInk,
                                )
                                Text(
                                    "+$added",
                                    style = SapphireType.numericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = DiffEmerald,
                                )
                                Text(
                                    "−$removed",
                                    style = SapphireType.numericStyle.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
                                    color = DiffCoral,
                                )
                            }
                        }
                        TextButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                clipboard.setText(AnnotatedString(DiffLines.toText(files)))
                            },
                            modifier = Modifier.touchCaustic(colorA = SapphirePalette.SapphireAccent, colorB = SapphirePalette.SapphireIris),
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = null, tint = SapphirePalette.SapphireAccent, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(5.dp))
                            Text(stringResource(R.string.ui_kopyala), style = Mono.small, color = SapphirePalette.SapphireAccent)
                        }
                    }
                }

                SelectionContainer {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        itemsIndexed(
                            items = rows,
                            key = { _, row ->
                                when (row) {
                                    is DiffListRow.FileHeader -> "hdr-${row.fileIndex}-${row.file.path}"
                                    is DiffListRow.HunkHeader -> row.key
                                    is DiffListRow.Line -> row.key
                                    is DiffListRow.FileSpacer -> row.key
                                }
                            },
                        ) { _, row ->
                            when (row) {
                                is DiffListRow.FileHeader -> {
                                    Surface(
                                        shape = SapphireShapes.ChipShape,
                                        color = cardBg,
                                        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .animateContentSize(animationSpec = TesseraMotion.expandSpring)
                                            .clip(SapphireShapes.ChipShape)
                                            .pressScale(targetScale = 0.985f, hapticOnPress = false)
                                            .clickable {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                expanded[row.fileIndex] = !row.expanded
                                            },
                                    ) {
                                        Row(
                                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Icon(
                                                Icons.Rounded.Code,
                                                contentDescription = null,
                                                tint = SapphirePalette.SapphireAccent,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Text(
                                                row.file.path,
                                                style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                                                color = primaryInk,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f),
                                            )
                                            Text(
                                                "+${row.added} −${row.removed}",
                                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                                color = mutedInk,
                                            )
                                            IconButton(
                                                onClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    clipboard.setText(AnnotatedString(DiffLines.toText(listOf(row.file))))
                                                },
                                                modifier = Modifier.size(26.dp),
                                            ) {
                                                Icon(Icons.Outlined.ContentCopy, contentDescription = "Dosyayı kopyala", tint = mutedInk, modifier = Modifier.size(14.dp))
                                            }
                                            Icon(
                                                if (row.expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                                contentDescription = null,
                                                tint = mutedInk,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }

                                is DiffListRow.HunkHeader -> {
                                    Text(
                                        row.label,
                                        style = Mono.tiny,
                                        color = SapphirePalette.SapphireIris,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    )
                                }

                                is DiffListRow.Line -> {
                                    val l = row.line
                                    val stripColor = when (l.kind) {
                                        '+' -> DiffEmerald
                                        '-' -> DiffCoral
                                        else -> Color.Transparent
                                    }
                                    val bg = when (l.kind) {
                                        '+' -> DiffEmerald.copy(alpha = 0.13f)
                                        '-' -> DiffCoral.copy(alpha = 0.13f)
                                        else -> cardBg.copy(alpha = 0.55f)
                                    }
                                    val fg = when (l.kind) {
                                        '+' -> if (isDark) Color(0xFF6EE7B7) else Color(0xFF047857)
                                        '-' -> if (isDark) Color(0xFFFDA4AF) else Color(0xFFBE123C)
                                        else -> primaryInk
                                    }
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .background(bg)
                                            .horizontalScroll(sharedHScroll),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(Modifier.width(3.dp).height(20.dp).background(stripColor))
                                        Row(Modifier.widthIn(min = 1200.dp).padding(horizontal = 8.dp, vertical = 1.dp)) {
                                            Text(
                                                (l.oldNo?.toString() ?: "").padStart(4),
                                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                                color = mutedInk,
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(
                                                (l.newNo?.toString() ?: "").padStart(4),
                                                style = SapphireType.numericStyle.copy(fontSize = 11.sp),
                                                color = mutedInk,
                                            )
                                            Spacer(Modifier.width(8.dp))
                                            Text("${l.kind} ${l.text}", style = Mono.small, color = fg, softWrap = false)
                                        }
                                    }
                                }

                                is DiffListRow.FileSpacer -> {
                                    HorizontalDivider(color = coder.border.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Diff files for a tool call (`patch_file`, `github_apply_diff`, `replace_lines`, `github_write_files`), or null. */
fun diffFilesFor(toolName: String, args: org.json.JSONObject): List<DiffFile>? = when (toolName) {
    "patch_file" -> {
        val path = args.optString("path").takeIf { it.isNotBlank() } ?: return null
        com.suarez.coder.tools.PatchFileTool.toSearchReplaceMarkdown(path, args)
            ?.let { DiffLines.fromSearchReplace(it) }
            ?.takeIf { it.isNotEmpty() }
    }
    "github_apply_diff" -> args.optString("diff").takeIf { it.isNotBlank() }?.let { DiffLines.fromSearchReplace(it) }?.takeIf { it.isNotEmpty() }
    "replace_lines" -> {
        val path = args.optString("path").takeIf { it.isNotBlank() }
        val start = args.optInt("start_line", -1)
        val end = args.optInt("end_line", start)
        val newText = when {
            args.has("new_lines") -> args.optString("new_lines")
            args.has("new_content") -> args.optString("new_content")
            else -> ""
        }
        if (path != null && start > 0) DiffLines.fromReplaceLines(path, start, end, newText) else null
    }
    "github_write_files" -> args.optJSONArray("files")?.let { arr ->
        DiffLines.fromWrittenFiles((0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { f -> f.optString("path") to (if (f.optBoolean("delete")) null else f.optString("content")) }
        })
    }
    else -> null
}

@Composable
fun rememberDiffFiles(text: String?): List<DiffFile>? = remember(text) {
    when {
        text == null -> null
        text.contains("<<<<<<< SEARCH") -> DiffLines.fromSearchReplace(text)
        text.contains("\n@@ -") || text.startsWith("@@ -") -> DiffLines.fromUnified(listOf(text))
        else -> null
    }?.takeIf { files -> files.any { it.blocks.isNotEmpty() } }
}
