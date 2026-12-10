package com.suarez.coder.proof

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Locale
import javax.imageio.ImageIO

enum class VisualProofKind { BEFORE_SCREENSHOT, AFTER_SCREENSHOT, REFERENCE_SCREENSHOT, VOICE_TRANSCRIPT }

data class VisualProofArtifact(
    val label: String,
    val kind: VisualProofKind,
    val relativePath: String,
    val sha256: String,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val sizeBytes: Long = 0L,
)

data class PixelDiffResult(
    val changedPixels: Long,
    val totalPixels: Long,
    val diffRatio: Double,
    val dimensionMismatch: Boolean,
)

data class VisualProofReport(
    val voiceTranscript: String = "",
    val artifacts: List<VisualProofArtifact> = emptyList(),
    val pixelDiff: PixelDiffResult? = null,
    val assertions: List<String> = emptyList(),
    val passed: Boolean = true,
) {
    fun toPrMarkdown(redact: (String) -> String = { it }): String {
        val sb = StringBuilder()
        sb.appendLine("## Visual & Voice Proof")
        sb.appendLine()
        val transcript = redact(voiceTranscript).take(MAX_TRANSCRIPT_CHARS)
        if (transcript.isNotBlank()) {
            sb.appendLine("### Voice Brief")
            sb.appendLine()
            for (line in transcript.lineSequence()) sb.appendLine("> $line")
            sb.appendLine()
        }
        if (artifacts.isNotEmpty()) {
            sb.appendLine("### Artifacts")
            sb.appendLine()
            sb.appendLine("| Kind | Label | Path | Dimensions | SHA-256 |")
            sb.appendLine("|---|---|---|---|---|")
            for (a in artifacts.sortedWith(compareBy({ it.kind.ordinal }, { it.relativePath }, { it.label }))) {
                val dims = if (a.widthPx > 0 && a.heightPx > 0) "${a.widthPx}x${a.heightPx}" else "-"
                sb.appendLine(
                    "| ${a.kind.name} | ${escapeCell(a.label)} | ${escapeCell(a.relativePath)} | $dims | ${escapeCell(a.sha256)} |",
                )
            }
            sb.appendLine()
        }
        pixelDiff?.let { d ->
            sb.appendLine("### Pixel Diff Summary")
            sb.appendLine()
            val pct = String.format(Locale.US, "%.2f", d.diffRatio.coerceIn(0.0, 1.0) * 100.0)
            sb.appendLine("- Changed pixels: $pct% (${d.changedPixels}/${d.totalPixels})")
            if (d.dimensionMismatch) sb.appendLine("- Dimension mismatch: before/after dimensions differ")
            sb.appendLine()
        }
        if (assertions.isNotEmpty()) {
            sb.appendLine("### Visual Assertions")
            sb.appendLine()
            for (assertion in assertions) {
                val checked = passed
                sb.appendLine(if (checked) "- [x] $assertion" else "- [ ] $assertion")
            }
            sb.appendLine()
        }
        sb.appendLine("> allowAutoMerge = false — human review required before merge.")
        return sb.toString().trimEnd()
    }

    companion object {
        const val MAX_TRANSCRIPT_CHARS = 600
        const val SECTION_HEADING = "## Visual & Voice Proof"

        private fun escapeCell(s: String): String = s.replace("|", "\\|").replace("\n", " ").trim()

        /** Idempotently inserts/replaces the Visual & Voice Proof section in an existing PR body. */
        fun mergeIntoPrBody(
            body: String,
            section: String,
        ): String {
            val cleanSection = section.trim()
            if (cleanSection.isBlank()) return body
            val headingIdx = body.indexOf(SECTION_HEADING)
            if (headingIdx < 0) {
                return (body.trimEnd() + "\n\n" + cleanSection + "\n").trimEnd()
            }
            // Find next heading (## at line start) after this section.
            var end = body.length
            var i = body.indexOf('\n', headingIdx)
            while (i >= 0 && i < body.length - 1) {
                val nextNl = body.indexOf('\n', i + 1)
                val lineEnd = if (nextNl < 0) body.length else nextNl
                val line = body.substring(i + 1, lineEnd)
                if (line.startsWith("## ")) {
                    end = i + 1
                    break
                }
                i = nextNl
            }
            val before = body.substring(0, headingIdx).trimEnd()
            val after = if (end < body.length) body.substring(end).trimStart('\n') else ""
            val merged = StringBuilder()
            if (before.isNotBlank()) merged.append(before).append("\n\n")
            merged.append(cleanSection)
            if (after.isNotBlank()) merged.append("\n\n").append(after.trimEnd())
            return merged.toString().trimEnd()
        }
    }
}

fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    val sb = StringBuilder(digest.size * 2)
    for (b in digest) sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
    return sb.toString()
}

fun computePngPixelDiff(
    beforeBytes: ByteArray,
    afterBytes: ByteArray,
    channelTolerance: Int = 4,
): PixelDiffResult {
    val before = decodePng(beforeBytes)
    val after = decodePng(afterBytes)
    if (before == null || after == null) {
        return PixelDiffResult(changedPixels = 0L, totalPixels = 0L, diffRatio = 1.0, dimensionMismatch = true)
    }
    val maxW = maxOf(before.width, after.width)
    val maxH = maxOf(before.height, after.height)
    val total = maxW.toLong() * maxH.toLong()
    if (total == 0L) return PixelDiffResult(0L, 0L, 0.0, before.width != after.width || before.height != after.height)
    val mismatch = before.width != after.width || before.height != after.height
    val tol = channelTolerance.coerceAtLeast(0)
    var changed = 0L
    val overlapW = minOf(before.width, after.width)
    val overlapH = minOf(before.height, after.height)
    for (y in 0 until overlapH) {
        for (x in 0 until overlapW) {
            val p1 = before.getRGB(x, y)
            val p2 = after.getRGB(x, y)
            if (p1 == p2) continue
            val dr = kotlin.math.abs(((p1 shr 16) and 0xff) - ((p2 shr 16) and 0xff))
            val dg = kotlin.math.abs(((p1 shr 8) and 0xff) - ((p2 shr 8) and 0xff))
            val db = kotlin.math.abs((p1 and 0xff) - (p2 and 0xff))
            val da = kotlin.math.abs(((p1 shr 24) and 0xff) - ((p2 shr 24) and 0xff))
            if (dr > tol || dg > tol || db > tol || da > tol) changed++
        }
    }
    if (mismatch) {
        // Extra area (outside overlap) counts as changed.
        changed += total - overlapW.toLong() * overlapH.toLong()
    }
    val ratio = (changed.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
    return PixelDiffResult(changedPixels = changed, totalPixels = total, diffRatio = ratio, dimensionMismatch = mismatch)
}

private fun decodePng(bytes: ByteArray): BufferedImage? {
    if (bytes.isEmpty()) return null
    return runCatching { ImageIO.read(ByteArrayInputStream(bytes)) }.getOrNull()
}
