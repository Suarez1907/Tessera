package com.suarez.coder.execution

import com.suarez.coder.mcp.McpPaste
import com.suarez.coder.mcp.McpServerConfig
import com.suarez.coder.skills.Skill
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** What jobs on the runner can use beyond their own tools. */
data class RunnerAbilities(
    val tools: List<Tool>,
    val skills: List<String>,
    val services: List<Service>,
    /** How many skills jobs can search. */
    val librarySize: Int = 0,
) {
    /** A skill of the library. What it says is in English, as most of them are written for all the world. */
    data class LibrarySkill(
        val name: String,
        val about: String,
        val group: String,
        val source: String,
    )

    /** A program that a job installed for all later ones. */
    data class Tool(
        val name: String,
        val about: String,
        val commands: List<String>,
        val bytes: Long,
        val addedAtMs: Long,
    )

    data class Service(
        val name: String,
        val tools: List<String>,
        /** Why the runner does not know its tools. */
        val error: String,
        /** Tools that jobs do not get, because they may change something and the service is only for reading. */
        val withheld: Int,
    )

    companion object {
        fun fromJson(o: JSONObject) =
            RunnerAbilities(
                tools =
                    o.optJSONArray("tools").objects().map {
                        Tool(it.optString("name"), it.optString("about"), it.optJSONArray("commands").texts(), it.optLong("bytes"), it.optLong("addedAtMs"))
                    },
                skills = o.optJSONArray("skills").objects().map { it.optString("name") },
                services =
                    o.optJSONArray("services").objects().map {
                        Service(it.optString("name"), it.optJSONArray("tools").objects().map { tool -> tool.optString("name") }, it.optString("error"), it.optInt("withheld"))
                    },
                librarySize = o.optInt("library"),
            )

        fun libraryFrom(o: JSONObject): List<LibrarySkill> =
            o.optJSONArray("skills").objects().map { LibrarySkill(it.optString("name"), it.optString("about"), it.optString("group"), it.optString("source")) }

        private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

        private fun JSONArray?.texts(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }
    }
}

/** The skills and services that the user keeps in the app, as the runner takes them. */
class AbilitiesToShare(
    skills: List<Skill>,
    services: List<McpServerConfig>,
) {
    private val body: JSONObject =
        JSONObject()
            .put(
                "skills",
                // Those that come with the app speak of the tools of the phone.
                JSONArray(
                    skills.filter { it.enabled && it.status != Skill.Status.DRAFT && it.source != Skill.Source.BUILTIN }.sortedBy { it.name }.map { skill ->
                        val files = JSONObject().put("SKILL.md", skill.toMarkdown())
                        skill.resources.toSortedMap().forEach { (path, text) -> files.put(path, text) }
                        JSONObject().put("name", skill.name).put("description", skill.description).put("files", files)
                    },
                ),
            ).put(
                "services",
                JSONArray(
                    services.filter { it.enabled && (it.endpointUrl.startsWith("http") || it.stdioCommand.isNotBlank()) }.sortedBy { it.name.lowercase() }.map {
                        JSONObject()
                            .put("name", McpPaste.nameOf(it.name))
                            .put("url", it.endpointUrl)
                            .put("auth", it.authHeader.orEmpty())
                            .put("headers", JSONObject(it.headers))
                            .put("command", it.stdioCommand)
                            .put("args", JSONArray(it.stdioArgs))
                            .put("env", JSONObject(it.env))
                            .put("readOnly", it.readOnly)
                    },
                ),
            )

    private val isEmpty = body.getJSONArray("skills").length() == 0 && body.getJSONArray("services").length() == 0

    /** Differs when anything in here does. Empty when there is nothing to share, as on a runner that never got anything. */
    val stamp: String =
        if (isEmpty) "" else MessageDigest.getInstance("SHA-256").digest(body.toString().toByteArray()).joinToString("") { "%02x".format(it) }.take(STAMP_CHARS)

    fun toJson(): JSONObject = JSONObject(body.toString()).put("stamp", stamp)

    private companion object {
        const val STAMP_CHARS = 32
    }
}

/** Null when this runner is too old to know about them. */
suspend fun PersistentVpsRunnerClient.abilities(): RunnerAbilities? {
    val (code, answer) = ask("GET", "/v2/abilities")
    if (code == NOT_FOUND) return null
    return RunnerAbilities.fromJson(answer.takeIf { code == OK } ?: throw PersistentVpsRunnerClient.PersistentRunnerException(code, answer.optString("error").ifBlank { "Sunucu $code döndürdü" }))
}

/** The skills that jobs can search. */
suspend fun PersistentVpsRunnerClient.skillLibrary(): List<RunnerAbilities.LibrarySkill> = RunnerAbilities.libraryFrom(ask("GET", "/v2/abilities/library").second)

suspend fun PersistentVpsRunnerClient.share(abilities: AbilitiesToShare): Boolean = ask("PUT", "/v2/abilities", abilities.toJson()).first == OK

suspend fun PersistentVpsRunnerClient.removeTool(name: String): Boolean = ask("DELETE", "/v2/abilities/tools/$name").first == OK

/** Has the runner connect to the service again. Returns what went wrong, or an empty text. */
suspend fun PersistentVpsRunnerClient.askService(name: String): String = ask("POST", "/v2/abilities/services/$name", JSONObject(), timeoutMs = SERVICE_START_MS).second.optString("error")

private const val OK = 200
private const val NOT_FOUND = 404

/** The first start of a program may download it. */
private const val SERVICE_START_MS = 90_000L
