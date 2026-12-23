package com.suarez.coder.vps.core

import com.suarez.coder.vps.llm.Picture
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import javax.imageio.ImageIO

/** Pictures for a model from bytes on this machine: a screenshot that a test or a browser wrote, an icon, a chart. */
internal object PictureFile {
    /** Providers scale larger pictures down themselves, and some refuse them. */
    private const val MAX_SIDE = 1_800
    private const val MAX_BYTES = 1_500_000
    private const val MAX_PREVIEW_SIDE = 1_280
    private const val MAX_PREVIEW_BYTES = 400_000

    /** A small file can unfold into gigabytes. */
    private const val MAX_PIXELS = 60_000_000L
    private const val HEAD_BYTES = 12
    private const val WEBP = "image/webp"

    /** The type of the picture in [file], read from its first bytes; null when it is none that models take. */
    fun typeOf(file: File): String? = typeOf(file.inputStream().use { it.readNBytes(HEAD_BYTES) })

    fun typeOf(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, HEAD_BYTES), Charsets.ISO_8859_1)
        return when {
            head.startsWith("\u0089PNG") -> "image/png"
            head.startsWith("\u00ff\u00d8\u00ff") -> "image/jpeg"
            head.startsWith("GIF8") -> "image/gif"
            head.startsWith("RIFF") && head.endsWith("WEBP") -> WEBP
            else -> null
        }
    }

    /** Width and height, or null when this machine cannot open the picture. */
    fun sizeOf(bytes: ByteArray): Pair<Int, Int>? =
        ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
            val reader = ImageIO.getImageReaders(input).asSequence().firstOrNull() ?: return null
            try {
                reader.input = input
                reader.getWidth(0) to reader.getHeight(0)
            } catch (_: IOException) {
                null
            } finally {
                reader.dispose()
            }
        }

    /** True for a file that starts like a picture and holds none. WebP cannot be opened here, so nobody knows. */
    fun isDamaged(bytes: ByteArray): Boolean = typeOf(bytes) != WEBP && sizeOf(bytes) == null

    /** The picture in [bytes], smaller where it has to be. Null when it is none, or too large to be made smaller here. */
    fun read(bytes: ByteArray): Picture? {
        val type = typeOf(bytes) ?: return null
        val size = sizeOf(bytes)
        if (bytes.size <= MAX_BYTES && (size == null || maxOf(size.first, size.second) <= MAX_SIDE)) return picture(type, bytes)
        if (size == null || size.first.toLong() * size.second > MAX_PIXELS) return null
        val small = shrunk(ImageIO.read(bytes.inputStream()) ?: return null, MAX_SIDE)
        val png = encoded(small, "png")
        return if (png.size <= MAX_BYTES) picture("image/png", png) else picture("image/jpeg", jpeg(small))
    }

    /** The [picture] for a person who looks at it on a phone: a small file. Null when it cannot be opened here. */
    fun preview(picture: Picture): ByteArray? {
        val bytes = Base64.getDecoder().decode(picture.data)
        if (picture.mime == WEBP) return bytes.takeIf { it.size <= MAX_PREVIEW_BYTES }
        return jpeg(shrunk(ImageIO.read(bytes.inputStream()) ?: return null, MAX_PREVIEW_SIDE))
    }

    /** Halves the picture until one last step is left, so that thin lines and small text survive. */
    private fun shrunk(
        image: BufferedImage,
        maxSide: Int,
    ): BufferedImage {
        val side = maxOf(image.width, image.height)
        if (side <= maxSide) return image
        val factor = maxOf(0.5, maxSide.toDouble() / side)
        return shrunk(redrawn(image, maxOf(1, (image.width * factor).toInt()), maxOf(1, (image.height * factor).toInt()), BufferedImage.TYPE_INT_ARGB), maxSide)
    }

    private fun jpeg(image: BufferedImage): ByteArray = encoded(redrawn(image, image.width, image.height, BufferedImage.TYPE_INT_RGB), "jpg")

    private fun redrawn(
        image: BufferedImage,
        width: Int,
        height: Int,
        type: Int,
    ): BufferedImage {
        val copy = BufferedImage(width, height, type)
        val canvas = copy.createGraphics()
        canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        if (type == BufferedImage.TYPE_INT_RGB) {
            canvas.color = Color.WHITE
            canvas.fillRect(0, 0, width, height)
        }
        canvas.drawImage(image, 0, 0, width, height, null)
        canvas.dispose()
        return copy
    }

    private fun encoded(
        image: BufferedImage,
        format: String,
    ): ByteArray = ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun picture(
        type: String,
        bytes: ByteArray,
    ) = Picture(type, Base64.getEncoder().encodeToString(bytes))
}
