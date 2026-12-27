package com.suarez.coder.vps.film

import com.suarez.coder.vps.core.PictureFile
import com.suarez.coder.vps.llm.Picture
import org.json.JSONObject
import java.io.File
import java.util.Base64

/** The folder in which a job makes a film: what the user gives the model to work with, and what `film render` leaves there. */
internal class FilmDesk(
    private val folder: File,
) {
    /** Where the `film` command puts what it makes. */
    val out = File(folder, OUT)

    /** Puts down what the user chose and the pictures of the message. Returns what the model has to know about them. */
    fun lay(
        wish: FilmSpec,
        pictures: List<Picture>,
        clips: List<File> = emptyList(),
    ): String {
        out.mkdirs()
        File(out, "wish.json").writeText(wish.toJson().toString())
        val names = pictures.mapNotNull(::keep)
        val files = if (names.isEmpty()) "" else "[studio] The pictures of this message are files of the film now, in the order the user attached them: ${names.joinToString(", ")}."
        return listOf(wish.describe(), files, newOf(clips)).filter { it.isNotEmpty() }.joinToString("\n")
    }

    /** Copies the clips that the film does not have yet. */
    private fun newOf(clips: List<File>): String {
        val new = clips.filterNot { File(folder, "assets/clips/${it.name}").isFile }
        if (new.isEmpty()) return ""
        new.forEach { it.copyTo(File(folder, "assets/clips/${it.name}")) }
        return "[studio] The user added clips. They are files of the film now, in the order they came: ${new.joinToString(", ") { "assets/clips/${it.name}" }}."
    }

    /** Pictures of earlier messages keep their names. */
    private fun keep(picture: Picture): String? {
        val bytes = runCatching { Base64.getDecoder().decode(picture.data) }.getOrNull() ?: return null
        val type = PictureFile.typeOf(bytes) ?: return null
        val assets = File(folder, "assets").apply { mkdirs() }
        val ending = type.substringAfter('/').replace("jpeg", "jpg")
        val taken = assets.list().orEmpty().mapNotNull { NUMBERED.find(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        val file = File(assets, "user-${taken + 1}.$ending").apply { writeBytes(bytes) }
        return "assets/${file.name}" + PictureFile.sizeOf(bytes)?.let { (width, height) -> " ($width x $height)" }.orEmpty()
    }

    /** How much of the film is rendered, in percent. */
    fun progress(): Int = runCatching { File(out, "progress").readText().trim().toInt() }.getOrDefault(0).coerceIn(0, 100)

    /** What `film render` says about the film it made; null when there is none. */
    fun made(): JSONObject? = runCatching { JSONObject(File(out, "film.json").readText()) }.getOrNull()?.takeIf { File(out, "film.mp4").isFile }

    private companion object {
        const val OUT = ".tessera/tmp/film"
        val NUMBERED = Regex("""^user-(\d+)\.""")
    }
}
