package com.suarez.coder.mcp

import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI

/**
 * Reads what the page of an MCP server tells people to copy: the JSON block for Claude, Cursor or VS Code, an address, or the
 * command that starts it. So nobody has to take the block apart and fill in fields.
 */
object McpPaste {
    /** The servers in [text], or an empty list when it holds none. */
    fun parse(text: String): List<McpServerConfig> {
        val clean = text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        return when {
            clean.isEmpty() -> emptyList()
            clean.startsWith("{") || clean.startsWith("\"") -> fromJson(clean)
            clean.startsWith("http://") || clean.startsWith("https://") -> listOfNotNull(fromAddress(clean))
            else -> listOfNotNull(fromCommand(clean))
        }.distinctBy { it.name.lowercase() }
    }

    /** What the runner takes as a name: letters, digits, `-` and `_`. */
    fun nameOf(raw: String): String =
        raw
            .trim()
            .replace(Regex("[^A-Za-z0-9_-]+"), "-")
            .trim('-', '_')
            .take(MAX_NAME)
            .ifEmpty { "hizmet" }

    private fun fromJson(text: String): List<McpServerConfig> {
        // Some pages show only the inner part, "name": {...}, without the braces around it.
        val whole = if (text.startsWith("{")) text else "{$text}"
        val o = runCatching { JSONTokener(whole).nextValue() as? JSONObject }.getOrNull() ?: return emptyList()
        val servers = o.optJSONObject("mcpServers") ?: o.optJSONObject("servers") ?: o.optJSONObject("mcp")?.let { it.optJSONObject("servers") ?: it } ?: o
        server("", servers)?.let { return listOf(it) }
        return servers.keys().asSequence().toList().mapNotNull { name -> servers.optJSONObject(name)?.let { server(name, it) } }
    }

    private fun server(
        name: String,
        o: JSONObject,
    ): McpServerConfig? {
        val url = listOf("url", "serverUrl", "httpUrl", "endpoint").firstNotNullOfOrNull { key -> o.optString(key).takeIf { it.startsWith("http") } }
        val command = o.optString("command").trim()
        val args = o.optJSONArray("args")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val headers = McpRegistry.texts(o.optJSONObject("headers"))
        val auth = headers.entries.firstOrNull { it.key.equals("Authorization", true) }
        return when {
            url != null -> {
                fromAddress(url)?.let { found ->
                    found.copy(name = nameOf(name.ifEmpty { found.name }), authHeader = auth?.value, headers = headers - auth?.key.orEmpty())
                }
            }
            command.isNotEmpty() -> {
                val given = McpServerConfig(name = "", endpointUrl = "", stdioCommand = command, stdioArgs = args, env = McpRegistry.texts(o.optJSONObject("env")))
                given.copy(name = nameOf(name.ifEmpty { nameOfProgram(listOf(command) + args) }))
            }
            else -> null
        }
    }

    private fun fromAddress(text: String): McpServerConfig? {
        val url = text.substringBefore(' ').trim()
        val host = runCatching { URI(url).host }.getOrNull() ?: return null
        val name = host.split('.').dropLast(1).filter { it !in setOf("mcp", "www", "api") }.lastOrNull() ?: host.substringBefore('.')
        return McpServerConfig(nameOf(name), url)
    }

    private fun fromCommand(text: String): McpServerConfig? {
        val words = Regex("\"([^\"]*)\"|'([^']*)'|(\\S+)").findAll(text.lineSequence().joinToString(" ") { it.removeSuffix("\\") }).map { it.value.unquoted() }.toList()
        // "claude mcp add <name> -- <command>" and its kin: what follows the two dashes is the command.
        val after = words.indexOf("--")
        val isAdd = words.size > 3 && words[1] == "mcp" && words[2] == "add"
        if (isAdd && after < 0) {
            val at = words.indexOfFirst { "://" in it }
            return words.getOrNull(at)?.let(::fromAddress)?.let { if (at > 3) it.copy(name = nameOf(words[at - 1])) else it }
        }
        val call = if (isAdd) words.drop(after + 1) else words
        val env = call.takeWhile { ENV.matches(it) }
        val program = call.drop(env.size)
        val command = program.firstOrNull()?.takeIf { it.substringAfterLast('/') in STARTERS } ?: return null
        val given = if (isAdd) words.subList(3, after).firstOrNull { !it.startsWith("-") } else null
        return McpServerConfig(
            name = nameOf(given ?: nameOfProgram(program)),
            endpointUrl = "",
            stdioCommand = command,
            stdioArgs = program.drop(1),
            env = env.associate { it.substringBefore('=') to it.substringAfter('=') },
        )
    }

    /** `npx -y @modelcontextprotocol/server-github@latest` is "github". */
    private fun nameOfProgram(words: List<String>): String {
        val main = words.drop(1).firstOrNull { !it.startsWith("-") && it != "run" } ?: words.first()
        val scope = main.takeIf { it.startsWith("@") }?.substringBefore('/')?.drop(1).orEmpty()
        val short = main.substringAfterLast('/').substringBefore('@').substringBefore(':').replace(Regex("\\.(py|js|ts)$"), "")
        return short.removePrefix("mcp-server-").removePrefix("server-").removePrefix("mcp-").removeSuffix("-mcp-server").removeSuffix("-mcp").let { if (it in setOf("", "mcp", "server")) scope.ifEmpty { short } else it }
    }

    private fun String.unquoted(): String = if (length > 1 && first() in "\"'" && last() == first()) substring(1, length - 1) else this

    private const val MAX_NAME = 40
    private val ENV = Regex("[A-Z][A-Z0-9_]*=.*")
    private val STARTERS = setOf("npx", "uvx", "uv", "node", "python", "python3", "docker", "bunx", "deno", "pipx")
}
