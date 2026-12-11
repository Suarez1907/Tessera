package com.suarez.coder.vps

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

class VpsVisualProofCollectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun writePng(
        file: File,
        w: Int,
        h: Int,
        argb: Int,
    ) {
        file.parentFile.mkdirs()
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, argb)
        ImageIO.write(img, "png", file)
    }

    @Test fun collectsBeforeAfterAndDiff() {
        val root = tmp.newFolder()
        val dir = File(root, ".tessera/visual-proof")
        writePng(File(dir, "before.png"), 4, 4, 0xFF000000.toInt())
        writePng(File(dir, "after.png"), 4, 4, 0xFFFFFFFF.toInt())
        // Must be ignored: non-png and outside dir.
        File(dir, "notes.txt").writeText("hi")
        writePng(File(root, "docs/screenshots/evil.png"), 1, 1, 0xFF000000.toInt())
        val report = VpsVisualProofCollector.collect(root)
        assertEquals(2, report.artifacts.size)
        assertEquals(listOf("after.png", "before.png"), report.artifacts.map { it.relativePath.substringAfterLast('/') }.sorted())
        assertEquals(1.0, report.pixelDiff!!.diffRatio, 1e-12)
        assertTrue(report.artifacts.all { it.sha256.length == 64 })
        assertTrue(report.artifacts.all { it.widthPx == 4 })
        assertTrue(report.passed)
    }

    @Test fun emptyOrBrokenProofDoesNotPass() {
        val root = tmp.newFolder()
        assertFalse(VpsVisualProofCollector.collect(root).passed)
        val dir = File(root, VpsVisualProofCollector.REL_DIR).apply { mkdirs() }
        File(dir, "after.png").writeBytes(ByteArray(64) { 7 })
        assertFalse(VpsVisualProofCollector.collect(root).passed)
    }

    @Test fun transcriptRedactedViaCollector() {
        val root = tmp.newFolder()
        val secret = "prefix-" + "suffix-secret-value"
        val report = VpsVisualProofCollector.collect(root, voiceTranscript = "key $secret", redact = { it.replace(secret, "***") })
        assertFalse(report.voiceTranscript.contains(secret))
        assertTrue(report.voiceTranscript.contains("***"))
        assertEquals(null, report.pixelDiff)
    }

    @Test fun oldJsonWithoutVisualFieldsParsesWithDefaults() {
        val spec =
            VpsJobSpec.fromJson(
                JSONObject("""{"repo":"a/b","baseBranch":"main","prompt":"hi"}"""),
                jobId = "job-1234567890ab",
                envProvider = { null },
            )
        assertEquals("", spec.voiceTranscript)
        assertFalse(spec.visualProofEnabled)
        assertFalse(spec.allowAutoMerge)
        assertTrue(spec.blockMain)
    }

    @Test fun newJsonParsesVisualFields() {
        val spec =
            VpsJobSpec.fromJson(
                JSONObject(
                    """{"repo":"a/b","baseBranch":"main","prompt":"hi","voiceTranscript":"hello brief","visualProofEnabled":true}""",
                ),
                jobId = "job-1234567890ab",
                envProvider = { null },
            )
        assertEquals("hello brief", spec.voiceTranscript)
        assertTrue(spec.visualProofEnabled)
        assertTrue(VpsVisualProofCollector.isEnabled(spec))
    }
}
