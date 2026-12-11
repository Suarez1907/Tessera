package com.suarez.coder.vps

import com.suarez.coder.proof.PixelDiffResult
import com.suarez.coder.proof.VisualProofArtifact
import com.suarez.coder.proof.VisualProofKind
import com.suarez.coder.proof.VisualProofReport
import com.suarez.coder.proof.computePngPixelDiff
import com.suarez.coder.proof.sha256Hex
import java.io.File
import javax.imageio.ImageIO

/**
 * Collects visual-proof artifacts from `<worktree>/.tessera/visual-proof/` only.
 * Deterministic ordering, regular PNG files only; never reads `docs/screenshots/`.
 */
object VpsVisualProofCollector {
    const val REL_DIR = ".tessera/visual-proof"
    private const val MAX_FILE_BYTES = 10L * 1024 * 1024

    fun collect(
        worktreeRoot: File,
        voiceTranscript: String = "",
        redact: (String) -> String = { it },
    ): VisualProofReport {
        val dir = File(worktreeRoot, REL_DIR)
        val artifacts = ArrayList<VisualProofArtifact>()
        var beforeBytes: ByteArray? = null
        var afterBytes: ByteArray? = null
        if (dir.isDirectory) {
            val files =
                dir
                    .listFiles()
                    ?.filter { it.isFile && it.name.lowercase().endsWith(".png") }
                    ?.sortedBy { it.name.lowercase() }
                    .orEmpty()
            for (f in files) {
                if (f.length() > MAX_FILE_BYTES) continue
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
                val img = runCatching { ImageIO.read(f) }.getOrNull()
                val lower = f.name.lowercase()
                val kind =
                    when {
                        lower.startsWith("before") -> VisualProofKind.BEFORE_SCREENSHOT
                        lower.startsWith("after") -> VisualProofKind.AFTER_SCREENSHOT
                        lower.startsWith("reference") -> VisualProofKind.REFERENCE_SCREENSHOT
                        else -> VisualProofKind.REFERENCE_SCREENSHOT
                    }
                if (kind == VisualProofKind.BEFORE_SCREENSHOT && beforeBytes == null) beforeBytes = bytes
                if (kind == VisualProofKind.AFTER_SCREENSHOT && afterBytes == null) afterBytes = bytes
                artifacts +=
                    VisualProofArtifact(
                        label = f.nameWithoutExtension,
                        kind = kind,
                        relativePath = "$REL_DIR/${f.name}",
                        sha256 = sha256Hex(bytes),
                        widthPx = img?.width ?: 0,
                        heightPx = img?.height ?: 0,
                        sizeBytes = bytes.size.toLong(),
                    )
            }
        }
        val diff: PixelDiffResult? =
            if (beforeBytes != null && afterBytes != null) {
                computePngPixelDiff(beforeBytes!!, afterBytes!!)
            } else {
                null
            }
        val assertions = ArrayList<String>()
        if (artifacts.any { it.kind == VisualProofKind.BEFORE_SCREENSHOT }) assertions += "Before screenshot captured"
        if (artifacts.any { it.kind == VisualProofKind.AFTER_SCREENSHOT }) assertions += "After screenshot captured"
        if (diff != null) assertions += "Pixel diff computed"
        // Kanıt yalnızca gerçekten varsa "geçti": en az bir okunabilir görüntü, tüm görüntüler
        // çözülebilir PNG ve önce/sonra çifti varsa piksel farkı hesaplanmış, boyutlar tutarlı.
        val decodable = artifacts.isNotEmpty() && artifacts.all { it.widthPx > 0 && it.heightPx > 0 }
        val pairOk = (beforeBytes == null || afterBytes == null) || (diff != null && !diff.dimensionMismatch)
        val passed = decodable && pairOk
        if (!decodable) assertions += if (artifacts.isEmpty()) "No visual artifact found" else "Unreadable PNG artifact"
        if (diff?.dimensionMismatch == true) assertions += "Before/after dimensions differ"
        val redactedTranscript = redact(voiceTranscript)
        return VisualProofReport(
            voiceTranscript = redactedTranscript,
            artifacts = artifacts,
            pixelDiff = diff,
            assertions = assertions,
            passed = passed,
        )
    }

    fun isEnabled(spec: VpsJobSpec): Boolean = spec.visualProofEnabled && !spec.readOnly
}
