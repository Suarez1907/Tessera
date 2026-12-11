package com.suarez.coder.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * Kucuk/ucretsiz modellerin arac cagri argumanlarini 0-token ile onarir.
 *
 * Onarimlar:
 *  - markdown kod citi (```) soyma,
 *  - sondaki virgul temizligi,
 *  - parametre takma adi eslesmesi (file_path -> path, code -> new_content, startLine -> start_line),
 *  - tirnakli tamsayinin gercek sayiya cevrilmesi.
 *
 * Deterministiktir: ayni girdi her zaman ayni ciktiyi verir, model cagrisi yapmaz.
 */
object ToolCallAutoHealer {

    data class Result(val args: JSONObject, val repairs: List<String>)

    private val GLOBAL_ALIASES: Map<String, List<String>> = mapOf(
        "path" to listOf("file_path", "filepath", "file"),
        "repo" to listOf("repository"),
        "branch" to listOf("branch_name", "branchName"),
    )

    private val TOOL_ALIASES: Map<String, Map<String, List<String>>> = mapOf(
        "replace_lines" to mapOf(
            "new_lines" to listOf("new_content", "code", "content", "text"),
            "start_line" to listOf("startLine", "start"),
            "end_line" to listOf("endLine", "end"),
        ),
        "github_apply_diff" to mapOf(
            "diff" to listOf("patch", "patch_text"),
            "message" to listOf("commit_message", "msg"),
        ),
        "patch_file" to mapOf(
            "old_block" to listOf("old_text", "search", "old", "find"),
            "new_block" to listOf("new_text", "replace", "new", "replacement"),
            "patches" to listOf("blocks", "edits", "hunks"),
            "message" to listOf("commit_message", "msg"),
        ),
        "github_read_file" to mapOf(
            "path" to listOf("file_path", "filepath", "file"),
        ),
        "github_read_files" to mapOf(
            "paths" to listOf("file_paths", "files"),
        ),
    )

    private val INT_KEYS = setOf("start_line", "end_line", "timeout_minutes", "limit", "run_id")

    private val TRAILING_COMMA = Regex(",\\s*([}\\]])")

    /** Markdown dil etiketi (orn. ```kotlin). */
    private val LANGUAGE_TAG = Regex("^[A-Za-z0-9+#._-]+$")

    /** Onarilmis argumanlari dondurur (orijinal nesne degistirilmez). */
    fun heal(toolName: String, args: JSONObject): JSONObject = healWithNotes(toolName, args).args

    /** Onarilmis argumanlari ve yapilan onarim notlarini dondurur. */
    fun healWithNotes(toolName: String, args: JSONObject): Result {
        val notes = ArrayList<String>()
        val out = JSONObject()
        for (key in args.keys()) {
            if (args.isNull(key)) continue
            out.put(key, healValue(key, args.opt(key), notes))
        }

        val aliases = GLOBAL_ALIASES + (TOOL_ALIASES[toolName] ?: emptyMap())
        for ((canonical, names) in aliases) {
            if (out.has(canonical)) continue
            for (alias in names) {
                if (!out.has(alias)) continue
                out.put(canonical, out.opt(alias))
                notes += "$alias -> $canonical"
                break
            }
        }

        for (key in out.keys().asSequence().toList()) {
            if (key !in INT_KEYS) continue
            val value = out.opt(key)
            if (value is String) {
                val number = value.trim().toIntOrNull()
                if (number != null) {
                    out.put(key, number)
                    notes += "$key: quoted int"
                }
            }
        }
        return Result(out, notes)
    }

    private fun healValue(key: String, value: Any?, notes: MutableList<String>): Any? {
        if (value == null || value === JSONObject.NULL) return value
        return when (value) {
            is String -> healString(key, value, notes)
            is JSONArray -> {
                val array = JSONArray()
                for (i in 0 until value.length()) array.put(healValue(key, value.opt(i), notes))
                array
            }
            else -> value
        }
    }

    private fun isJsonPayloadKey(key: String): Boolean {
        val k = key.lowercase()
        return k.endsWith("json") || k == "inputs" || k == "arguments"
    }

    private fun healString(key: String, raw: String, notes: MutableList<String>): String {
        var text = raw
        val trimmed = text.trim()
        if (trimmed.length > 6 && trimmed.startsWith("```") && trimmed.endsWith("```")) {
            val body = trimmed.substring(3, trimmed.length - 3)
            val firstBreak = body.indexOf('\n')
            val firstLine = if (firstBreak >= 0) body.substring(0, firstBreak) else ""
            val isTag = firstBreak >= 0 && (firstLine.isBlank() || LANGUAGE_TAG.matches(firstLine.trim()))
            text = if (isTag) body.substring(firstBreak + 1) else body
            text = text.trimEnd()
            notes += "$key: markdown fence"
        }
        // Trailing commas are only a defect in JSON payloads. In code fields (diff, new_block, script, content...)
        // a ",)" or ",]" is valid JavaScript/TypeScript/Python/Kotlin and must not be touched.
        if (!isJsonPayloadKey(key)) return text
        val cleaned = TRAILING_COMMA.replace(text, "$1")
        if (cleaned != text) {
            text = cleaned
            notes += "$key: trailing comma"
        }
        return text
    }
}
