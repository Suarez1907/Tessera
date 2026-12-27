package com.suarez.coder.execution

import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.Locale

/** The films that the runner made, and what its studio has to make them with. */
data class RunnerFilms(
    /** False on a runner without the engine. */
    val isReady: Boolean,
    /** Newest first. */
    val films: List<Film>,
    val tools: List<Part>,
    val skills: List<Part>,
    /** False on an older runner, which can only draw films. */
    val hasFootage: Boolean = false,
) {
    data class Part(
        val name: String,
        val about: String,
    )

    data class Film(
        /** Also the id of the chat in which it was made. */
        val id: String,
        val title: String,
        val width: Int,
        val height: Int,
        val createdAtMs: Long,
        /** Oldest first. */
        val versions: List<Version>,
    ) {
        val newest: Version? get() = versions.lastOrNull()
        val aspect: Float get() = if (width > 0 && height > 0) width.toFloat() / height else WIDE
    }

    data class Version(
        val n: Int,
        val seconds: Double,
        val bytes: Long,
        val hasSound: Boolean,
        val atMs: Long,
        /** What the user had asked for. */
        val wish: String,
        val costUsd: Double,
    )

    companion object {
        private const val WIDE = 16f / 9

        fun fromJson(o: JSONObject) =
            RunnerFilms(
                isReady = o.optBoolean("ready"),
                films = o.optJSONArray("films").objects().mapNotNull { film(it) },
                tools = o.optJSONArray("tools").objects().map { Part(it.optString("name"), it.optString("about")) },
                skills = o.optJSONArray("skills").objects().map { Part(it.optString("name"), it.optString("about")) },
                hasFootage = o.optBoolean("footage"),
            )

        private fun film(o: JSONObject): Film? {
            val versions =
                o.optJSONArray("versions").objects().map {
                    Version(it.optInt("n"), it.optDouble("seconds", 0.0), it.optLong("bytes"), it.optBoolean("hasSound"), it.optLong("atMs"), it.optString("wish"), it.optDouble("costUsd", 0.0))
                }
            if (o.optString("id").isEmpty() || versions.isEmpty()) return null
            return Film(o.optString("id"), o.optString("title"), o.optInt("width"), o.optInt("height"), o.optLong("createdAtMs"), versions.sortedBy { it.n })
        }

        private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
    }
}

/** What the user chose for a film beside the words of the message. What stays open, Tessera decides. */
data class FilmWish(
    val shape: Shape = Shape.OPEN,
    /** About how long it should be; 0 leaves it open. */
    val seconds: Int = 0,
    val sound: Sound = Sound.OPEN,
    /** The version to go on from; 0 for the newest. */
    val from: Int = 0,
    val look: Look = Look.DRAWN,
) {
    /** What the picture is made of. */
    enum class Look(
        internal val resolution: String,
        /** What Google asks for a second of it. */
        private val usdPerSecond: Double,
    ) {
        /** Drawn and animated by code. */
        DRAWN("", 0.0),
        REAL("720p", 0.0695),
        REAL_DRAFT("360p", 0.0232),
        REAL_BEST("1080p", 0.1043),

        /** The user makes the clips in Google Flow with the credits of their membership. */
        FLOW("", 0.0),
        ;

        /** True when a video model films it, which costs money for every second. */
        val isPaid: Boolean get() = usdPerSecond > 0

        fun usdFor(seconds: Int): Double = seconds * usdPerSecond
    }

    enum class Shape(
        val width: Int,
        val height: Int,
    ) {
        OPEN(0, 0),
        WIDE(1920, 1080),
        TALL(1080, 1920),
        SQUARE(1080, 1080),
    }

    enum class Sound(
        internal val id: String,
    ) {
        OPEN("auto"),
        VOICE("voice"),
        MUSIC("music"),
        NONE("none"),
    }

    /**
     * What is paid by the second needs to know how many there are, so a length that stands in the [text] counts. A drawn film
     * reads it there itself.
     */
    fun withLengthOf(text: String): FilmWish = if (look == Look.DRAWN) this else copy(seconds = maxOf(seconds, secondsIn(text)))

    fun toJson(): JSONObject =
        JSONObject()
            .put("width", shape.width)
            .put("height", shape.height)
            .put("seconds", seconds)
            .put("sound", sound.id)
            .put("lang", "tr")
            .put("from", from)
            .apply {
                if (look == Look.FLOW) put("footage", JSONObject().put("by", "user"))
                if (look.isPaid) put("footage", JSONObject().put("resolution", look.resolution))
            }

    companion object {
        private const val MAX_SECONDS = 180

        /** A number, or a word for one, before a unit of time. */
        private val LENGTH = Regex("(?i)(\\d+(?:[.,]\\d+)?|bir buçuk|bir|yarım|iki|üç)\\s*(dakika|dk|min|saniye|sn|sec)")
        private val WORDS = mapOf("yarım" to 0.5, "bir" to 1.0, "bir buçuk" to 1.5, "iki" to 2.0, "üç" to 3.0)

        /** The length that [text] asks for, or 0. When it names several, the largest is that of the film and the others are parts of it. */
        fun secondsIn(text: String): Int =
            LENGTH.findAll(text.lowercase(Locale.forLanguageTag("tr"))).maxOfOrNull { found ->
                val (number, unit) = found.destructured
                val n = WORDS[number] ?: number.replace(',', '.').toDouble()
                (if (unit[0] == 's') n else n * 60).coerceAtMost(MAX_SECONDS.toDouble()).toInt()
            } ?: 0

        fun fromJson(o: JSONObject?): FilmWish {
            if (o == null) return FilmWish()
            return FilmWish(
                shape = Shape.entries.firstOrNull { it.width == o.optInt("width") && it.height == o.optInt("height") } ?: Shape.OPEN,
                seconds = o.optInt("seconds"),
                sound = Sound.entries.firstOrNull { it.id == o.optString("sound") } ?: Sound.OPEN,
                look = lookOf(o.optJSONObject("footage")),
            )
        }

        private fun lookOf(footage: JSONObject?): Look =
            when {
                footage == null -> Look.DRAWN
                footage.optString("by") == "user" -> Look.FLOW
                else -> Look.entries.firstOrNull { it.isPaid && it.resolution == footage.optString("resolution") } ?: Look.REAL
            }
    }
}

