package com.suarez.coder.vps.film

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The footage that belongs to a film but is not the film yet: what the video model made, and what the user made and added. */
class FilmClips(
    private val home: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** What the video model was paid for, by a name that follows from what was asked. */
    fun takesOf(film: String): File = File(folderOf(film), "takes").apply { mkdirs() }

    /** The clips that the user added, in the order they came. */
    fun of(film: String): List<File> =
        File(folderOf(film), ADDED).listFiles { f -> NAME.matches(f.name) }.orEmpty().sortedBy { numberOf(it) }

    /** Keeps what [from] holds as the next clip of [film]. Throws an [IOException] with words for the user when it is no video or too large. */
    fun add(
        film: String,
        from: InputStream,
    ): File {
        val folder = File(folderOf(film), ADDED).apply { mkdirs() }
        val part = Files.createTempFile(folder.toPath(), "new", ".part").toFile()
        try {
            part.outputStream().use { out ->
                val buffer = ByteArray(BUFFER)
                var all = 0L
                while (true) {
                    val n = from.read(buffer)
                    if (n < 0) break
                    all += n
                    if (all > MAX_BYTES) throw IOException("Bir klip en çok ${MAX_BYTES / MB} MB olabilir.")
                    out.write(buffer, 0, n)
                }
            }
            val ending = endingOf(part) ?: throw IOException("Bu dosya bir video değil. MP4, MOV ya da WebM ekle.")
            return synchronized(this) {
                if (of(film).size >= MAX_CLIPS) throw IOException("Bir filme en çok $MAX_CLIPS klip eklenebilir.")
                val next = (of(film).lastOrNull()?.let(::numberOf) ?: 0) + 1
                File(folder, "clip-$next.$ending").also { Files.move(part.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
        } finally {
            part.delete()
        }
    }

    fun remove(
        film: String,
        name: String,
    ): Boolean = NAME.matches(name) && File(folderOf(film), "$ADDED/$name").delete()

    fun delete(film: String) {
        folderOf(film).deleteRecursively()
    }

    /** Footage is large, and a film that was finished long ago has its own copy. */
    fun forgetOld() {
        val old = clock() - KEEP_MS
        home.listFiles { f -> f.isDirectory }.orEmpty().forEach { film ->
            if (film.walk().filter { it.isFile }.none { it.lastModified() > old }) film.deleteRecursively()
        }
    }

    private fun folderOf(film: String): File {
        require(FilmStore.ID.matches(film)) { "not the id of a film" }
        return File(home, film)
    }

    private fun numberOf(clip: File): Int = NAME.find(clip.name)!!.groupValues[1].toInt()

    /** The first bytes say what a file is, whatever its name was. */
    private fun endingOf(file: File): String? {
        val head = file.inputStream().use { it.readNBytes(HEAD) }
        val brand = String(head, Charsets.ISO_8859_1)
        return when {
            head.size < HEAD -> null
            brand.startsWith("ftypqt", 4) -> "mov"
            brand.startsWith("ftyp", 4) -> "mp4"
            head.take(EBML.size) == EBML -> "webm"
            else -> null
        }
    }

    companion object {
        const val MAX_CLIPS = 40
        private const val MB = 1024L * 1024L
        private const val MAX_BYTES = 200 * MB
        private const val BUFFER = 64 * 1024
        private const val HEAD = 12
        private const val ADDED = "clips"
        private const val KEEP_MS = 30L * 24 * 60 * 60 * 1000
        private val EBML = listOf(0x1A, 0x45, 0xDF, 0xA3).map { it.toByte() }
        private val NAME = Regex("clip-(\\d{1,4})\\.(mp4|mov|webm)")
    }
}
