package com.suarez.coder.vps.llm

import org.json.JSONArray
import org.json.JSONObject

/** A picture the user attached, as the client prepared it. */
data class Picture(
    val mime: String,
    /** The file in base64. */
    val data: String,
) {
    /** Without the file, so that no log ever holds the user's picture. */
    override fun toString(): String = "Picture($mime, ${data.length} characters)"

    companion object {
        /** As many as the phone lets the user attach. */
        const val MAX_PER_MESSAGE = 10
        private const val MAX_CHARS = 5_000_000
        private val TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")
        private val BASE64 = Regex("[A-Za-z0-9+/]+={0,2}")

        /** The usable pictures of a request's `images`. */
        fun listFrom(images: JSONArray?): List<Picture> =
            (0 until (images?.length() ?: 0))
                .mapNotNull { images!!.optJSONObject(it) }
                .map { Picture(it.optString("mime").trim().lowercase(), it.optString("data").trim()) }
                .filter { it.mime in TYPES && it.data.length <= MAX_CHARS && BASE64.matches(it.data) }
                .take(MAX_PER_MESSAGE)
    }
}

/** What the user says in one message. */
data class UserMessage(
    val text: String,
    val pictures: List<Picture> = emptyList(),
) {
    /** The content of an OpenAI-shaped message: the text alone, or a list of parts when there are pictures. */
    fun content(): Any {
        if (pictures.isEmpty()) return text
        val parts = JSONArray().put(JSONObject().put("type", "text").put("text", text))
        pictures.forEach { parts.put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:${it.mime};base64,${it.data}"))) }
        return parts
    }
}

/** Finds the pictures in the runner's OpenAI-shaped messages. */
internal object PictureParts {
    /** What a picture counts in an estimate, about 1,600 tokens. Its base64 text is a hundred times longer than what a model reads of it. */
    const val ESTIMATED_CHARS = 5_600L
    private const val DATA_PREFIX = "data:image/"

    /** Stands for a picture when a model that cannot see has to step in for one that can. */
    private const val UNSEEN = "[A picture was attached here that you cannot see.]"

    fun isPicture(text: String): Boolean = text.startsWith(DATA_PREFIX)

    /** The picture in one [part] of a message, or null when the part is something else. */
    fun pictureIn(part: JSONObject): Picture? {
        val url = part.optJSONObject("image_url")?.optString("url")?.takeIf(::isPicture) ?: return null
        val data = url.substringAfter(";base64,", missingDelimiterValue = "")
        return if (data.isEmpty()) null else Picture(url.substring("data:".length).substringBefore(';'), data)
    }

    private fun urlsIn(message: JSONObject): List<String> {
        val parts = message.optJSONArray("content") ?: return emptyList()
        return (0 until parts.length()).mapNotNull { parts.optJSONObject(it)?.optJSONObject("image_url")?.optString("url") }.filter(::isPicture)
    }

    /** The characters of the pictures in [message], as they are sent. */
    fun charsIn(message: JSONObject): Long = urlsIn(message).sumOf { it.length.toLong() }

    /** Length of [message] as text, with every picture counted as [ESTIMATED_CHARS]. */
    fun lengthOf(message: JSONObject): Long {
        val urls = urlsIn(message)
        return message.toString().length - urls.sumOf { it.length.toLong() } + urls.size * ESTIMATED_CHARS
    }

    fun isPictured(message: JSONObject): Boolean = urlsIn(message).isNotEmpty()

    /** Takes a message apart again. */
    fun read(message: JSONObject): UserMessage {
        val content = message.optJSONArray("content") ?: return UserMessage(message.optString("content"))
        val parts = (0 until content.length()).mapNotNull { content.optJSONObject(it) }
        return UserMessage(parts.map { it.optString("text") }.filter { it.isNotBlank() }.joinToString("\n\n"), parts.mapNotNull(::pictureIn))
    }

    /** [message] with [words] in the place of its pictures, for a model that cannot see. The very same message when it has none. */
    fun inWords(
        message: JSONObject,
        words: String = UNSEEN,
    ): JSONObject {
        if (!isPictured(message)) return message
        val copy = JSONObject()
        message.keys().forEach { copy.put(it, message.get(it)) }
        return copy.put("content", read(message).text + "\n\n" + words)
    }
}
