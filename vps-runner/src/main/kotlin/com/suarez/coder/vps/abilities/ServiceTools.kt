package com.suarez.coder.vps.abilities

import com.suarez.coder.security.UntrustedDataBoundary
import com.suarez.coder.vps.core.CoreToolbox
import com.suarez.coder.vps.core.PictureFile
import com.suarez.coder.vps.core.TreeState
import com.suarez.coder.vps.llm.Picture
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

/**
 * The tools of connected services, behind one tool of the worker. Their schemas would stand in every request and cost more
 * than all of the worker's own tools together, so it gets a line for each and asks for a schema only when it needs it.
 */
class ServiceTools internal constructor(
    private val tools: List<ServiceTool>,
    private val worktree: File,
    private val call: (ServiceTool, JSONObject) -> JSONObject,
) {
    private val byId = tools.associateBy { it.id }
    private var saved = 0

    /** With very many tools only their names are given, because the list is read with every new conversation. */
    val lines: List<String> =
        tools.map { "- ${it.signature}: ${firstSentence(it.description)}" }.let { full ->
            if (full.sumOf { it.length } <= MAX_LIST_CHARS) full else tools.groupBy { it.service }.map { (service, own) -> "- $service: ${own.joinToString(", ") { it.name }}" }
        }

    val note: String =
        "The user connected these services. Call their tools with $NAME, e.g. {\"tool\": \"${tools.first().id}\", \"arguments\": {…}}. A question mark means that the argument may be left out. " +
            "Without arguments you get the full description of a tool.\n" + lines.joinToString("\n")

    internal fun use(args: JSONObject): CoreToolbox.ToolResult {
        val id = args.optString("tool").trim()
        val tool = byId[id] ?: tools.filter { it.name == id || it.id.equals(id, ignoreCase = true) }.singleOrNull() ?: return CoreToolbox.ToolResult(unknown(id))
        val given = args.opt("arguments").let { if (it is String) runCatching { JSONObject(it) }.getOrNull() else it as? JSONObject }
        if (given == null && tool.required.isNotEmpty()) return CoreToolbox.ToolResult(describe(tool))
        val missing = tool.required.filterNot { given?.has(it) == true }
        if (missing.isNotEmpty()) return CoreToolbox.ToolResult("ERROR: missing: ${missing.joinToString(", ")}.\n${describe(tool)}")
        val result =
            try {
                call(tool, given ?: JSONObject())
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                return CoreToolbox.ToolResult("ERROR: ${tool.id}: ${UntrustedDataBoundary.wrap(tool.service, (e.message ?: e.javaClass.simpleName).take(MAX_ERROR_CHARS))}\n${describe(tool)}")
            }
        val (text, picture) = contentOf(result)
        val shown = UntrustedDataBoundary.wrap(tool.id, shortened(text.ifBlank { if (picture == null) "(done, no text)" else "(a picture)" }))
        return CoreToolbox.ToolResult(if (result.optBoolean("isError")) "ERROR: $shown\n${describe(tool)}" else shown, picture = picture)
    }

    private fun describe(tool: ServiceTool): String = "${tool.id}: ${tool.description.take(MAX_DESCRIPTION)}\nArguments: ${tool.schema.toString().take(MAX_SCHEMA)}"

    private fun unknown(id: String): String {
        val words = id.lowercase().split('.', '_', '-', '/').filter { it.length > 2 }
        val near = tools.filter { tool -> words.any { it in tool.id.lowercase() } }.ifEmpty { tools }.take(MAX_NEAR)
        return "ERROR: there is no service tool '$id'. ${near.joinToString("\n", prefix = "Near it:\n") { "- ${it.signature}" }}"
    }

    private fun contentOf(result: JSONObject): Pair<String, Picture?> {
        val content = result.optJSONArray("content") ?: JSONArray()
        var picture: Picture? = null
        val texts = ArrayList<String>()
        for (part in (0 until content.length()).mapNotNull { content.optJSONObject(it) }) {
            when (part.optString("type")) {
                "text" -> texts += part.optString("text")
                "image" -> if (picture == null) picture = runCatching { PictureFile.read(Base64.getDecoder().decode(part.optString("data"))) }.getOrNull()
                "resource" -> part.optJSONObject("resource")?.let { texts += it.optString("text").ifBlank { it.optString("uri") } }
                "resource_link" -> texts += "${part.optString("name")} ${part.optString("uri")}"
            }
        }
        if (texts.isEmpty()) result.optJSONObject("structuredContent")?.let { texts += it.toString() }
        return texts.joinToString("\n") to picture
    }

    /** A long answer is kept whole in a file, so that the model can search in it without asking the service again. */
    private fun shortened(text: String): String {
        if (text.length <= MAX_SHOWN_CHARS) return text
        val path = "${TreeState.LOG_DIR}/service-${++saved}.txt"
        val isSaved = runCatching { File(worktree, path).apply { parentFile.mkdirs() }.writeText(text) }.isSuccess
        return text.take(MAX_SHOWN_CHARS) + "\n... [${text.length - MAX_SHOWN_CHARS} more characters${if (isSaved) "; the whole answer is in $path" else ""}]"
    }

    companion object {
        const val NAME = "use_service"
        private const val MAX_LIST_CHARS = 9_000
        private const val MAX_LINE_DESCRIPTION = 140
        private const val MAX_DESCRIPTION = 1_500
        private const val MAX_SCHEMA = 6_000
        private const val MAX_ERROR_CHARS = 1_500
        private const val MAX_SHOWN_CHARS = 12_000
        private const val MAX_NEAR = 12

        private fun firstSentence(text: String): String {
            val line = text.trim().lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            return line.substringBefore(". ").take(MAX_LINE_DESCRIPTION).trimEnd('.')
        }
    }
}
