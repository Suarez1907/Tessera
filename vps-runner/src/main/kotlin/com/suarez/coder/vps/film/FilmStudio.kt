package com.suarez.coder.vps.film

import com.suarez.coder.vps.abilities.SkillShelf
import com.suarez.coder.vps.abilities.Toolbox
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What it takes to make films out of code. In [home] stand the [tools] (the engine that turns a page into a video,
 * narrators, music, sound effects), the skills for special kinds of films, the files that a new film starts with, and the
 * finished [films]. `scripts/install-studio.sh` fills it. The `film` command comes with this runner, so that it always
 * fits what the model is told about it.
 */
class FilmStudio(
    val home: File,
) {
    val tools = File(home, "tools")
    val films = FilmStore(File(home, "films"))
    val clips = FilmClips(File(home, "footage"))

    /** The files of a new film, such as the animation library. */
    val start = File(home, "start")
    private val skills = File(home, "skills")
    private val bin = File(tools, "bin")

    /** False on a machine without the engine. */
    val isReady: Boolean get() = File(tools, "hyperframes/node_modules/hyperframes/dist/cli.js").isFile

    /** Puts the commands of this runner in their place. */
    fun putCommands() {
        if (!isReady) return
        bin.mkdirs()
        for (name in COMMANDS) File(bin, name).writeText(FilmStudio::class.java.getResource("/studio/$name")!!.readText())
        File(bin, "film").apply { writeText("#!/bin/sh\nexec python3 \"$(dirname \"$0\")/film.py\" \"$@\"\n") }.setExecutable(true)
    }

    /** What the shell of a job needs to use the studio. */
    fun environment(path: String): Map<String, String> = mapOf("STUDIO" to tools.path, "PATH" to path + File.pathSeparator + bin.path)

    /** One line for each skill, for the model. */
    fun skillLines(): List<String> = skillFolders().filterNot(::isNamedOnly).map { "- ${it.name}: ${SkillShelf.descriptionIn(File(it, SKILL)).take(MAX_LINE)}" }

    /** Skills whose licence or purpose asks for a decision of the user, by name. */
    fun namedSkills(): List<String> = skillFolders().filter(::isNamedOnly).map { it.name }

    private fun isNamedOnly(folder: File): Boolean = File(folder, SKILL).useLines { lines -> lines.take(MAX_HEAD_LINES).any { it.trim() == "named-only: true" } }

    private fun skillFolders(): List<File> = skills.listFiles { f -> File(f, SKILL).isFile }.orEmpty().sortedBy { it.name }

    /** For the app. */
    fun toJson(): JSONObject =
        JSONObject()
            .put("ready", isReady)
            // An app that knows it offers real-looking films and takes the user's own clips.
            .put("footage", true)
            .put("films", JSONArray(films.films().map { it.toJson() }))
            .put("tools", JSONArray(Toolbox(tools).tools().filter { it.about.isNotEmpty() }.map { JSONObject().put("name", it.name).put("about", it.about) }))
            // The model reads the description of a skill, the user what ABOUT says in their language.
            .put(
                "skills",
                JSONArray(
                    skillFolders().map { folder ->
                        val about = File(folder, Toolbox.ABOUT).takeIf { it.isFile }?.readText()?.trim()
                        JSONObject().put("name", folder.name).put("about", (about ?: SkillShelf.descriptionIn(File(folder, SKILL))).take(MAX_LINE))
                    },
                ),
            )

    companion object {
        /** The films of this machine share one repository, which no other place knows. */
        const val REPO = "studio/tessera-films"
        private const val SKILL = "SKILL.md"
        private const val MAX_LINE = 220
        private const val MAX_HEAD_LINES = 12
        private val COMMANDS = listOf("film.py", "speak.py")
    }
}
