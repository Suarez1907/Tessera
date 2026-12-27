package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.data.FilmChat
import com.suarez.coder.data.FilmChats
import com.suarez.coder.execution.FilmWish
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.execution.RunnerFilms
import com.suarez.coder.execution.addClip
import com.suarez.coder.execution.clipsOf
import com.suarez.coder.execution.deleteFilm
import com.suarez.coder.execution.fetchFilm
import com.suarez.coder.execution.films
import com.suarez.coder.execution.removeClip
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.RequestBody
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A film as the Video tab shows it: what was said about it here, and what the runner has of it. */
data class FilmItem(
    val id: String,
    val title: String,
    val chat: FilmChat?,
    val film: RunnerFilms.Film?,
    val atMs: Long,
)

/** How far the work on a film is. */
data class FilmWork(
    val step: String,
    /** Of the rendering; -1 before it. */
    val percent: Int = -1,
    /** `jobId/number` of the picture with the latest frames, or empty. */
    val frames: String = "",
    val sinceMs: Long,
)

/** Makes films out of words on the runner, and keeps what was said about each. */
class FilmController(
    private val scope: CoroutineScope,
    /** Null while no runner is set up. */
    private val client: () -> PersistentVpsRunnerClient?,
    /** A job of the user's models for this message. */
    private val request: (PersistentVpsRunnerClient.Conversation, FilmWish) -> PersistentVpsRunnerClient.CreateJobRequest,
    val models: FilmModels,
    private val store: FilmChats,
    /** False while the user has no key for the model that films real-looking pictures. */
    val canFilm: () -> Boolean = { false },
    /** For the files of the films that were looked at. */
    private val cache: File,
    /** Told when a film got a new version: its title and what Tessera says about it. */
    private val onReady: (String, String) -> Unit = { _, _ -> },
    private val now: () -> Long = System::currentTimeMillis,
) {
    var chats by mutableStateOf(store.load())
        private set

    /** Null until the runner has told. */
    var there by mutableStateOf<RunnerFilms?>(null)
        private set

    /** Why nothing is known or did not work, for the user. */
    var problem by mutableStateOf<String?>(null)
        private set
    var isBusy by mutableStateOf(false)
        private set

    /** The film on screen, or null while all of them are shown. */
    var open by mutableStateOf<String?>(null)
    private val works = mutableStateMapOf<String, FilmWork>()
    private val watched = HashMap<String, Job>()
    private val clips = mutableStateMapOf<String, List<String>>()

    /** How many clips of a film are still on their way to the runner. */
    private val clipsUnderway = mutableStateMapOf<String, Int>()
    private val clipTrouble = mutableStateMapOf<String, String>()

    val items: List<FilmItem>
        get() {
            val here = chats.associateBy { it.id }
            val made = there?.films.orEmpty().associateBy { it.id }
            return (here.keys + made.keys)
                .map { id ->
                    val film = made[id]
                    val chat = here[id]
                    FilmItem(id, film?.title?.ifBlank { null } ?: chat?.title ?: "Film", chat, film, maxOf(chat?.atMs ?: 0, film?.newest?.atMs ?: 0))
                }.sortedByDescending { it.atMs }
        }

    fun item(id: String): FilmItem? = items.firstOrNull { it.id == id }

    fun workOn(id: String): FilmWork? = works[id]

    /** Asks the runner what is there, and goes on watching what it was working on. */
    fun refresh() {
        chats.filter { it.job.isNotEmpty() }.forEach { watch(it.id, it.job) }
        isBusy = true
        scope.launch {
            look()
            isBusy = false
        }
    }

    private suspend fun look() {
        val runner = client() ?: return tellNoRunner()
        runCatchingCancellable { withContext(Dispatchers.IO) { runner.films() } }
            .onSuccess {
                there = it
                problem =
                    when {
                        it == null -> "Sunucudaki Tessera sürümü film yapmayı henüz bilmiyor. Sunucuyu güncellemek gerekiyor."
                        !it.isReady -> "Sunucuda film stüdyosu kurulu değil."
                        else -> null
                    }
            }.onFailure { problem = "Sunucuya ulaşılamadı: ${it.message?.take(MAX_ERROR).orEmpty()}" }
    }

    private fun tellNoRunner() {
        problem = "Sunucu bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin."
    }

    /** Starts a new film and opens it. */
    fun make(
        text: String,
        wish: FilmWish,
        pictures: List<String> = emptyList(),
    ) {
        val id = "film-" + UUID.randomUUID().toString().take(ID_LENGTH)
        keep(FilmChat(id, wish, emptyList(), atMs = now()))
        open = id
        say(id, text, pictures)
    }

    /** Says something about the film [id]. While it is worked on, the message goes to that work; otherwise it starts some. */
    fun say(
        id: String,
        text: String,
        pictures: List<String> = emptyList(),
        /** The version to go on from; 0 for the newest. */
        from: Int = 0,
    ) {
        val message = text.trim()
        if (message.isEmpty()) return
        change(id) { it.copy(wish = it.wish.withLengthOf(message)) }
        val before = chatOf(id)
        add(id, FilmChat.Line(fromUser = true, text = message, pictures = pictures, from = from))
        val runner = client() ?: return add(id, trouble("Sunucu bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin."))
        if (before.job.isNotEmpty()) {
            scope.launch {
                if (!runner.sendMessage(before.job, message, pictures)) add(id, trouble("Bu mesaj işe yetişmedi. İş bitince yeniden yazabilirsin."))
            }
            return
        }
        works[id] = FilmWork("Gönderiliyor", sinceMs = now())
        val history = before.talk.filterNot { it.isProblem }.map { PersistentVpsRunnerClient.Conversation.Turn(it.fromUser, it.text, it.pictures.size) }
        change(id) { it.copy(model = models.next.key) }
        scope.launch {
            val conversation = PersistentVpsRunnerClient.Conversation(id = id, message = message, history = history, images = pictures)
            runCatchingCancellable { withContext(Dispatchers.IO) { runner.createJob(request(conversation, before.wish.copy(from = from))) } }
                .onSuccess {
                    change(id) { chat -> chat.copy(job = it.jobId) }
                    watch(id, it.jobId)
                }.onFailure {
                    works.remove(id)
                    add(id, trouble(whyNotStarted(it)))
                }
        }
    }

    /** What the picture of the film [id] is made of from the next message on. */
    fun choose(
        id: String,
        look: FilmWish.Look,
    ) = change(id) { it.copy(wish = it.wish.copy(look = look)) }

    // ---- Clips that the user made elsewhere ----

    /** Their names on the runner, in the order they came. */
    fun clipsOf(id: String): List<String> = clips[id].orEmpty()

    fun clipsUnderway(id: String): Int = clipsUnderway[id] ?: 0

    /** Why the last clip did not get there. */
    fun clipTrouble(id: String): String? = clipTrouble[id]

    fun askForClips(id: String) {
        scope.launch {
            runCatchingCancellable { withContext(Dispatchers.IO) { client()?.clipsOf(id) } }.onSuccess { if (it != null) clips[id] = it }
        }
    }

    /** Sends [files] one after the other, because their order is that of the film. */
    fun addClips(
        id: String,
        files: List<RequestBody>,
    ) {
        if (files.isEmpty() || clipsUnderway(id) > 0) return
        clipTrouble.remove(id)
        val runner = client()
        if (runner == null) {
            clipTrouble[id] = "Sunucu bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin."
            return
        }
        clipsUnderway[id] = files.size
        scope.launch {
            for (file in files) {
                val sent = runCatchingCancellable { withContext(Dispatchers.IO) { runner.addClip(id, file) } }
                sent.onSuccess { clips[id] = it }.onFailure { clipTrouble[id] = "Klip gönderilemedi: ${it.message?.take(MAX_ERROR).orEmpty()}" }
                if (sent.isFailure) break
                clipsUnderway[id] = clipsUnderway(id) - 1
            }
            clipsUnderway.remove(id)
        }
    }

    fun removeClip(
        id: String,
        name: String,
    ) {
        clips[id] = clipsOf(id) - name
        scope.launch {
            runCatchingCancellable { withContext(Dispatchers.IO) { client()?.removeClip(id, name) } }
            askForClips(id)
        }
    }

    /** True when the last message came to nothing and can be sent once more as it was. */
    fun canTryAgain(id: String): Boolean = works[id] == null && chatOf(id).talk.let { talk -> talk.lastOrNull()?.isProblem == true && talk.any { it.fromUser } }

    /** Sends the last message once more, in place of what became of it. */
    fun tryAgain(id: String) {
        if (!canTryAgain(id)) return
        val talk = chatOf(id).talk
        val at = talk.indexOfLast { it.fromUser }
        val last = talk[at]
        change(id) { it.copy(talk = talk.take(at)) }
        say(id, last.text, last.pictures.filter { File(it).isFile }, last.from)
    }

    private fun whyNotStarted(e: Throwable): String =
        when ((e as? PersistentVpsRunnerClient.PersistentRunnerException)?.code) {
            NOT_READY -> "Sunucuda film stüdyosu kurulu değil."
            TAKEN -> "Bu film üzerinde zaten bir iş çalışıyor."
            else -> "Başlatılamadı: ${e.message?.take(MAX_ERROR).orEmpty()}"
        }

    fun stop(id: String) {
        val job = chats.firstOrNull { it.id == id }?.job.orEmpty()
        if (job.isEmpty()) return
        works[id]?.let { works[id] = it.copy(step = "Durduruluyor") }
        scope.launch { runCatchingCancellable { client()?.cancel(job) } }
    }

    fun delete(id: String) {
        stop(id)
        watched.remove(id)?.cancel()
        works.remove(id)
        if (open == id) open = null
        chats = chats.filterNot { it.id == id }
        store.save(chats)
        there = there?.let { t -> t.copy(films = t.films.filterNot { it.id == id }) }
        scope.launch {
            withContext(Dispatchers.IO) { File(cache, id).deleteRecursively() }
            runCatchingCancellable { withContext(Dispatchers.IO) { client()?.deleteFilm(id) } }
                .onFailure { problem = "Sunucudan silinemedi: ${it.message?.take(MAX_ERROR).orEmpty()}" }
        }
    }

    /** The picture of a version, or null when it cannot be had. */
    suspend fun poster(
        id: String,
        n: Int,
    ): File? = runCatchingCancellable { fileOf(id, "$n.jpg") {} }.getOrNull()

    /** The film itself, brought to the phone the first time. */
    suspend fun video(
        id: String,
        n: Int,
        onPercent: (Int) -> Unit,
    ): File = fileOf(id, "$n.mp4", onPercent) ?: error("Sunucu bağlı değil")

    private suspend fun fileOf(
        id: String,
        name: String,
        onPercent: (Int) -> Unit,
    ): File? {
        val file = File(File(cache, id), name)
        if (!file.isFile) (client() ?: return null).fetchFilm(id, name, file, onPercent)
        return file
    }

    /** A picture of the work: `jobId/number`. */
    suspend fun frames(picture: String): File? {
        val file = File(cache, "frames/${picture.replace('/', '-')}")
        if (file.isFile) return file
        val bytes = client()?.fetchPicture(picture) ?: return null
        return withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.apply { writeBytes(bytes) }
        }
    }

    // ---- The work ----

    private fun watch(
        id: String,
        job: String,
    ) {
        if (watched[id]?.isActive == true) return
        works[id] = works[id] ?: FilmWork("Bağlanılıyor", sinceMs = now())
        watched[id] =
            scope.launch {
                while (true) {
                    val runner = client() ?: return@launch tellNoRunner()
                    val end =
                        runCatchingCancellable {
                            runner.streamEvents(job, onEvent = { event -> withContext(Dispatchers.Main.immediate) { note(id, job, event) } })
                        }
                    val why = end.exceptionOrNull()
                    // The work goes on without the phone, so a lost connection says nothing about it.
                    if (why == null || (why as? PersistentVpsRunnerClient.PersistentRunnerException)?.code in REFUSED) {
                        finish(id, end)
                        return@launch
                    }
                    works[id]?.let { works[id] = it.copy(step = "Bağlantı bekleniyor", percent = -1) }
                    delay(RETRY_MS)
                }
            }
    }

    private fun note(
        id: String,
        job: String,
        event: PersistentVpsRunnerClient.JobEvent,
    ) {
        val data = event.json ?: return
        val work = works[id] ?: return
        works[id] =
            when (event.type) {
                "film_step" -> work.copy(step = stepOf(data) ?: work.step, percent = data.optInt("percent", -1))
                "film_frames" -> work.copy(frames = data.optInt("picture").takeIf { it > 0 }?.let { "$job/$it" } ?: work.frames)
                "tool_call" -> work.copy(step = FilmSteps.of(data.optString("tool"), data.optString("target")) ?: work.step, percent = -1)
                else -> return
            }
    }

    private fun stepOf(data: JSONObject): String? =
        when (data.optString("step")) {
            "shoot" -> if (data.optInt("done") < data.optInt("all")) "Sahneleri çekiyor · ${data.optInt("done") + 1}/${data.optInt("all")}" else "Sahneleri birleştiriyor"
            "check" -> "Filmi denetliyor"
            "look" -> "Karelere bakıyor"
            "render" -> "Videoyu çıkarıyor"
            else -> null
        }

    private suspend fun finish(
        id: String,
        end: Result<PersistentVpsRunnerClient.JobEvent?>,
    ) {
        val event = end.getOrNull()
        val version = event?.json?.optJSONObject("film")?.optJSONObject("version")?.optInt("n") ?: 0
        val line =
            when {
                end.isFailure -> trouble("İşin sonucu alınamadı: ${end.exceptionOrNull()?.message?.take(MAX_ERROR).orEmpty()}")
                event == null -> trouble("İşin sonucu alınamadı.")
                event.isCancelled -> trouble("Durduruldu. Yazarsan kaldığı yerden sürer.")
                event.type == "completed" && event.answer.isNotEmpty() -> FilmChat.Line(fromUser = false, text = event.answer, version = version)
                event.type == "completed" -> FilmChat.Line(fromUser = false, text = if (version > 0) "Film hazır." else "Bitti.", version = version)
                else -> trouble(FilmTrouble.inWords(event.message, ModelRef.parse(chatOf(id).model)))
            }
        change(id) { it.copy(job = "", atMs = now()) }
        add(id, line)
        // The list first: a film that is no longer worked on and not yet in the list would look as if it had failed.
        look()
        works.remove(id)
        watched.remove(id)
        if (version > 0) onReady(item(id)?.title ?: "Video", line.text)
    }

    // ---- What was said ----

    private fun trouble(text: String) = FilmChat.Line(fromUser = false, text = text, isProblem = true)

    private fun chatOf(id: String): FilmChat = chats.firstOrNull { it.id == id } ?: FilmChat(id, FilmWish(), emptyList(), atMs = now())

    private fun add(
        id: String,
        line: FilmChat.Line,
    ) = change(id) { it.copy(talk = it.talk + line, atMs = now()) }

    private fun change(
        id: String,
        how: (FilmChat) -> FilmChat,
    ) = keep(how(chatOf(id)))

    private fun keep(chat: FilmChat) {
        chats = listOf(chat) + chats.filterNot { it.id == chat.id }
        store.save(chats)
    }

    private companion object {
        const val MAX_ERROR = 160
        const val ID_LENGTH = 13
        const val NOT_READY = 503
        const val TAKEN = 409
        const val RETRY_MS = 15_000L
        val REFUSED = 400..499
    }
}

/** What a step of the work is, in words of the user. */
internal object FilmSteps {
    /** Null for a step that says nothing about how far the film is. */
    fun of(
        tool: String,
        target: String,
    ): String? =
        when (tool) {
            "write_file", "edit_file" -> "Sahneleri yazıyor"
            "shoot_footage" -> "Sahneleri çekiyor"
            "web_search", "web_fetch", "view_page" -> "İnternette araştırıyor"
            "run_shell" -> COMMANDS.firstOrNull { (word, _) -> target.contains(word) }?.second
            else -> null
        }

    private val COMMANDS =
        listOf(
            "film say" to "Anlatımı seslendiriyor",
            "film voices" to "Ses seçiyor",
            "film music" to "Müzik seçiyor",
            "film sfx" to "Ses efektlerini seçiyor",
            "film shots" to "Karelere bakıyor",
            "film check" to "Filmi denetliyor",
            "film render" to "Videoyu çıkarıyor",
            "film blocks" to "Hazır sahnelere bakıyor",
            "film add" to "Hazır sahne ekliyor",
            "film skill" to "Becerilere bakıyor",
            "film manim" to "Matematik sahnesini çiziyor",
            "film join" to "Sahneleri birleştiriyor",
        )
}
