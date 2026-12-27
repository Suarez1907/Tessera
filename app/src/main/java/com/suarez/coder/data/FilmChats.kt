package com.suarez.coder.data

import com.suarez.coder.execution.FilmWish
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** What was said about one film. The films themselves are on the runner. */
data class FilmChat(
    /** The runner calls the film by it. */
    val id: String,
    val wish: FilmWish,
    /** Oldest first. */
    val talk: List<Line>,
    /** The job on the runner that works on it now, or empty. */
    val job: String = "",
    /** The key of the model that worked on it last, or empty. */
    val model: String = "",
    val atMs: Long = System.currentTimeMillis(),
) {
    data class Line(
        val fromUser: Boolean,
        val text: String,
        /** The version of the film that came with it, or 0. */
        val version: Int = 0,
        /** The files of the pictures that went along. */
        val pictures: List<String> = emptyList(),
        /** The version the change was asked for, or 0 for the newest. */
        val from: Int = 0,
        /** Something went wrong, and this says what. */
        val isProblem: Boolean = false,
    )

    /** A name until the film has its own. */
    val title: String get() = talk.firstOrNull { it.fromUser }?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(MAX_TITLE) ?: "Yeni film"

    internal fun toJson(): JSONObject =
        JSONObject()
            .put("id", id)
            .put("wish", wish.toJson())
            .put("job", job)
            .put("model", model)
            .put("atMs", atMs)
            .put(
                "talk",
                JSONArray(
                    talk.map {
                        JSONObject().put("fromUser", it.fromUser).put("text", it.text).put("version", it.version).put("pictures", JSONArray(it.pictures)).put("from", it.from).put("isProblem", it.isProblem)
                    },
                ),
            )

    internal companion object {
        private const val MAX_TITLE = 60

        fun fromJson(o: JSONObject): FilmChat {
            val talk = o.optJSONArray("talk") ?: JSONArray()
            return FilmChat(
                id = o.getString("id"),
                wish = FilmWish.fromJson(o.optJSONObject("wish")),
                talk =
                    (0 until talk.length()).mapNotNull { talk.optJSONObject(it) }.map {
                        Line(it.optBoolean("fromUser"), it.optString("text"), it.optInt("version"), picturesOf(it), it.optInt("from"), it.optBoolean("isProblem"))
                    },
                job = o.optString("job"),
                model = o.optString("model"),
                atMs = o.optLong("atMs"),
            )
        }

        /** The first version of the Video tab kept only their number here. */
        private fun picturesOf(line: JSONObject): List<String> = line.optJSONArray("pictures")?.let { all -> (0 until all.length()).map { all.getString(it) } }.orEmpty()
    }
}

/** Keeps the [FilmChat]s in [file]. Not for several threads at once. */
class FilmChats(
    private val file: File,
) {
    /** Newest first. What cannot be read is as if it were not there. */
    fun load(): List<FilmChat> =
        runCatching {
            val all = JSONArray(file.readText())
            (0 until all.length()).mapNotNull { i -> runCatching { FilmChat.fromJson(all.getJSONObject(i)) }.getOrNull() }
        }.getOrDefault(emptyList()).sortedByDescending { it.atMs }

    fun save(chats: List<FilmChat>) {
        val next = File(file.path + ".next")
        file.parentFile?.mkdirs()
        next.writeText(JSONArray(chats.sortedByDescending { it.atMs }.take(MAX_CHATS).map { it.toJson() }).toString())
        next.renameTo(file)
    }

    private companion object {
        const val MAX_CHATS = 200
    }
}
