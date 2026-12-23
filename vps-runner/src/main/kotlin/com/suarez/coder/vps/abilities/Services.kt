package com.suarez.coder.vps.abilities

import com.suarez.coder.llm.Http
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One tool of a connected service. */
class ServiceTool(
    val service: String,
    val name: String,
    val description: String,
    val schema: JSONObject,
    /** It changes nothing. Servers can say so themselves; many do not, and then the name of the tool decides. */
    val readOnly: Boolean,
) {
    val id: String get() = "$service.$name"

    val required: Set<String> by lazy {
        val names = schema.optJSONArray("required")
        (0 until (names?.length() ?: 0)).mapTo(LinkedHashSet()) { names!!.optString(it) }
    }

    /**
     * `github.create_issue(owner, repo, title, body?, labels?: array)`. That is about a tenth of the schema, and all that a
     * model needs for most calls. When it gets one wrong, the answer brings the schema.
     */
    val signature: String by lazy {
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val names = required.filter(properties::has) + properties.keySet().filter { it !in required }.sorted()
        val shown = names.take(MAX_ARGS).joinToString(", ") { it + (if (it in required) "" else "?") + typeOf(properties.optJSONObject(it)) }
        "$id($shown${if (names.size > MAX_ARGS) ", …" else ""})"
    }

    private fun typeOf(property: JSONObject?): String {
        val values = property?.optJSONArray("enum")
        if (values != null && values.length() in 1..MAX_VALUES) return ": " + (0 until values.length()).joinToString("|") { values.opt(it).toString() }
        // Most arguments are texts, so only the others are named.
        return property?.optString("type").orEmpty().let { if (it.isEmpty() || it == "string" || it.startsWith("[")) "" else ": $it" }
    }

    fun toJson(): JSONObject = JSONObject().put("name", name).put("description", description).put("schema", schema).put("readOnly", readOnly)

    companion object {
        private const val MAX_ARGS = 14
        private const val MAX_VALUES = 6

        fun fromJson(
            service: String,
            o: JSONObject,
        ) = ServiceTool(service, o.getString("name"), o.optString("description"), o.optJSONObject("schema") ?: JSONObject(), o.optBoolean("readOnly"))

        private val WORD_END = Regex("(?<=[a-z])(?=[A-Z])|[^A-Za-z]+")
        private val READING = "ask browse count describe explain fetch find get info inspect list lookup read resolve search show status summarize view".split(' ').toSet()
        private val WRITING =
            (
                "add append approve archive assign book buy cancel clear click close comment copy create delete deploy disable drop edit enable exec execute fill " +
                    "import insert install invite mark merge move order patch pay post publish push put remove rename replace reply reset restart restore run " +
                    "save send set start stop submit trash trigger type update upload write"
            ).split(' ').toSet()

        private fun onlyReads(o: JSONObject): Boolean {
            val said = o.optJSONObject("annotations")
            if (said != null && said.has("readOnlyHint")) return said.optBoolean("readOnlyHint")
            val words = o.getString("name").split(WORD_END).map { it.lowercase() }
            return words.any { it in READING } && words.none { it in WRITING }
        }

        /** An entry of a server's `tools/list`. */
        fun listed(
            service: String,
            o: JSONObject,
        ) = ServiceTool(service, o.getString("name"), o.optString("description"), o.optJSONObject("inputSchema") ?: JSONObject(), onlyReads(o))
    }
}

/**
 * The MCP servers that the user connected, for all jobs of this machine. What tools they have is asked once and kept, so a
 * job knows them without waiting. A connection opens with the first call and stays for a while, because a server may hold a
 * state that the next call needs, such as the page that a browser shows.
 */
