package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraFonts

internal sealed class Block {
    data class Text(val text: String) : Block()

    /** List items of one level, each on its own line with its marker. */
    data class Items(val level: Int, val text: String) : Block()

    data class Table(val head: List<String>, val rows: List<List<String>>) : Block()

    data class Code(val lang: String, val code: String) : Block()

    data object Rule : Block()
}

private val HEADING = Regex("^#{1,6}\\s+")
private val BULLETS = Regex("^(\\s*)(?:[-*•]\\s+)+")
private val LIST_ITEM = Regex("^(\\s*)(?:[-*•]|\\d{1,3}[.)])\\s+\\S")
private val LIST_MARKER = Regex("^(?:[-*•]|\\d{1,3}[.)])")
private val RULE = Regex("^ {0,3}(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val TABLE_LINE = Regex("^\\s*\\|?\\s*:?-+:?\\s*(?:\\|\\s*:?-+:?\\s*)*\\|?\\s*$")
private val BARE_URL = Regex("https?://[^\\s<>()\\[\\]`\"']+")
private val WEB_LINK = Regex("^(?:https?://|mailto:)\\S+$", RegexOption.IGNORE_CASE)

internal fun splitBlocks(md: String): List<Block> {
    val out = ArrayList<Block>()
    val lines = md.split("\n")
    val text = ArrayList<String>()

    fun closeText() {
        if (text.any { it.isNotBlank() }) out += Block.Text(text.joinToString("\n").trim('\n'))
        text.clear()
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val item = LIST_ITEM.find(line)
        when {
            line.trimStart().startsWith("```") -> {
                closeText()
                val code = ArrayList<String>()
                i++
                while (i < lines.size && !lines[i].trimStart().startsWith("```")) code += lines[i++]
                out += Block.Code(line.trimStart().removePrefix("```").trim(), code.joinToString("\n").trimEnd('\n'))
            }
            '|' in line && i + 1 < lines.size && '|' in lines[i + 1] && TABLE_LINE.matches(lines[i + 1]) -> {
                closeText()
                val head = cellsOf(line)
                val rows = ArrayList<List<String>>()
                i += 2
                while (i < lines.size && '|' in lines[i]) rows += cellsOf(lines[i++]).let { row -> List(head.size) { row.getOrElse(it) { "" } } }
                out += Block.Table(head, rows)
                i--
            }
            RULE.matches(line) -> {
                closeText()
                out += Block.Rule
            }
            item != null -> {
                closeText()
                val level = item.groupValues[1].replace("\t", "  ").length / 2
                var words = line.trim()
                // A list item goes on in the lines below it that are indented and are no item themselves.
                while (i + 1 < lines.size && lines[i + 1].startsWith("  ") && lines[i + 1].isNotBlank() && isPlain(lines[i + 1])) words += " " + lines[++i].trim()
                val last = out.lastOrNull()
                if (last is Block.Items && last.level == level) out[out.lastIndex] = last.copy(text = last.text + "\n" + words) else out += Block.Items(level, words)
            }
            line.isBlank() -> closeText()
            else -> text += line
        }
        i++
    }
    closeText()
    return out
}

private fun isPlain(line: String) = !LIST_ITEM.containsMatchIn(line) && !line.trimStart().startsWith("```")

/** The cells of a table row. A pipe inside code or after a backslash belongs to the cell. */
private fun cellsOf(line: String): List<String> {
    val cells = ArrayList<String>()
    val cell = StringBuilder()
    var inCode = false
    val row = line.trim().removePrefix("|")
    row.forEachIndexed { i, c ->
        if (c == '`') inCode = !inCode
        when {
            c == '|' && !inCode && row.getOrNull(i - 1) != '\\' -> {
                cells += cell.toString().trim()
                cell.clear()
            }
            c == '\\' && row.getOrNull(i + 1) == '|' -> Unit
            else -> cell.append(c)
        }
    }
    if (cell.isNotBlank()) cells += cell.toString().trim()
    return cells
}

internal fun parseInlineMarkdown(
    text: String,
    codeColor: Color,
    headingSize: TextUnit,
): AnnotatedString = buildAnnotatedString {
    val lines = text.split("\n")
    lines.forEachIndexed { li, raw ->
        var line = raw
        var heading = false
        val h = HEADING.find(line)
        if (h != null) { heading = true; line = line.substring(h.value.length) }
        line = line.replaceFirst(BULLETS, "$1• ")
        if (heading) pushStyle(SpanStyle(fontFamily = TesseraFonts.Display, fontWeight = FontWeight.SemiBold, fontSize = headingSize))
        appendStyledMarkdownSegment(line, codeColor)
        if (heading) pop()
        if (li < lines.size - 1) append('\n')
    }
}

private fun AnnotatedString.Builder.appendStyledMarkdownSegment(
    text: String,
    codeColor: Color,
) {
    var i = 0
    while (i < text.length) {
        when {
            text.startsWith("**", i) -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        appendStyledMarkdownSegment(text.substring(i + 2, end), codeColor)
                    }
                    i = end + 2
                } else {
                    append(text[i])
                    i++
                }
            }
            text.startsWith("__", i) -> {
                val end = text.indexOf("__", i + 2)
                if (end > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        appendStyledMarkdownSegment(text.substring(i + 2, end), codeColor)
                    }
                    i = end + 2
                } else {
                    append(text[i])
                    i++
                }
            }
            text[i] == '[' && linkAt(text, i) != null -> {
                val (label, target) = linkAt(text, i)!!
                i += label.length + target.length + LINK_SIGNS
                when {
                    WEB_LINK.matches(target) -> withLink(LinkAnnotation.Url(target, linkStyles(codeColor))) { appendStyledMarkdownSegment(label, codeColor) }
                    // A place in the repository. There is nothing to open here, so its name stands like code.
                    label.startsWith("`") -> appendStyledMarkdownSegment(label, codeColor)
                    else -> withStyle(codeStyle(codeColor)) { append(label) }
                }
            }
            text[i] == 'h' && BARE_URL.matchesAt(text, i) -> {
                val url = BARE_URL.matchAt(text, i)!!.value.trimEnd('.', ',', ';', ':', '!', '?', '*', '_')
                withLink(LinkAnnotation.Url(url, linkStyles(codeColor))) { append(url) }
                i += url.length
            }
            text[i] == '`' -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    withStyle(codeStyle(codeColor)) {
                        append(text.substring(i + 1, end))
                    }
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            text[i] == '*' && i + 1 < text.length && !text[i + 1].isWhitespace() -> {
                val end = findClosingSingleStar(text, i + 1)
                if (end > i + 1) {
                    withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                        appendStyledMarkdownSegment(text.substring(i + 1, end), codeColor)
                    }
                    i = end + 1
                } else {
                    append(text[i])
                    i++
                }
            }
            else -> {
                append(text[i])
                i++
            }
        }
    }
}

