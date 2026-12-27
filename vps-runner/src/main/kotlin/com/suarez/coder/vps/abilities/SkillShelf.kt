package com.suarez.coder.vps.abilities

import com.suarez.coder.vps.core.TreeState
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Instructions for one kind of work, as other agents keep them too: a folder with a SKILL.md and what belongs to it. */
class Skill(
    val name: String,
    val description: String,
    /** The files by their path in the folder, the SKILL.md too. */
    val files: Map<String, String>,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("description", description).put("files", JSONObject(files))

    companion object {
        const val MAIN = "SKILL.md"
        private val NAME = Regex("[a-z0-9][a-z0-9-]{0,63}")
        private const val MAX_FILE_CHARS = 200_000
        private const val MAX_FILES = 60

        /** Null for one that could write outside its folder or has no instructions. */
        fun fromJson(o: JSONObject): Skill? {
            val name = o.optString("name").trim()
            val files = o.optJSONObject("files") ?: return null
            val texts = files.keySet().filter(::isInside).take(MAX_FILES).associateWith { files.optString(it).take(MAX_FILE_CHARS) }
            if (!NAME.matches(name) || texts[MAIN].isNullOrBlank()) return null
            return Skill(name, o.optString("description").trim(), texts)
        }

        private fun isInside(path: String): Boolean = path.isNotBlank() && !path.startsWith("/") && '\\' !in path && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}

/**
 * The skills of a job: those that the repository brings, and those that the user keeps in the app. The model gets one line
 * for each and reads the file when the work is of that kind, so a skill that is not needed costs next to nothing.
 */
class SkillShelf(
    private val file: File,
) {
    /** The skills from the app. */
    fun kept(): List<Skill> =
        runCatching {
            val a = JSONArray(file.readText())
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Skill::fromJson) }
        }.getOrDefault(emptyList())

    fun keep(skills: List<Skill>) {
        file.parentFile.mkdirs()
        file.writeText(JSONArray(skills.sortedBy { it.name }.map { it.toJson() }).toString())
    }

    /** One line for each skill that a job in [worktree] can use. Those from the app are put where its tools can read them. */
    fun lines(worktree: File): List<String> {
        val own = ofRepository(worktree)
        val names = own.mapTo(HashSet()) { it.first }
        val fromApp =
            kept().filter { it.name !in names }.map { skill ->
                val dir = File(worktree, "$PUT_AT/${skill.name}")
                for ((path, text) in skill.files) {
                    File(dir, path).apply { parentFile.mkdirs() }.writeText(text)
                    if (text.startsWith("#!")) File(dir, path).setExecutable(true)
                }
                Triple(skill.name, skill.description, "$PUT_AT/${skill.name}/${Skill.MAIN}")
            }
        return (own + fromApp).sortedBy { it.first }.take(MAX_LISTED).map { (name, description, path) -> "- $name ($path): ${description.take(MAX_DESCRIPTION)}" }
    }

    private fun ofRepository(worktree: File): List<Triple<String, String, String>> =
        FOLDERS
            .flatMap { folder ->
                File(worktree, folder).listFiles { f -> f.isDirectory }.orEmpty().map { it to "$folder/${it.name}/${Skill.MAIN}" }
            }.filter { (_, path) -> File(worktree, path).isFile }
            .distinctBy { (dir, _) -> dir.name }
            .map { (dir, path) -> Triple(dir.name, descriptionIn(File(worktree, path)), path) }

    companion object {
        /** Where the agents that people use look for skills in a repository. */
        private val FOLDERS = listOf(".tessera/skills", ".claude/skills", ".agents/skills", ".codex/skills", ".gemini/skills", ".github/skills", ".coder/skills")
        private const val PUT_AT = "${TreeState.LOG_DIR}/skills"
        private const val MAX_LISTED = 60
        private const val MAX_DESCRIPTION = 200
        private const val HEAD_LINES = 60

        /** The `description` of the head of a SKILL.md, which may go over several lines, or else its first line of text. */
        internal fun descriptionIn(file: File): String {
            val lines = runCatching { file.useLines { it.take(HEAD_LINES).toList() } }.getOrDefault(emptyList())
            if (lines.firstOrNull()?.trim() == "---") {
                val head = lines.drop(1).takeWhile { it.trim() != "---" }
                val at = head.indexOfFirst { it.startsWith("description:") }
                if (at >= 0) {
                    val first = head[at].substringAfter(':').trim().removePrefix(">-").removePrefix(">").removePrefix("|").trim()
                    val more = head.drop(at + 1).takeWhile { it.startsWith(" ") || it.startsWith("\t") }.map { it.trim() }
                    return (listOf(first) + more).filter { it.isNotEmpty() }.joinToString(" ").removeSurrounding("\"").removeSurrounding("'")
                }
            }
            return lines.map { it.trim().trimStart('#').trim() }.firstOrNull { it.isNotEmpty() && it != "---" }.orEmpty()
        }

        /** For the system message, before the lines. */
        const val NOTE = "Skills are instructions for certain kinds of work. When the task is of such a kind, read its file with read_file before you start; what else belongs to it stands beside that file."
    }
}
