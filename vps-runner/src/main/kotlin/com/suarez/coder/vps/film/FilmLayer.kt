package com.suarez.coder.vps.film

import com.suarez.coder.vps.core.CoreHost
import com.suarez.coder.vps.core.CoreLayer
import com.suarez.coder.vps.core.CoreSession
import com.suarez.coder.vps.core.CoreToolbox
import com.suarez.coder.vps.core.LayerCost
import com.suarez.coder.vps.core.PictureFile
import org.json.JSONObject
import java.io.File

/**
 * Stands between the model's work and the rendering of a film. A film that does not play goes back with what is wrong. One
 * that does is shown to its maker first, because nobody writes a good film without having seen it.
 */
internal class FilmLayer(
    private val worktree: File,
    private val toolbox: CoreToolbox,
    private val host: CoreHost,
) : CoreLayer {
    override val id = "film"
    override val cost = LayerCost.FREE

    /** The state of the files that the model has seen frames of. */
    private var seen: String? = null
    private var looks = 0

    override suspend fun afterTurn(session: CoreSession): String {
        // The model made and opened frames on its own. After an edit in the same reply they would be old ones.
        val calls = session.turnResults
        if (calls.any { it.call.name == "read_file" && it.call.args.optString("path").endsWith(SHEET_NAME) && it.text.startsWith("PICTURE") } && calls.none { toolbox.isEdit(it.call) }) {
            seen = toolbox.tree.fingerprint()
        }
        return ""
    }

    override suspend fun onFinish(
        session: CoreSession,
        summary: String,
    ): List<String> {
        host.emit("film_step", JSONObject().put("step", "check").put("message", "Film denetleniyor"))
        val check = toolbox.runForHarness("film check", session)
        val said = check.text.substringAfter('\n', "").trim()
        if (check.exitCode == NOT_INSTALLED) return emptyList()
        if (check.exitCode != 0) return listOf("The film does not work yet. film check says:\n$said")
        val files = toolbox.tree.fingerprint()
        if (files == seen || looks >= MAX_LOOKS) return emptyList()
        host.emit("film_step", JSONObject().put("step", "look").put("message", "Karelere bakılıyor"))
        val sheet = File(worktree, SHEET)
        sheet.delete()
        val shots = toolbox.runForHarness("film shots", session)
        val picture = sheet.takeIf { it.isFile }?.let { PictureFile.read(it.readBytes()) } ?: return emptyList()
        seen = files
        looks++
        val times = TIMES.find(shots.text)?.groupValues?.get(1).orEmpty()
        session.toShow["the film at $times"] = picture
        host.emit("film_frames", JSONObject().put("times", times).putOpt("picture", host.keepPicture(picture)).put("message", "Filmin kareleri hazır"))
        val notes = said.lines().filter { it.startsWith("note") }.joinToString("\n")
        return listOf(FilmPrompt.review(notes, isFirst = looks == 1))
    }

    companion object {
        private const val SHEET_NAME = "film/sheet.jpg"

        /** Where `film shots` puts the frames. */
        const val SHEET = ".tessera/tmp/$SHEET_NAME"

        /** After the second look a cheap model turns in circles. */
        const val MAX_LOOKS = 2

        /** `film` could not find the engine. The render then says so to the user. */
        private const val NOT_INSTALLED = 3
        private val TIMES = Regex("the film at (.+?)\\. Look at it")
    }
}
