package com.suarez.coder.vps.film

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The finished films, each with its versions. The id of a film is the one of the chat that made it. */
class FilmStore(
    private val home: File,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    data class Version(
        val n: Int,
        val seconds: Double,
        val bytes: Long,
        val hasSound: Boolean,
        /** The git tree with the files it was made from. */
        val tree: String,
        val atMs: Long,
        /** What the user had asked for. */
        val wish: String,
        val jobId: String,
        val costUsd: Double,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("n", n)
                .put("seconds", seconds)
                .put("bytes", bytes)
                .put("hasSound", hasSound)
                .put("tree", tree)
                .put("atMs", atMs)
                .put("wish", wish)
                .put("jobId", jobId)
                .put("costUsd", costUsd)
    }

    data class Film(
        val id: String,
        val title: String,
        val width: Int,
        val height: Int,
        val createdAtMs: Long,
        /** Oldest first. */
        val versions: List<Version>,
    ) {
        val newest: Version? get() = versions.lastOrNull()

        fun toJson(): JSONObject =
            JSONObject()
                .put("id", id)
                .put("title", title)
                .put("width", width)
                .put("height", height)
                .put("createdAtMs", createdAtMs)
                .put("updatedAtMs", newest?.atMs ?: createdAtMs)
                .put("versions", JSONArray(versions.map { it.toJson() }))
    }

    /** Newest first. */
    fun films(): List<Film> = home.listFiles { f -> f.isDirectory }.orEmpty().mapNotNull { film(it.name) }.sortedByDescending { it.newest?.atMs ?: it.createdAtMs }

    fun film(id: String): Film? {
        if (!ID.matches(id)) return null
        val o = runCatching { JSONObject(File(home, "$id/$ABOUT").readText()) }.getOrNull() ?: return null
        val list = o.optJSONArray("versions") ?: JSONArray()
        val versions =
            (0 until list.length()).mapNotNull { list.optJSONObject(it) }.map {
                Version(
                    n = it.optInt("n"),
                    seconds = it.optDouble("seconds", 0.0),
                    bytes = it.optLong("bytes"),
                    hasSound = it.optBoolean("hasSound"),
                    tree = it.optString("tree"),
                    atMs = it.optLong("atMs"),
                    wish = it.optString("wish"),
                    jobId = it.optString("jobId"),
                    costUsd = it.optDouble("costUsd", 0.0),
                )
            }
        return Film(id, o.optString("title"), o.optInt("width"), o.optInt("height"), o.optLong("createdAtMs"), versions)
    }

    /** Keeps the film that `film render` left in [folder] as the next version of [id]. */
    @Synchronized
    fun publish(
        id: String,
        folder: File,
        tree: String,
        wish: String,
        jobId: String,
        costUsd: Double,
    ): Film {
        require(ID.matches(id)) { "not the id of a film" }
        val made = JSONObject(File(folder, "film.json").readText())
        val before = film(id)
        val n = (before?.newest?.n ?: 0) + 1
        val dir = File(home, id).apply { mkdirs() }
        move(File(folder, "film.mp4"), File(dir, "v$n.mp4"))
        File(folder, "poster.jpg").takeIf { it.isFile }?.let { move(it, File(dir, "v$n.jpg")) }
        val version = Version(n, made.optDouble("seconds", 0.0), made.optLong("bytes"), made.optBoolean("hasSound"), tree, clock(), wish.trim().take(MAX_WISH), jobId, costUsd)
        val all = before?.versions.orEmpty() + version
        all.dropLast(MAX_VERSIONS).forEach { old -> fileNames(old.n).forEach { File(dir, it).delete() } }
        val film =
            Film(
                id = id,
                title = made.optString("title").ifBlank { before?.title.orEmpty() }.ifBlank { wish.trim().lineSequence().first().take(MAX_TITLE) },
                width = made.optInt("width"),
                height = made.optInt("height"),
                createdAtMs = before?.createdAtMs ?: version.atMs,
                versions = all.takeLast(MAX_VERSIONS),
            )
        val next = File(dir, "$ABOUT.new").apply { writeText(film.toJson().toString()) }
        move(next, File(dir, ABOUT))
        return film
    }

    /** The file [name] of a film, such as `3.mp4` or `3.jpg`. */
    fun file(
        id: String,
        name: String,
    ): File? = if (ID.matches(id) && FILE.matches(name)) File(home, "$id/v$name").takeIf { it.isFile } else null

    @Synchronized
    fun delete(id: String): Boolean = ID.matches(id) && File(home, id).let { it.isDirectory && it.deleteRecursively() }

    private fun fileNames(n: Int) = listOf("v$n.mp4", "v$n.jpg")

    private fun move(
        from: File,
        to: File,
    ) {
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    internal companion object {
        const val ABOUT = "film.json"

        /** A film has some megabytes, and the machine is not large. */
        const val MAX_VERSIONS = 8
        const val MAX_WISH = 600
        const val MAX_TITLE = 60
        val ID = Regex("[A-Za-z0-9_-]{1,64}")
        val FILE = Regex("\\d{1,4}\\.(mp4|jpg)")
    }
}
