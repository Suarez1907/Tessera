package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

internal object VpsOutputRedactor {
    private val authHeader = Regex("(?i)\\bbearer\\s+[A-Za-z0-9._~+/-][^\\s,;\"'=]*")
    private val assignment = Regex("(?i)\\b(api[_-]?key|token|secret|password)\\s*[:=]\\s*[A-Za-z0-9_\\-+/=.]{8,}")

    const val SERVER_FOLDERS = "home|root|opt|tmp|var|mnt|srv|data|run|private|Users|workspaces?"

    /** Names the paths in a JSON object that its strings may show: [ProjectPaths] found them in the project. */
    const val PROJECT_PATHS = "projectPaths"

    /**
     * Paths below the directories where a server keeps its own files. Everything else that starts with a slash belongs to the
     * talk about the project: a route (`/api/users`), a glob, a file in the user's home (`~/.config/x`), a path in a container.
     */
    private val serverPath =
        Regex("(?<![A-Za-z0-9_./:~*})>-])/(?:$SERVER_FOLDERS)/(?:[A-Za-z0-9._-]+/)*[A-Za-z0-9._-]+")
    private val windowsPath = Regex("(?i)\\b[A-Z]:\\\\(?:[^\\s\\\\\"']+\\\\)*[^\\s\\\\\"']+")
    private val secretKey = Regex("(?i)^(authorization|api[_-]?key|.*token|password|secret)$")

    /**
     * Canlı sır değerleri bu uzunluğun altındaysa metinde aranmaz: tek harflik bir değer her harfi maskeler
     * ve olay metnini bozar. Gerçek API anahtarları ve token'lar bu sınırın çok üstündedir.
     */
    private const val MIN_SECRET_CHARS = 6

    /** The paths that [text] would hide, without the full stop of a sentence. */
    fun serverPathsIn(value: String): Set<String> = serverPath.findAll(value).mapTo(LinkedHashSet()) { it.value.trimEnd('.') }

    fun text(value: String, secrets: Collection<String> = emptyList(), shown: Set<String> = emptySet()): String {
        var result = VpsLocalTools.redactShellOutput(value, secrets.filter { it.length >= MIN_SECRET_CHARS })
        result = authHeader.replace(result, "***REDACTED***")
        result = assignment.replace(result, "$1=***REDACTED***")
        result = serverPath.replace(result) { if (it.value.trimEnd('.') in shown) it.value else "[path]" }
        return windowsPath.replace(result, "[path]")
    }

    fun json(value: JSONObject, secrets: Collection<String>): JSONObject = json(value, secrets, pathsOf(value))

    fun pathsOf(value: JSONObject): Set<String> = value.optJSONArray(PROJECT_PATHS)?.filterIsInstance<String>().orEmpty().toSet()

    private fun json(value: JSONObject, secrets: Collection<String>, shown: Set<String>): JSONObject {
        val result = JSONObject()
        for (key in value.keySet()) {
            val item = value.opt(key)
            result.put(key, if (secretKey.matches(key) && item is String) "***REDACTED***" else clean(item, secrets, shown))
        }
        return result
    }

    private fun clean(value: Any?, secrets: Collection<String>, shown: Set<String>): Any =
        when (value) {
            is JSONObject -> json(value, secrets, shown)
            is JSONArray -> JSONArray().also { out ->
                for (i in 0 until value.length()) out.put(clean(value.opt(i), secrets, shown))
            }
            is String -> text(value, secrets, shown)
            else -> value ?: JSONObject.NULL
        }
}
