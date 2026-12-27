package com.suarez.coder.vps.film

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Films what looks real. The video model makes clips of a few seconds, so a longer scene is a chain of them: each one begins
 * with the last frame of the one before, and together they are one file in the film.
 */
internal class FilmCamera(
    private val folder: File,
    private val wish: FilmSpec,
    private val model: VideoModel,
    /** Clips that were paid for, kept beside the films. The same shot is not paid for again. */
    private val takes: File,
    /** Runs a `film` command in [folder] and gives its exit code and what it said. */
    private val studio: (String) -> Pair<Int, String>,
    /** Told of every clip that was paid for. */
    private val paid: (seconds: Int, usd: Double) -> Unit = { _, _ -> },
    private val progress: (done: Int, all: Int) -> Unit = { _, _ -> },
    /** Called every few seconds while clips are being made. */
    private val waiting: () -> Unit = {},
) {
    private class Shot(
        val number: Int,
        val prompt: String,
        val seconds: Int,
        /** Null goes on from the shot before. */
        val start: Start?,
    )

    /** A shot that does not go on from the one before. */
    private class Start(
        val picture: File?,
    )

    private val quality = wish.footage ?: VideoModel.Quality.GOOD

    /** The most that this message may film, with some room for shots that have to be done again. */
    private val limit = secondsOf(wish)
    private val used = AtomicInteger(0)

    fun use(args: JSONObject): String {
        val name = args.optString("name").trim().lowercase(Locale.ROOT).replace(STRANGE, "-").trim('-').ifEmpty { "scene" }.take(MAX_NAME)
        val look = args.optString("look").trim()
        val shots = shotsIn(args.optJSONArray("shots") ?: runCatching { JSONArray(args.optString("shots")) }.getOrDefault(JSONArray()))
        val whole = shots.sumOf { it.seconds }
        val chains = chainsOf(shots)
        val done = AtomicInteger(0)
        progress(0, shots.size)

        // Chains are filmed side by side, and the count must not go back on the screen of the user.
        fun shotDone() = synchronized(done) { progress(done.incrementAndGet(), shots.size) }
        val filmed =
            runBlocking {
                val room = Semaphore(MAX_AT_ONCE)
                coroutineScope {
                    val alive =
                        launch {
                            while (isActive) {
                                waiting()
                                delay(SIGN_OF_LIFE_MS)
                            }
                        }
                    // What fails in one chain must not take the clips of the others with it, for they are paid for.
                    chains.map { chain ->
                        async {
                            try {
                                Result.success(room.withPermit { runInterruptible(Dispatchers.IO) { filmChain(chain, look) { shotDone() } } })
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: IOException) {
                                Result.failure(e)
                            }
                        }
                    }.awaitAll().also { alive.cancel() }
                }
            }
        filmed.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { problem ->
            if (problem is VideoModel.NoAccess) throw problem
            throw IOException("${problem.message}\n${done.get()} of ${shots.size} shots are filmed and kept. Call $NAME again with all shots; the ones you leave as they are cost nothing.")
        }
        val clips = filmed.flatMap { it.getOrThrow() }
        val cuts = chains.runningFold(0) { at, chain -> at + chain.size }.dropLast(1).drop(1)
        val target = "assets/footage/$name"
        val (code, said) = studio("film join ${clips.joinToString(" ") { "'${it.path}'" }} -o $target" + if (cuts.isEmpty()) "" else " --cuts ${cuts.joinToString(",") { "${it + 1}" }}")
        if (code != 0) throw IOException("The shots are there but could not be joined: ${said.trim().takeLast(MAX_SAID)}")
        return "${said.trim()}\nFilmed $whole s of ${quality.id} footage. ${left()} s may still be filmed for this message; a shot that you ask for unchanged is not paid for again, and one that you change is filmed anew with all that go on from it."
    }

    private fun left() = (limit - used.get()).coerceAtLeast(0)

    private fun shotsIn(list: JSONArray): List<Shot> {
        if (list.length() == 0) throw IOException("shots is empty. Give a list of shots, each with prompt and seconds.")
        return (0 until list.length()).map { i ->
            val shot = list.optJSONObject(i) ?: throw IOException("Shot ${i + 1} is no object with prompt and seconds.")
            val prompt = PROMPT_NAMES.firstNotNullOfOrNull { shot.optString(it).trim().ifEmpty { null } } ?: throw IOException("Shot ${i + 1} has no prompt.")
            val start = shot.optString("start").trim()
            Shot(i + 1, prompt, shot.optDouble("seconds", shot.optDouble("duration", DEFAULT_SECONDS)).roundToInt().coerceIn(VideoModel.MIN_SECONDS, VideoModel.MAX_SECONDS), startOf(start, i))
        }
    }

    private fun startOf(
        start: String,
        at: Int,
    ): Start? =
        when {
            start.equals("cut", ignoreCase = true) -> Start(null)
            start.isEmpty() || start.equals("continue", ignoreCase = true) -> if (at == 0) Start(null) else null
            else -> {
                val picture = File(folder, start).canonicalFile
                if (!picture.path.startsWith(folder.canonicalPath + File.separator) || !picture.isFile || picture.extension.lowercase() !in PICTURES) {
                    throw IOException("Shot ${at + 1}: start is \"continue\", \"cut\" or a jpg or png of the film, and $start is none of them.")
                }
                Start(picture)
            }
        }

    private fun chainsOf(shots: List<Shot>): List<List<Shot>> =
        shots.fold(mutableListOf<MutableList<Shot>>()) { chains, shot ->
            if (shot.start != null) chains += mutableListOf(shot) else chains.last() += shot
            chains
        }

    private fun filmChain(
        chain: List<Shot>,
        look: String,
        onShot: () -> Unit,
    ): List<File> {
        var first = chain.first().start?.picture
        return chain.mapIndexed { i, shot ->
            val clip = clipOf(shot, look, first, goesOn = i > 0)
            onShot()
            if (i < chain.lastIndex) first = lastFrameOf(clip)
            clip
        }
    }

    private fun clipOf(
        shot: Shot,
        look: String,
        first: File?,
        goesOn: Boolean,
    ): File {
        val words =
            listOfNotNull(
                if (goesOn) "The attached picture is the first frame. The film goes on from exactly this frame in the same movement." else first?.let { "The attached picture is the first frame of the shot." },
                shot.prompt,
                look.takeIf { it.isNotEmpty() }?.let { "Always the same: $it" },
                ONE_SHOT,
            ).joinToString("\n")
        val take = VideoModel.Take(words, shot.seconds, isTall = wish.height > wish.width, quality, first)
        val clip = File(takes, "${nameOf(take)}.mp4")
        if (clip.isFile) return clip.also { it.setLastModified(System.currentTimeMillis()) }
        val all = used.addAndGet(shot.seconds)
        if (all > limit) {
            used.addAndGet(-shot.seconds)
            throw IOException("That is more than the $limit s of footage that the user pays for in this message; ${left()} s are left. Finish the film with what is filmed, with fewer or shorter shots.")
        }
        try {
            model.film(take, clip)
        } catch (e: Exception) {
            used.addAndGet(-shot.seconds)
            if (e is IOException && e !is VideoModel.NoAccess) throw IOException("Shot ${shot.number}: ${e.message}", e)
            throw e
        }
        paid(shot.seconds, shot.seconds * quality.usdPerSecond)
        return clip
    }

    private fun lastFrameOf(clip: File): File {
        val frame = File(clip.path.removeSuffix(".mp4") + ".png")
        if (!frame.isFile) {
            val (code, said) = studio("film lastframe '${clip.path}' -o '${frame.path}'")
            if (code != 0 || !frame.isFile) throw IOException("The last frame of a shot could not be read: ${said.trim().takeLast(MAX_SAID)}")
        }
        return frame
    }

    /** The same words, length and first frame make the same clip. */
    private fun nameOf(take: VideoModel.Take): String {
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("${VideoModel.MODEL}|${take.quality.id}|${take.isTall}|${take.seconds}|${take.prompt}|".toByteArray())
        take.first?.let { hash.update(it.readBytes()) }
        return hash.digest().take(HASH_BYTES).joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val NAME = "shoot_footage"

        /** The binding with the key of the video model. */
        const val ROLE = "footage"
        const val DESCRIPTION =
            "Films real-looking footage with a video model and puts it into assets/footage/NAME.mp4, with its own sound in NAME.mp3. Shots follow each other without a seam: each begins with the last frame of the one before. " +
                "Every second costs the user money, so plan all shots first and film them in one call."
        private const val ONE_SHOT = "One single continuous shot without cuts. No text, captions or logos in the picture. No spoken words and no music, only the sounds of the scene."
        private const val DEFAULT_SECONDS = 8.0

        /** For a film whose length the user left open. */
        private const val OPEN_SECONDS = 30
        private const val ROOM = 1.25
        private const val MAX_AT_ONCE = 3
        private const val MAX_NAME = 40
        private const val SIGN_OF_LIFE_MS = 5_000L
        private const val MAX_SAID = 600
        private const val HASH_BYTES = 12
        private val STRANGE = Regex("[^a-z0-9]+")

        /** Models write some of these in place of the first. */
        private val PROMPT_NAMES = listOf("prompt", "description", "text")
        private val PICTURES = setOf("jpg", "jpeg", "png")

        /** The most seconds that one message for [wish] may film. */
        fun secondsOf(wish: FilmSpec): Int = Math.ceil((if (wish.seconds > 0) wish.seconds else OPEN_SECONDS) * ROOM).toInt()

        /** The most that they cost. */
        fun usdOf(wish: FilmSpec): Double = wish.footage?.let { secondsOf(wish) * it.usdPerSecond } ?: 0.0
    }
}
