package com.suarez.coder.vps.film

import org.json.JSONObject

/** What the user chose for a film beside the words of the message. What stays open, the model decides. */
data class FilmSpec(
    /** 0 leaves the shape to the model. */
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = DEFAULT_FPS,
    /** About how long it should be; 0 leaves that to the model. */
    val seconds: Int = 0,
    val sound: Sound = Sound.AUTO,
    /** The language of the narrator and of the text on the screen. */
    val lang: String = "tr",
    /** The version of the film to go on from; 0 for the newest. */
    val from: Int = 0,
    /** Set when the picture is to be real-looking footage: how sharp it is. Null for a film that is drawn. */
    val footage: VideoModel.Quality? = null,
    /** The user makes the clips in Google Flow and gives them to the film. */
    val isFilmedByUser: Boolean = false,
) {
    enum class Sound { AUTO, NONE, MUSIC, VOICE }

    /** For the `film` command, which checks the film against it. */
    fun toJson(): JSONObject =
        JSONObject()
            .put("width", width)
            .put("height", height)
            .put("fps", fps)
            .put("seconds", seconds)
            .put("sound", sound.name.lowercase())
            .put("lang", lang)

    /** For the model; blank when the user left everything open. */
    fun describe(): String =
        listOfNotNull(
            if (width > 0) "$width x $height" else null,
            if (seconds > 0) "about $seconds seconds" else null,
            when (sound) {
                Sound.AUTO -> null
                Sound.NONE -> "silent"
                Sound.MUSIC -> "with music and sound effects, no narrator"
                Sound.VOICE -> "with a narrator, music under the voice"
            },
        ).let { if (it.isEmpty()) "" else "[studio] The user chose: ${it.joinToString(", ")}." }
            .plus(if (footage != null) "\n" + FilmPrompt.footage(FilmCamera.secondsOf(this)) else if (isFilmedByUser) "\n" + FilmPrompt.FLOW else "")
            .trim()

    companion object {
        const val DEFAULT_FPS = 30
        private const val MAX_SECONDS = 180
        private const val MIN_SIDE = 256
        private const val MAX_SIDE = 2160
        private val RATES = setOf(24, 25, 30, 60)
        private val LANG = Regex("[a-z]{2}")

        /** Null when the job makes no film. */
        fun fromJson(o: JSONObject?): FilmSpec? {
            if (o == null) return null
            val width = even(o.optInt("width"))
            val height = even(o.optInt("height"))
            val isSized = width > 0 && height > 0
            val footage = o.optJSONObject("footage")
            val isFilmedByUser = footage?.optString("by") == "user"
            val isFootage = footage != null && !isFilmedByUser
            return FilmSpec(
                width = if (isSized) width else 0,
                height = if (isSized) height else 0,
                fps = o.optInt("fps").takeIf { it in RATES } ?: if (footage != null) VideoModel.FPS else DEFAULT_FPS,
                seconds = o.optInt("seconds").coerceIn(0, MAX_SECONDS),
                sound = Sound.entries.firstOrNull { it.name.equals(o.optString("sound").trim(), ignoreCase = true) } ?: Sound.AUTO,
                lang = o.optString("lang").trim().lowercase().takeIf { LANG.matches(it) } ?: "tr",
                from = o.optInt("from").coerceAtLeast(0),
                footage = if (isFootage) VideoModel.Quality.of(footage!!.optString("resolution")) else null,
                isFilmedByUser = isFilmedByUser,
            )
        }

        /** Video has no odd sizes. */
        private fun even(side: Int): Int = if (side <= 0) 0 else side.coerceIn(MIN_SIDE, MAX_SIDE) / 2 * 2
    }
}
