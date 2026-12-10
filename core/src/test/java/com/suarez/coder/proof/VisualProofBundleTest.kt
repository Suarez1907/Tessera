package com.suarez.coder.proof

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class VisualProofBundleTest {
    private fun png(
        w: Int,
        h: Int,
        pixel: (Int, Int) -> Int,
    ): ByteArray {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, pixel(x, y))
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test fun identicalPngsRatioZero() {
        val a = png(4, 4) { _, _ -> 0xFF112233.toInt() }
        val r = computePngPixelDiff(a, a)
        assertEquals(0.0, r.diffRatio, 0.0)
        assertEquals(0L, r.changedPixels)
        assertEquals(16L, r.totalPixels)
        assertFalse(r.dimensionMismatch)
    }

    @Test fun singlePixelChangeExactRatio() {
        val a = png(4, 4) { _, _ -> 0xFF000000.toInt() }
        val b = png(4, 4) { x, y -> if (x == 1 && y == 2) 0xFFFFFFFF.toInt() else 0xFF000000.toInt() }
        val r = computePngPixelDiff(a, b)
        assertEquals(1L, r.changedPixels)
        assertEquals(16L, r.totalPixels)
        assertEquals(1.0 / 16.0, r.diffRatio, 1e-12)
    }

    @Test fun toleranceIgnoresSmallChange() {
        val a = png(2, 2) { _, _ -> 0xFF000000.toInt() }
        val b = png(2, 2) { _, _ -> 0xFF020202.toInt() }
        assertEquals(0.0, computePngPixelDiff(a, b, channelTolerance = 4).diffRatio, 0.0)
    }

    @Test fun dimensionMismatchNoNaN() {
        val a = png(4, 4) { _, _ -> 0xFF000000.toInt() }
        val b = png(2, 4) { _, _ -> 0xFF000000.toInt() }
        val r = computePngPixelDiff(a, b)
        assertTrue(r.dimensionMismatch)
        assertFalse(r.diffRatio.isNaN())
        assertFalse(r.diffRatio.isInfinite())
        assertEquals(16L, r.totalPixels)
        assertEquals(8L, r.changedPixels)
        assertEquals(0.5, r.diffRatio, 1e-12)
    }

    @Test fun invalidPngMismatchRatioOne() {
        val r = computePngPixelDiff(byteArrayOf(1, 2, 3), byteArrayOf(4, 5))
        assertTrue(r.dimensionMismatch)
        assertEquals(1.0, r.diffRatio, 0.0)
        assertFalse(r.diffRatio.isNaN())
    }

    @Test fun sha256FullLowercase() {
        val h = sha256Hex("abc".toByteArray())
        assertEquals(64, h.length)
        assertEquals(h.lowercase(), h)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", h)
    }

    @Test fun markdownRedactsAndCapsTranscript() {
        val secret = "prefix-" + "suffix-secret-value"
        val report =
            VisualProofReport(
                voiceTranscript = "token $secret " + "x".repeat(700),
                artifacts =
                    listOf(
                        VisualProofArtifact(
                            "before",
                            VisualProofKind.BEFORE_SCREENSHOT,
                            ".tessera/visual-proof/before.png",
                            "abc123",
                            4,
                            4,
                            10,
                        ),
                    ),
                pixelDiff = PixelDiffResult(1, 16, 0.0625, false),
                assertions = listOf("Before captured"),
                passed = true,
            )
        val md = report.toPrMarkdown(redact = { it.replace(secret, "***REDACTED***") })
        assertTrue(md.contains("## Visual & Voice Proof"))
        assertFalse(md.contains(secret))
        assertTrue(md.contains("***REDACTED***"))
        assertTrue(md.contains("6.25%"))
        assertTrue(md.contains("- [x] Before captured"))
        assertTrue(md.contains("allowAutoMerge = false"))
        assertTrue(md.contains("| BEFORE_SCREENSHOT |"))
    }

    @Test fun mergeIntoPrBodyIdempotentAndPreservesBody() {
        val section = VisualProofReport(pixelDiff = PixelDiffResult(0, 16, 0.0, false)).toPrMarkdown()
        val body = "# Title\n\nExisting body.\n"
        val once = VisualProofReport.mergeIntoPrBody(body, section)
        val twice = VisualProofReport.mergeIntoPrBody(once, section)
        assertEquals(once, twice)
        assertTrue(once.contains("Existing body."))
        assertEquals(1, once.split("## Visual & Voice Proof").size - 1)
        // Replacement: old section content gone, following section preserved.
        val withNext = once + "\n\n## Next\nkeep me\n"
        val replaced = VisualProofReport.mergeIntoPrBody(withNext, section)
        assertTrue(replaced.contains("## Next"))
        assertTrue(replaced.contains("keep me"))
        assertEquals(1, replaced.split("## Visual & Voice Proof").size - 1)
    }
}