private const val LINK_SIGNS = 4

/** Label and target of the link `[label](target)` that starts at [at]. */
private fun linkAt(
    text: String,
    at: Int,
): Pair<String, String>? {
    val middle = text.indexOf("](", at + 1)
    val end = if (middle < 0) -1 else text.indexOf(')', middle)
    if (end < 0 || middle == at + 1 || text.lastIndexOf('[', middle) != at) return null
    val target = text.substring(middle + 2, end)
    return if (target.isEmpty() || target.any { it.isWhitespace() }) null else text.substring(at + 1, middle) to target
}

private fun codeStyle(color: Color) = SpanStyle(fontFamily = TesseraFonts.Mono, fontSize = 13.5.sp, color = color)

private fun linkStyles(color: Color) = TextLinkStyles(SpanStyle(color = color, textDecoration = TextDecoration.Underline))

private fun findClosingSingleStar(text: String, start: Int): Int {
    var idx = start
    while (idx < text.length) {
        if (text[idx] == '*') {
            val isDouble = (idx + 1 < text.length && text[idx + 1] == '*') || (idx > 0 && text[idx - 1] == '*')
            if (!isDouble && idx > start && !text[idx - 1].isWhitespace()) {
                return idx
            }
        }
        idx++
    }
    return -1
}