class Services(
    private val dir: File,
    private val http: OkHttpClient = Http.client,
    private val environment: () -> Map<String, String> = { emptyMap() },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    class State(
        val config: ServiceConfig,
        val tools: List<ServiceTool>,
        /** Why the tools are not known. */
        val error: String,
        /** How many more tools there are that may change something, while the service is only for reading. */
        val withheld: Int,
    )

    private class Open(
        val link: ServiceLink,
        @Volatile var usedAtMs: Long,
    )

    private val configFile = File(dir, "services.json")
    private val toolsFile = File(dir, "service-tools.json")
    private val open = ConcurrentHashMap<String, Open>()
    private val locks = ConcurrentHashMap<String, Any>()

    fun configs(): List<ServiceConfig> = read(configFile)?.optJSONArray("services").objects().mapNotNull(ServiceConfig::fromJson)

    /** Takes [configs] over and asks those that are new or changed what they can do. */
    @Synchronized
    fun keep(configs: List<ServiceConfig>) {
        val before = configs()
        if (before == configs) return
        write(configFile, JSONObject().put("services", JSONArray(configs.map { it.toJson() })))
        val changed = configs.filter { it !in before }
        (before - configs.toSet()).forEach { close(it.name) }
        val known = read(toolsFile) ?: JSONObject()
        val gone = known.keySet().filter { name -> configs.none { it.name == name } } + changed.map { it.name }
        gone.forEach(known::remove)
        write(toolsFile, known)
        if (changed.isNotEmpty()) thread(isDaemon = true, name = "service-tools") { changed.forEach(::ask) }
    }

    fun states(): List<State> {
        val known = read(toolsFile) ?: JSONObject()
        return configs().sortedBy { it.name }.map { config ->
            val entry = known.optJSONObject(config.name)
            val tools = entry?.optJSONArray("tools").objects().map { ServiceTool.fromJson(config.name, it) }
            val offered = tools.filter { it.readOnly || !config.readOnly }
            State(config, offered, entry?.optString("error") ?: "", withheld = tools.size - offered.size)
        }
    }

    /** Asks [config] for its tools and keeps the answer. A server that does not answer keeps the tools it had. */
    fun ask(config: ServiceConfig): String {
        val entry =
            try {
                val tools = ArrayList<ServiceTool>()
                var cursor = ""
                do {
                    val page = on(config) { it.request("tools/list", JSONObject().apply { if (cursor.isNotEmpty()) put("cursor", cursor) }, LIST_SEC) }
                    tools += page.optJSONArray("tools").objects().filter { it.optString("name").isNotEmpty() }.map { ServiceTool.listed(config.name, it) }
                    cursor = page.optString("nextCursor")
                } while (cursor.isNotEmpty() && tools.size < MAX_TOOLS)
                JSONObject().put("tools", JSONArray(tools.sortedBy { it.name }.map { it.toJson() })).put("error", "")
            } catch (e: Exception) {
                JSONObject().put("tools", read(toolsFile)?.optJSONObject(config.name)?.optJSONArray("tools") ?: JSONArray()).put("error", e.message ?: e.javaClass.simpleName)
            }
        synchronized(this) {
            if (config in configs()) write(toolsFile, (read(toolsFile) ?: JSONObject()).put(config.name, entry))
        }
        return entry.getString("error")
    }

    /** The `result` of a call. A connection that was lost since the last one is opened again. */
    fun call(
        tool: ServiceTool,
        args: JSONObject,
    ): JSONObject {
        val config = configs().firstOrNull { it.name == tool.service } ?: throw ServiceException("this service is no longer connected")
        return on(config) { it.request("tools/call", JSONObject().put("name", tool.name).put("arguments", args), CALL_SEC) }
    }

    private fun <T> on(
        config: ServiceConfig,
        work: (ServiceLink) -> T,
    ): T {
        closeIdle()
        val kept = synchronized(lockOf(config.name)) { open[config.name]?.takeIf { it.link.isOpen } }
        if (kept != null) {
            kept.usedAtMs = clock()
            try {
                return work(kept.link)
            } catch (_: NotTakenException) {
                // Any other failure may have come after the work was done, and doing it twice could do harm.
            }
        }
        val fresh =
            synchronized(lockOf(config.name)) {
                open[config.name]?.takeIf { it.link.isOpen } ?: Open(ServiceLink.open(config, http, environment, File(dir, "run/${config.name}")), clock()).also { open.put(config.name, it)?.link?.close() }
            }
        return work(fresh.link).also { fresh.usedAtMs = clock() }
    }

    private fun lockOf(name: String): Any = locks.computeIfAbsent(name) { Any() }

    private fun closeIdle() = open.filterValues { clock() - it.usedAtMs > KEEP_MS }.keys.forEach(::close)

    private fun close(name: String) {
        open.remove(name)?.link?.close()
    }

    fun closeAll() = open.keys.toList().forEach(::close)

    private fun read(file: File): JSONObject? = runCatching { JSONObject(file.readText()) }.getOrNull()

    /** The settings of a service hold the key to it. */
    private fun write(
        file: File,
        content: JSONObject,
    ) {
        dir.mkdirs()
        val part = Files.createTempFile(dir.toPath(), file.name, ".part")
        runCatching { Files.setPosixFilePermissions(part, PosixFilePermissions.fromString("rw-------")) }
        Files.write(part, content.toString().toByteArray())
        Files.move(part, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private companion object {
        val KEEP_MS = TimeUnit.MINUTES.toMillis(15)
        const val LIST_SEC = 30L
        const val CALL_SEC = 180L
        const val MAX_TOOLS = 400
    }
}
