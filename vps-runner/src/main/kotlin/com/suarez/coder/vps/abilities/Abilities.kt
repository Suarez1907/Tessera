package com.suarez.coder.vps.abilities

import com.suarez.coder.vps.Toolchains
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What jobs can do beyond their own tools: the programs in the [toolbox], the [skills] and the connected [services]. It
 * belongs to the machine, so a job has it wherever it was started, and what one job adds the next one finds.
 */
class Abilities(
    private val dir: File,
    env: (String) -> String? = System::getenv,
) {
    val toolbox = Toolbox(File(dir, "toolbox"))
    val skills = SkillShelf(File(dir, "skills.json"))
    val library = SkillLibrary(File(dir, "toolbox/skills/library"))
    val services =
        Services(
            File(dir, "services"),
            environment = { Toolchains.environment(env("PATH") ?: "/usr/bin:/bin", env = env).let { it + toolbox.environment(it.getValue("PATH")) } },
        )

    /** The sender's mark on what [update] took over last, so that the app sends it again only when it has changed. */
    val stamp: String get() = runCatching { File(dir, STAMP).readText() }.getOrDefault("")

    /** What a job can use beyond its own tools, for its system message. */
    class Offer(
        val notes: List<String>,
        /** The lines of [notes] that name one program, skill or service tool each. */
        val lines: List<String>,
        val services: ServiceTools?,
    )

    /** [readOnly] jobs run no commands and get only the service tools that change nothing. */
    fun offerTo(
        worktree: File,
        readOnly: Boolean,
        hasNetwork: Boolean,
    ): Offer {
        val programs = if (readOnly) emptyList() else runCatching { toolbox.lines() }.getOrDefault(emptyList())
        val known = runCatching { skills.lines(worktree) }.getOrDefault(emptyList())
        val tools = if (hasNetwork) runCatching { services.states() }.getOrDefault(emptyList()).flatMap { it.tools }.filter { it.readOnly || !readOnly } else emptyList()
        val calls = if (tools.isEmpty()) null else ServiceTools(tools, worktree, services::call)
        val notes =
            listOfNotNull(
                if (readOnly || !hasNetwork) null else (Toolbox.NOTE + if (programs.isEmpty()) "" else "\nAlready there:\n" + programs.joinToString("\n")),
                if (known.isEmpty()) null else SkillShelf.NOTE + "\n" + known.joinToString("\n"),
                calls?.note,
            )
        return Offer(notes, programs + known + calls?.lines.orEmpty(), calls)
    }

    /** Takes over what the user keeps in the app. Fields that are missing stay as they are. */
    fun update(o: JSONObject) {
        o.optJSONArray("skills")?.let { a -> skills.keep((0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Skill::fromJson) }) }
        o.optJSONArray("services")?.let { a -> services.keep((0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(ServiceConfig::fromJson) }.distinctBy { it.name }) }
        if (o.has("stamp")) File(dir.apply { mkdirs() }, STAMP).writeText(o.optString("stamp").take(MAX_STAMP))
    }

    /** For the app. Keys of services stay here. */
    fun toJson(): JSONObject =
        JSONObject()
            .put(
                "tools",
                JSONArray(
                    toolbox.tools().map {
                        JSONObject()
                            .put("name", it.name)
                            .put("about", it.about)
                            .put("commands", JSONArray(it.commands))
                            .put("bytes", toolbox.bytesOf(it.name))
                            .put("addedAtMs", it.addedAtMs)
                    },
                ),
            ).put("skills", JSONArray(skills.kept().map { JSONObject().put("name", it.name).put("description", it.description) }))
            .put("library", library.entries().size)
            .put(
                "services",
                JSONArray(
                    services.states().map { state ->
                        JSONObject()
                            .put("name", state.config.name)
                            .put("readOnly", state.config.readOnly)
                            .put("error", state.error)
                            .put("withheld", state.withheld)
                            .put("tools", JSONArray(state.tools.map { JSONObject().put("name", it.name).put("description", it.description.take(MAX_SHOWN)).put("readOnly", it.readOnly) }))
                    },
                ),
            )

    private companion object {
        const val MAX_SHOWN = 300
        const val STAMP = "stamp"
        const val MAX_STAMP = 100
    }
}