@Composable
fun MarkdownText(
    md: String,
    modifier: Modifier = Modifier,
    prose: Boolean = false,
    textStyle: TextStyle? = null,
    color: Color = Color.Unspecified,
) {
    val clipboard = LocalClipboardManager.current
    val isDark = LocalIsDark.current
    val codeColor = MaterialTheme.colorScheme.primary
    val blocks = remember(md) { splitBlocks(md) }
    val body = textStyle ?: if (prose) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = 16.5.sp, lineHeight = 27.sp)
    } else {
        MaterialTheme.typography.bodyLarge
    }
    val headingSize = if (prose) 20.sp else 17.5.sp
    val textColor = if (color != Color.Unspecified) color else MaterialTheme.colorScheme.onSurface
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (prose) 14.dp else 10.dp)) {
        for (b in blocks) {
            when (b) {
                is Block.Text -> {
                    val annotated = remember(b.text, codeColor, headingSize) {
                        parseInlineMarkdown(b.text, codeColor, headingSize)
                    }
                    SelectionContainer {
                        Text(
                            annotated,
                            style = body,
                            color = textColor,
                        )
                    }
                }
                is Block.Items -> {
                    val annotated = remember(b.text, codeColor, headingSize) { parseInlineMarkdown(b.text, codeColor, headingSize) }
                    SelectionContainer(Modifier.padding(start = 14.dp * b.level)) {
                        Text(annotated, style = body.copy(textIndent = TextIndent(restLine = markerWidth(b.text, body))), color = textColor)
                    }
                }
                is Block.Table -> TableBlock(b, body.copy(fontSize = 14.sp, lineHeight = 20.sp), codeColor, textColor)
                Block.Rule -> HorizontalDivider(Modifier.padding(vertical = 4.dp), thickness = 0.5.dp, color = coder.border)
                is Block.Code -> {
                    val shape = RoundedCornerShape(16.dp)
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(shape)
                            .background(if (isDark) SapphirePalette.Panel else coder.codeBg)
                            .border(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border, shape),
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, end = 6.dp, top = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                b.lang.ifBlank { "kod" },
                                style = MaterialTheme.typography.labelSmall,
                                color = coder.muted,
                            )
                            TextButton(
                                onClick = { clipboard.setText(AnnotatedString(b.code)) },
                                modifier = Modifier.pressScale(hapticOnPress = false),
                            ) {
                                Icon(Icons.Outlined.ContentCopy, null, tint = coder.muted, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(stringResource(R.string.ui_kopyala), style = MaterialTheme.typography.labelSmall, color = coder.muted)
                            }
                        }
                        SelectionContainer {
                            // Words to copy are read in full; only code keeps its lines.
                            val isWords = b.lang == PROMPT
                            Text(
                                b.code,
                                fontFamily = if (isWords) null else TesseraFonts.Mono,
                                fontSize = if (isWords) 14.sp else 12.5.sp,
                                lineHeight = if (isWords) 21.sp else 19.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .then(if (isWords) Modifier else Modifier.horizontalScroll(rememberScrollState()))
                                    .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The language of a block that holds words for another model, not code. */
private const val PROMPT = "istem"

/** How far the second line of a list item has to move in to stand under the first. */
@Composable
private fun markerWidth(
    items: String,
    style: TextStyle,
): TextUnit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(items, style, density) {
        val marker = items.lines().map { line -> LIST_MARKER.find(line)?.value.orEmpty().let { if (it.first().isDigit()) it else "•" } }.maxByOrNull { it.length }
        with(density) { measurer.measure("$marker\u00A0", style).size.width.toSp() }
    }
}

private val MAX_COLUMN = 240.dp

/** Columns as wide as their longest cell, up to a limit. A table wider than the screen scrolls sideways. */
@Composable
private fun TableBlock(
    table: Block.Table,
    style: TextStyle,
    codeColor: Color,
    textColor: Color,
) {
    val shape = RoundedCornerShape(12.dp)
    val columns = table.head.size
    val rows = listOf(table.head) + table.rows
    val headColor = coder.muted
    Layout(
        content = {
            rows.forEachIndexed { r, row ->
                row.forEach { cell ->
                    Text(
                        remember(cell, codeColor) { parseInlineMarkdown(cell, codeColor, style.fontSize) },
                        style = if (r == 0) style.copy(fontWeight = FontWeight.SemiBold) else style,
                        color = if (r == 0) headColor else textColor,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            repeat(rows.size - 1) { Box(Modifier.background(coder.border)) }
        },
        modifier = Modifier.clip(shape).border(0.5.dp, coder.border, shape).horizontalScroll(rememberScrollState()),
    ) { all, _ ->
        val cells = all.take(rows.size * columns)
        val widths = IntArray(columns) { c -> rows.indices.maxOf { r -> cells[r * columns + c].maxIntrinsicWidth(Constraints.Infinity) }.coerceAtMost(MAX_COLUMN.roundToPx()) }
        val placed = cells.mapIndexed { i, cell -> cell.measure(Constraints.fixedWidth(widths[i % columns])) }.chunked(columns)
        val lines = all.drop(cells.size).map { it.measure(Constraints.fixed(widths.sum(), 1)) }
        val heights = placed.map { row -> row.maxOf { it.height } }
        layout(widths.sum(), heights.sum()) {
            var y = 0
            placed.forEachIndexed { r, row ->
                if (r > 0) lines[r - 1].place(0, y)
                var x = 0
                row.forEachIndexed { c, cell ->
                    cell.place(x, y)
                    x += widths[c]
                }
                y += heights[r]
            }
        }
    }
}
