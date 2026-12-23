package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Random
import javax.imageio.ImageIO

/** A PNG whose left half is red and whose right half is blue, or one full of noise. */
internal fun pictureOf(
    width: Int,
    height: Int,
    noise: Boolean = false,
    format: String = "png",
): ByteArray {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val random = Random(1)
    for (x in 0 until width) for (y in 0 until height) image.setRGB(x, y, if (noise) random.nextInt(0xFFFFFF) else if (x < width / 2) 0xFF0000 else 0x0000FF)
    return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
}

class PictureFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private fun bytesOf(data: String): ByteArray = Base64.getDecoder().decode(data)

    @Test
    fun aPictureOfFairSizeStaysAsItIs() {
        val bytes = pictureOf(1_080, 1_700)
        val picture = PictureFile.read(bytes)!!
        assertEquals("image/png", picture.mime)
        assertTrue(bytes.contentEquals(bytesOf(picture.data)))
        assertEquals("image/jpeg", PictureFile.read(pictureOf(40, 40, format = "jpg"))!!.mime)
    }

    @Test
    fun aLongScreenshotIsMadeSmallerAndKeepsItsShape() {
        val picture = PictureFile.read(pictureOf(1_080, 7_200))!!
        val small = ImageIO.read(bytesOf(picture.data).inputStream())
        assertEquals(1_800, small.height)
        assertEquals(270, small.width)
        assertEquals("the left half is still red", 0xFF0000, small.getRGB(10, 900) and 0xFFFFFF)
    }

    @Test
    fun aPictureFullOfDetailBecomesAJpeg() {
        val picture = PictureFile.read(pictureOf(1_700, 1_700, noise = true))!!
        assertEquals("image/jpeg", picture.mime)
        assertTrue("${picture.data.length} characters", picture.data.length < 4_000_000)
    }

    @Test
    fun theFirstBytesDecideWhatAFileIs() {
        fun typeOf(bytes: ByteArray) = PictureFile.typeOf(folder.newFile().apply { writeBytes(bytes) })
        assertEquals("image/png", typeOf(pictureOf(2, 2)))
        assertEquals("image/gif", typeOf("GIF89a....".toByteArray()))
        assertEquals("image/webp", typeOf("RIFF1234WEBPVP8 ".toByteArray()))
        assertNull(typeOf("fun main() {}".toByteArray()))
        assertNull(typeOf(ByteArray(0)))
        assertTrue(PictureFile.isDamaged("\u0089PNG and then nothing".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(PictureFile.isDamaged(pictureOf(2, 2)))
        // This machine cannot open WebP, so it goes out as it is.
        assertEquals("image/webp", PictureFile.read("RIFF1234WEBPVP8 ".toByteArray())!!.mime)
    }
}
