package com.suarez.coder.vps.colab

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Packs plain files into a .tar.gz and takes them out again. What comes back was written on a machine that ran anything, so
 * nothing but plain files is taken from it, and the caller says for each where it goes.
 */
internal object TarGz {
    private const val BLOCK = 512
    private const val NAME = 100
    private const val LONG_NAME = 'L'
    private const val EXECUTABLE = 0b001_000_000

    fun write(
        files: Map<String, File>,
        to: File,
    ) {
        GZIPOutputStream(BufferedOutputStream(to.outputStream())).use { out ->
            for ((name, file) in files) {
                val path = name.toByteArray()
                if (path.size > NAME) out.entry("././@LongLink".toByteArray(), path.size + 1L, 0, LONG_NAME, (path + 0).inputStream())
                // The length is read once, so that a file that grows meanwhile does not break the ones behind it.
                file.inputStream().buffered().use { out.entry(path.copyOf(minOf(path.size, NAME)), file.length(), if (file.canExecute()) 0b111_101_101 else 0b110_100_100, '0', it) }
            }
            out.write(ByteArray(2 * BLOCK))
        }
    }

    /** [place] names the file for an entry, or null to leave it out. Throws when more than [maxBytes] would come out. */
    fun read(
        from: File,
        maxBytes: Long,
        place: (String) -> File?,
    ) {
        GZIPInputStream(BufferedInputStream(from.inputStream())).use { input ->
            var left = maxBytes
            var longName: String? = null
            while (true) {
                val header = input.readNBytes(BLOCK)
                if (header.size < BLOCK || header.all { it == 0.toByte() }) return
                val size = number(header, 124, 12)
                val padding = (BLOCK - size % BLOCK) % BLOCK
                left -= size
                if (size < 0 || left < 0) throw IOException("more than ${maxBytes / 1_000_000} MB")
                when (header[156].toInt().toChar()) {
                    LONG_NAME -> longName = String(input.readNBytes(size.toInt())).trimEnd('\u0000')

                    '0', '\u0000' -> {
                        val name = longName ?: text(header, 0, NAME)
                        longName = null
                        val target = place(name)
                        if (target == null) {
                            input.skipNBytes(size)
                        } else {
                            target.parentFile?.mkdirs()
                            target.outputStream().use { copy(input, it, size) }
                            if (number(header, 100, 8).toInt() and EXECUTABLE != 0) target.setExecutable(true)
                        }
                    }

                    else -> {
                        longName = null
                        input.skipNBytes(size)
                    }
                }
                input.skipNBytes(padding)
            }
        }
    }

    private fun OutputStream.entry(
        name: ByteArray,
        size: Long,
        mode: Int,
        type: Char,
        content: InputStream,
    ) {
        val header = ByteArray(BLOCK)
        name.copyInto(header)
        octal(header, 100, 8, mode.toLong())
        octal(header, 108, 8, 0)
        octal(header, 116, 8, 0)
        octal(header, 124, 12, size)
        octal(header, 136, 12, System.currentTimeMillis() / 1_000)
        header.fill(' '.code.toByte(), 148, 156)
        header[156] = type.code.toByte()
        "ustar  ".toByteArray().copyInto(header, 257)
        octal(header, 148, 7, header.sumOf { it.toInt() and 0xff }.toLong())
        write(header)
        copy(content, this, size)
        write(ByteArray(((BLOCK - size % BLOCK) % BLOCK).toInt()))
    }

    private fun copy(
        from: InputStream,
        to: OutputStream,
        size: Long,
    ) {
        val buffer = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val read = from.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            if (read < 0) throw IOException("a file ended too early")
            to.write(buffer, 0, read)
            left -= read
        }
    }

    private fun octal(
        header: ByteArray,
        at: Int,
        length: Int,
        value: Long,
    ) {
        value.toString(8).padStart(length - 1, '0').toByteArray().copyInto(header, at)
        header[at + length - 1] = 0
    }

    private fun text(
        header: ByteArray,
        at: Int,
        length: Int,
    ): String = String(header, at, length).substringBefore('\u0000')

    private fun number(
        header: ByteArray,
        at: Int,
        length: Int,
    ): Long = text(header, at, length).trim().ifEmpty { "0" }.toLongOrNull(8) ?: -1
}
