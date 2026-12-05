package com.suarez.coder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraFonts

private sealed class Block {
    data class Text(val text: String) : Block()
    data class Code(val lang: String, val code: String) : Block()
}

private fun splitBlocks(md: String): List<Block> {
    val out = ArrayList<Block>()
    val lines = md.split("\n")
    var i = 0
    val buf = StringBuilder()
    while (i < lines.size) {
        val line = lines[i]
        if (line.trimStart().startsWith("```")) {
            if (buf.isNotBlank()) out += Block.Text(buf.toString().trim('\n'))
            buf.clear()
            val lang = line.trimStart().removePrefix("```").trim()
            val code = StringBuilder()
            i++
            while (i < lines.size && !lines[i].trimStart().startsWith("```")) {
                code.append(lines[i]).append('\n'); i++
            }
            out += Block.Code(lang, code.toString().trimEnd('\n'))
            i++
            continue
        }
        buf.append(line).append('\n')
        i++
    }
    if (buf.isNotBlank()) out += Block.Text(buf.toString().trim('\n'))
    return out
}

private fun inline(
    text: String,
    codeColor: androidx.compose.ui.graphics.Color,
    headingSize: androidx.compose.ui.unit.TextUnit,
): AnnotatedString = buildAnnotatedString {
    val lines = text.split("\n")
    lines.forEachIndexed { li, raw ->
        var line = raw
        var heading = false
        val h = Regex("^#{1,6}\\s+").find(line)
        if (h != null) { heading = true; line = line.substring(h.value.length) }
        if (Regex("^\\s*[-*]\\s+").containsMatchIn(line)) line = line.replaceFirst(Regex("^(\\s*)[-*]\\s+"), "$1• ")
        if (heading) pushStyle(SpanStyle(fontFamily = TesseraFonts.Display, fontWeight = FontWeight.SemiBold, fontSize = headingSize))
        var i = 0
        while (i < line.length) {
            when {
                line.startsWith("**", i) && line.indexOf("**", i + 2) > 0 -> {
                    val end = line.indexOf("**", i + 2)
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(line.substring(i + 2, end)) }
                    i = end + 2
                }
                line[i] == '`' && line.indexOf('`', i + 1) > 0 -> {
                    val end = line.indexOf('`', i + 1)
                    withStyle(SpanStyle(fontFamily = TesseraFonts.Mono, fontSize = 13.5.sp, color = codeColor)) {
                        append(line.substring(i + 1, end))
                    }
                    i = end + 1
                }
                else -> { append(line[i]); i++ }
            }
        }
        if (heading) pop()
        if (li < lines.size - 1) append('\n')
    }
}

@Composable
fun MarkdownText(md: String, modifier: Modifier = Modifier, prose: Boolean = false) {
    val clipboard = LocalClipboardManager.current
    val isDark = LocalIsDark.current
    val codeColor = MaterialTheme.colorScheme.primary
    val blocks = remember(md) { splitBlocks(md) }
    val body = if (prose) {
        MaterialTheme.typography.bodyLarge.copy(fontSize = 16.5.sp, lineHeight = 27.sp)
    } else {
        MaterialTheme.typography.bodyLarge
    }
    val headingSize = if (prose) 20.sp else 17.5.sp
    Column(modifier, verticalArrangement = Arrangement.spacedBy(if (prose) 14.dp else 10.dp)) {
        for (b in blocks) {
            when (b) {
                is Block.Text -> {
                    val textColor = MaterialTheme.colorScheme.onSurface
                    val annotated = remember(b.text, codeColor, headingSize) { inline(b.text, codeColor, headingSize) }
                    SelectionContainer {
                        Text(
                            annotated,
                            style = body,
                            color = textColor,
                        )
                    }
                }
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
                                Text("Kopyala", style = MaterialTheme.typography.labelSmall, color = coder.muted)
                            }
                        }
                        SelectionContainer {
                            Text(
                                b.code,
                                fontFamily = TesseraFonts.Mono,
                                fontSize = 12.5.sp,
                                lineHeight = 19.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .horizontalScroll(rememberScrollState())
                                    .padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