/** Null when this runner is too old to make films. */
suspend fun PersistentVpsRunnerClient.films(): RunnerFilms? {
    val (code, answer) = ask("GET", "/v2/films")
    return when (code) {
        in 200..299 -> RunnerFilms.fromJson(answer)
        NOT_FOUND -> null
        else -> throw PersistentVpsRunnerClient.PersistentRunnerException(code, answer.optString("error").ifBlank { "Sunucu $code döndürdü" })
    }
}

suspend fun PersistentVpsRunnerClient.deleteFilm(id: String) {
    val (code, answer) = ask("DELETE", "/v2/films/${URLEncoder.encode(id, "UTF-8")}")
    // One that is not there is as good as deleted.
    if (code !in 200..299 && code != NOT_FOUND) throw PersistentVpsRunnerClient.PersistentRunnerException(code, answer.optString("error").ifBlank { "Sunucu $code döndürdü" })
}

/** Brings the file [name] of a film, such as `3.mp4` or its picture `3.jpg`, to [target]. */
suspend fun PersistentVpsRunnerClient.fetchFilm(
    id: String,
    name: String,
    target: File,
    onPercent: (Int) -> Unit = {},
) = download("/v2/films/${URLEncoder.encode(id, "UTF-8")}/$name", target, onPercent)

/** The clips that the user added to a film, in the order they came. */
suspend fun PersistentVpsRunnerClient.clipsOf(id: String): List<String> = clipsIn(ask("GET", clipsPath(id)))

/** Adds [clip] as the next one and returns the names of all. */
suspend fun PersistentVpsRunnerClient.addClip(
    id: String,
    clip: RequestBody,
): List<String> = clipsIn(upload(clipsPath(id), clip))

suspend fun PersistentVpsRunnerClient.removeClip(
    id: String,
    name: String,
) {
    ask("DELETE", "${clipsPath(id)}/$name")
}

private fun clipsPath(id: String) = "/v2/films/${URLEncoder.encode(id, "UTF-8")}/clips"

private fun clipsIn(answer: Pair<Int, JSONObject>): List<String> {
    val (code, said) = answer
    if (code !in 200..299) throw PersistentVpsRunnerClient.PersistentRunnerException(code, said.optString("error").ifBlank { "Sunucu $code döndürdü" })
    val clips = said.optJSONArray("clips") ?: JSONArray()
    return (0 until clips.length()).map { clips.getJSONObject(it).getString("name") }
}

private const val NOT_FOUND = 404
