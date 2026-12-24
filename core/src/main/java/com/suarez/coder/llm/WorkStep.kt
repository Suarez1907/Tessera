package com.suarez.coder.llm

import org.json.JSONArray
import org.json.JSONObject

/** One thing an agent did in a job, as the chat shows and saves it. */
data class WorkStep(
    /** Counts the steps of one job, so that a result finds the step it belongs to. */
    val number: Int,
    val tool: String,
    /** What it was done to: a file, a pattern or a command. */
    val target: String,
    val state: State = State.RUNNING,
    val added: Int = 0,
    val removed: Int = 0,
    val exitCode: Int? = null,
    val durationMs: Long = 0,
    /** Set when the agent looked at something. It says where the runner keeps what it saw: the job, a slash and a number. */
    val picture: String? = null,
) {
    enum class State { RUNNING, DONE, FAILED }

    /** LOOK stands for a page, a screenshot or an icon that the agent saw, PICTURE for one that another model described to it. */
    enum class Kind { READ, SEARCH, EDIT, COMMAND, WEB, LOOK, PICTURE, CHECK, GAP, OTHER }

    val kind: Kind
        get() =
            when (tool) {
                "read_file" -> if (picture == null) Kind.READ else Kind.LOOK
                "rg_search", "find_code" -> Kind.SEARCH
                "edit_file", "write_file" -> Kind.EDIT
                "run_shell", COLAB -> Kind.COMMAND
                WEB_SEARCH, "web_fetch" -> Kind.WEB
                VIEW_PAGE -> Kind.LOOK
                PICTURE -> Kind.PICTURE
                CHECK -> Kind.CHECK
                GAP -> Kind.GAP
                else -> Kind.OTHER
            }

    /** One line that says it all, for exported chats and for versions of the app that do not know steps. */
    fun title(): String {
        val what =
            when (kind) {
                Kind.READ -> "Okuma"
                Kind.SEARCH -> "Arama"
                Kind.EDIT -> "Düzenleme"
                Kind.COMMAND -> if (tool == COLAB) "Colab" else "Komut"
                Kind.WEB -> "İnternet"
                Kind.LOOK -> "Görünüm"
                Kind.PICTURE -> "Görseli okuyan"
                Kind.CHECK -> "Denetim"
                Kind.GAP -> return "Bitirmeden önce eksik bulundu: $target"
                Kind.OTHER -> if (tool == SERVICE) "Servis" else tool
            }
        val lines = if (added > 0 || removed > 0) " (+$added −$removed)" else ""
        val end = if (state == State.FAILED) " · başarısız" else ""
        return (if (target.isEmpty()) what else "$what: $target") + lines + end
    }

    fun toJson(): JSONObject =
        JSONObject()
            .put("n", number)
            .put("tool", tool)
            .put("target", target)
            .put("state", state.name)
            .put("add", added)
            .put("del", removed)
            .put("ms", durationMs)
            .also { o -> exitCode?.let { o.put("exit", it) } }
            .also { o -> picture?.let { o.put("pic", it) } }

    companion object {
        const val WEB_SEARCH = "web_search"
        const val VIEW_PAGE = "view_page"

        /** A command on a machine of Google Colab. Its target begins with the kind of machine. */
        const val COLAB = "run_on_colab"

        /** A tool of a service that the user connected. */
        const val SERVICE = "use_service"

        /** Name of the step in which another model tells one that cannot see what the user's pictures show. */
        const val PICTURE = "picture"

        /** Name of the step in which the job itself runs the tests before it ends. */
        const val CHECK = "check"

        /** Name of the step in which the job sends the model back, because something of the task was still missing. */
        const val GAP = "gap"

        fun from(o: JSONObject): WorkStep =
            WorkStep(
                number = o.optInt("n"),
                tool = o.optString("tool"),
                target = o.optString("target"),
                state = State.entries.firstOrNull { it.name == o.optString("state") } ?: State.DONE,
                added = o.optInt("add"),
                removed = o.optInt("del"),
                exitCode = if (o.has("exit")) o.optInt("exit") else null,
                durationMs = o.optLong("ms"),
                picture = if (o.has("pic")) o.optString("pic") else null,
            )
    }
}

/** What a job delivered and what stands behind it. It is saved with the answer it belongs to. */
data class Delivery(
    val prUrl: String,
    val branch: String = "",
    /** What the runner says about the checks on GitHub: GREEN, FAILED, PENDING, BACKGROUND, TIMEOUT, SKIPPED or empty. */
    val ci: String = "",
    val failingChecks: List<String> = emptyList(),
    val merged: Boolean = false,
    /** Closed without being merged, because the user took the change back or closed it on GitHub. */
    val closed: Boolean = false,
    /** GitHub cannot merge it, because the target branch has changed the same places since. */
    val conflict: Boolean = false,
    val files: List<ChangedFile> = emptyList(),
    val checks: List<Check> = emptyList(),
    val durationMs: Long = 0,
    val costUsd: Double = 0.0,
) {
    data class ChangedFile(
        val path: String,
        val added: Int,
        val removed: Int,
    )

    /** A build or test that ran on exactly the delivered files. */
    data class Check(
        val command: String,
        val passed: Boolean,
    )

    val isOpen: Boolean get() = prUrl.isNotEmpty() && !merged && !closed

    val prNumber: Int? get() = Regex("/pull/(\\d+)").find(prUrl)?.groupValues?.get(1)?.toIntOrNull()

    fun toJson(): JSONObject =
        JSONObject()
            .put("pr", prUrl)
            .put("branch", branch)
            .put("ci", ci)
            .put("red", JSONArray(failingChecks))
            .put("merged", merged)
            .put("closed", closed)
            .put("conflict", conflict)
            .put("files", JSONArray(files.map { JSONObject().put("path", it.path).put("added", it.added).put("removed", it.removed) }))
            .put("checks", JSONArray(checks.map { JSONObject().put("command", it.command).put("passed", it.passed) }))
            .put("ms", durationMs)
            .put("usd", costUsd)

    companion object {
        fun from(o: JSONObject): Delivery =
            Delivery(
                prUrl = o.optString("pr"),
                branch = o.optString("branch"),
                ci = o.optString("ci"),
                failingChecks = o.optJSONArray("red").strings(),
                merged = o.optBoolean("merged"),
                closed = o.optBoolean("closed"),
                conflict = o.optBoolean("conflict"),
                files = filesFrom(o.optJSONArray("files")),
                checks = checksFrom(o.optJSONArray("checks")),
                durationMs = o.optLong("ms"),
                costUsd = o.optDouble("usd", 0.0),
            )

        fun filesFrom(arr: JSONArray?): List<ChangedFile> =
            arr.objects().map { ChangedFile(it.optString("path"), it.optInt("added"), it.optInt("removed")) }.filter { it.path.isNotEmpty() }

        fun checksFrom(arr: JSONArray?): List<Check> =
            arr.objects().map { Check(it.optString("command"), it.optBoolean("passed")) }.filter { it.command.isNotEmpty() }

        private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun JSONArray?.strings(): List<String> =
            if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotEmpty() }
    }
}
