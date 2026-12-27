package com.suarez.coder.vps.film

import com.suarez.coder.llm.Http
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/**
 * Google's video model through the Gemini API: words, and the picture to begin with, become a clip with sound.
 * https://ai.google.dev/gemini-api/docs/omni, read on 2026-12-27.
 */
class VideoModel(
    base: String,
    private val key: String,
    client: OkHttpClient = Http.client,
    private val sleep: (Long) -> Unit = Thread::sleep,
) {
    /** How sharp the clips are, and what a second of them costs. The prices are those of the page of Google on the same day. */
    enum class Quality(
        val id: String,
        val usdPerSecond: Double,
        /** Larger clips do not come within the answer. */
        val isByAddress: Boolean,
    ) {
        DRAFT("360p", 0.0232, false),
        GOOD("720p", 0.0695, true),
        BEST("1080p", 0.1043, true),
        ;

        companion object {
            fun of(id: String): Quality = entries.firstOrNull { it.id == id.trim().lowercase() } ?: GOOD
        }
    }

    /** What to film. [first] is the picture that the clip begins with. */
    class Take(
        val prompt: String,
        val seconds: Int,
        val isTall: Boolean,
        val quality: Quality,
        val first: File?,
    )

    /** The account cannot be used, whatever is asked of it. [message] is for the user. */
    class NoAccess(
        message: String,
    ) : IOException(message)

    /** Only the host counts: the address of a provider often ends in the path of its chat models. */
    private val api = base.toHttpUrl().resolve("/")!!
    private val client = client.newBuilder().callTimeout(CLIP_MIN, TimeUnit.MINUTES).readTimeout(CLIP_MIN, TimeUnit.MINUTES).build()

    /** Throws [NoAccess] when the key is no good. It costs nothing, so a job asks before its first step. */
    fun checkKey() {
        try {
            send(ask("v1beta/models/$MODEL")).use { if (!it.isSuccessful) throw whyNot(it) }
        } catch (e: NoAccess) {
            throw e
        } catch (_: IOException) {
            // The clips themselves will tell whether Google can be reached.
        }
    }

    /** Films [take] into [target]. Throws an [IOException] that says what the model has to change, or that it cannot go on. */
    fun film(
        take: Take,
        target: File,
    ) {
        val body = bodyOf(take).toString()
        var tries = 0
        while (true) {
            val pause =
                send(ask("v1beta/interactions").post(body.toRequestBody(JSON))).use { answer ->
                    if (answer.isSuccessful) {
                        save(clipIn(JSONObject(answer.body?.string().orEmpty())), target)
                        return
                    }
                    val waits = answer.header("Retry-After")?.toLongOrNull()?.times(1_000)
                    val problem = whyNot(answer)
                    if (problem is NoAccess || answer.code != 429 && answer.code < 500 || tries >= PAUSES_MS.size) throw problem
                    (waits ?: PAUSES_MS[tries]).coerceAtMost(MAX_PAUSE_MS)
                }
            tries++
            sleep(pause)
        }
    }

    private fun bodyOf(take: Take): JSONObject {
        val format =
            JSONObject()
                .put("type", "video")
                .put("aspect_ratio", if (take.isTall) "9:16" else "16:9")
                .put("resolution", take.quality.id)
                .put("duration", "${take.seconds}s")
        if (take.quality.isByAddress) format.put("delivery", "uri")
        val words = JSONObject().put("type", "text").put("text", take.prompt)
        val body = JSONObject().put("model", MODEL).put("response_format", format).put("store", take.quality.isByAddress)
        if (take.first == null) return body.put("input", JSONArray().put(words))
        val picture =
            JSONObject()
                .put("type", "image")
                .put("data", Base64.getEncoder().encodeToString(take.first.readBytes()))
                .put("mime_type", if (take.first.extension == "png") "image/png" else "image/jpeg")
        // Without the task the model may take the picture for a mere example of the look.
        return body
            .put("input", JSONArray().put(picture).put(words))
            .put("generation_config", JSONObject().put("video_config", JSONObject().put("task", "image_to_video")))
    }

    private fun clipIn(answer: JSONObject): JSONObject {
        val said = StringBuilder()
        val steps = answer.optJSONArray("steps") ?: JSONArray()
        for (step in steps.objects().filter { it.optString("type") == "model_output" }) {
            for (part in step.optJSONArray("content")?.objects().orEmpty()) {
                if (part.optString("type") == "video") return part
                said.append(part.optString("text"))
            }
        }
        val why = said.toString().ifBlank { answer.optJSONObject("error")?.optString("message").orEmpty() }.ifBlank { "status ${answer.optString("status", "unknown")}" }
        throw IOException("The video model gave no clip: ${why.take(MAX_WHY)}. It refuses real people, brands and violence. Describe the shot in another way.")
    }

    private fun save(
        clip: JSONObject,
        target: File,
    ) {
        val part = File(target.path + ".part").apply { parentFile.mkdirs() }
        val data = clip.optString("data")
        if (data.isNotEmpty()) {
            part.writeBytes(Base64.getDecoder().decode(data))
        } else {
            val file = FILE_ID.find(clip.optString("uri"))?.groupValues?.get(1) ?: throw IOException("The video model gave a clip without an address.")
            waitFor(file)
            send(ask("v1beta/files/$file:download", "alt" to "media")).use { answer ->
                if (!answer.isSuccessful) throw whyNot(answer)
                answer.body!!.byteStream().use { from -> part.outputStream().use(from::copyTo) }
            }
        }
        if (!part.renameTo(target)) throw IOException("The clip could not be kept.")
    }

    private fun waitFor(file: String) {
        repeat(MAX_LOOKS) {
            val state =
                send(ask("v1beta/files/$file")).use { answer ->
                    if (!answer.isSuccessful) throw whyNot(answer)
                    JSONObject(answer.body?.string().orEmpty()).optString("state")
                }
            if (state == "ACTIVE") return
            if (state == "FAILED") throw IOException("The video model could not finish the clip. Try the shot again.")
            sleep(LOOK_MS)
        }
        throw IOException("The clip did not become ready in time. Try the shot again.")
    }

    /** A clip takes minutes. When the job is stopped, the thread is interrupted, and the call must not go on without it. */
    private fun send(request: Request.Builder): Response {
        val call = client.newCall(request.build())
        val answer = CompletableFuture<Response>()
        call.enqueue(
            object : Callback {
                override fun onFailure(
                    call: Call,
                    e: IOException,
                ) {
                    answer.completeExceptionally(e)
                }

                override fun onResponse(
                    call: Call,
                    response: Response,
                ) {
                    if (!answer.complete(response)) response.close()
                }
            },
        )
        return try {
            answer.get()
        } catch (e: InterruptedException) {
            answer.cancel(true)
            call.cancel()
            throw e
        } catch (e: ExecutionException) {
            throw IOException("Google could not be reached: ${e.cause?.message ?: e.cause?.javaClass?.simpleName}", e.cause)
        }
    }

    private fun ask(
        path: String,
        vararg query: Pair<String, String>,
    ): Request.Builder {
        val url: HttpUrl = api.newBuilder().addPathSegments(path).apply { query.forEach { (name, value) -> addQueryParameter(name, value) } }.build()
        return Request.Builder().url(url).header("x-goog-api-key", key)
    }

    private fun whyNot(answer: Response): IOException {
        val text = answer.body?.string().orEmpty()
        val error = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
        val said = (error?.optString("message")?.takeIf { it.isNotBlank() } ?: text).replace(key, "[key]").replace(SPACE, " ").trim().take(MAX_WHY)
        return when {
            UNPAID.containsMatchIn(said) -> NoAccess("Bu Gemini anahtarında ödeme açık değil. Google video modelini ücretsiz kullandırmıyor; Google AI Studio'da faturalandırmayı aç. ($said)")
            answer.code == 401 || answer.code == 403 || BAD_KEY.containsMatchIn(said) -> NoAccess("Google, Gemini anahtarını kabul etmedi. Ayarlar'dan yenile. ($said)")
            answer.code == 404 -> NoAccess("Bu Gemini anahtarıyla Google'ın video modeline ulaşılamıyor. ($said)")
            else -> IOException("The video model answered HTTP ${answer.code}: $said")
        }
    }

    private fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }

    companion object {
        const val MODEL = "gemini-omni-1.2-flash"
        const val HOME = "https://generativelanguage.googleapis.com"
        const val FPS = 24
        const val MIN_SECONDS = 3
        const val MAX_SECONDS = 15
        private const val CLIP_MIN = 12L
        private const val LOOK_MS = 3_000L
        private const val MAX_LOOKS = 100
        private const val MAX_WHY = 300
        private const val MAX_PAUSE_MS = 90_000L
        private val PAUSES_MS = longArrayOf(10_000, 30_000, 60_000)
        private val JSON = "application/json".toMediaType()
        private val SPACE = Regex("\\s+")

        /** Google writes the address of a file in more than one way. */
        private val FILE_ID = Regex("files/([A-Za-z0-9_-]+)")
        private val UNPAID = Regex("(?i)billing|free[ _]tier|paid tier|FreeTier")
        private val BAD_KEY = Regex("(?i)api[ _]key (not valid|expired|not found)|API_KEY_INVALID")
    }
}
