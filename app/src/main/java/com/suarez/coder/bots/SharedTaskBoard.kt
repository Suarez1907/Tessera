package com.suarez.coder.bots

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale

enum class BoardTaskStatus { OPEN, CLAIMED, IN_PROGRESS, DONE, BLOCKED }

data class BoardTask(
    val id: String,
    val title: String,
    val status: BoardTaskStatus = BoardTaskStatus.OPEN,
    val ownerBotId: String? = null,
    val targetFiles: Set<String> = emptySet(),
    val missionId: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
)

/**
 * A tiny, dependency-free JSON reader/writer used by the bot persistence stores.
 * Kept self-contained so the stores work in plain JVM unit tests without Android stubs.
 */
internal object BotJson {

    fun encode(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"" + escape(value) + "\""
        is Boolean -> value.toString()
        is Int, is Long, is Double, is Float -> value.toString()
        is Collection<*> -> value.joinToString(separator = ",", prefix = "[", postfix = "]") { encode(it) }
        is Map<*, *> -> value.entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) ->
            encode(k?.toString() ?: "") + ":" + encode(v)
        }
        else -> encode(value.toString())
    }

    private fun escape(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') {
                    sb.append("\\u").append(String.format(Locale.US, "%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.toString()
    }

    fun decode(text: String): Any? {
        val parser = JsonParser(text)
        parser.skipWhitespace()
        if (parser.end()) return null
        return parser.parseValue()
    }

    private class JsonParser(private val s: String) {
        private var i = 0

        fun end(): Boolean = i >= s.length

        fun skipWhitespace() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (end()) return null
            return when (val c = s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                else -> if (c == '-' || c.isDigit()) parseNumber() else { i++; null }
            }
        }

        private fun expect(word: String) {
            if (s.startsWith(word, i)) i += word.length
        }

        private fun parseObject(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            i++ // skip '{'
            skipWhitespace()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (i < s.length) {
                skipWhitespace()
                if (i >= s.length || s[i] != '"') break
                val key = parseString()
                skipWhitespace()
                if (i < s.length && s[i] == ':') i++
                map[key] = parseValue()
                skipWhitespace()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == '}') i++
                break
            }
            return map
        }

        private fun parseArray(): List<Any?> {
            val list = ArrayList<Any?>()
            i++ // skip '['
            skipWhitespace()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (i < s.length) {
                list.add(parseValue())
                skipWhitespace()
                if (i < s.length && s[i] == ',') { i++; continue }
                if (i < s.length && s[i] == ']') i++
                break
            }
            return list
        }

        private fun parseString(): String {
            val sb = StringBuilder()
            i++ // skip opening quote
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { i++; return sb.toString() }
                    c == '\\' -> {
                        i++
                        if (i >= s.length) break
                        when (val e = s[i]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 4 < s.length) {
                                    val code = s.substring(i + 1, i + 5).toIntOrNull(16)
                                    if (code != null) { sb.append(code.toChar()); i += 4 }
                                }
                            }
                            else -> sb.append(e)
                        }
                        i++
                    }
                    else -> { sb.append(c); i++ }
                }
            }
            return sb.toString()
        }

        private fun parseNumber(): Any {
            val start = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var isDecimal = false
            while (i < s.length) {
                val c = s[i]
                when {
                    c.isDigit() -> i++
                    c == '.' || c == 'e' || c == 'E' -> { isDecimal = true; i++ }
                    c == '-' || c == '+' -> i++
                    else -> return token(start, isDecimal, i)
                }
            }
            return token(start, isDecimal, i)
        }

        private fun token(start: Int, isDecimal: Boolean, end: Int): Any {
            val raw = s.substring(start, end)
            return if (isDecimal) raw.toDoubleOrNull() ?: 0.0 else raw.toLongOrNull() ?: 0L
        }
    }
}

/**
 * Append-only JSON-backed board of tasks shared between bots.
 * Persistence is a single JSON array file; corrupt lines are tolerated.
 *
 * Claiming follows a conflict rule: an OPEN task is skipped when its non-empty
 * [BoardTask.targetFiles] set intersects the target files of a different bot's
 * CLAIMED or IN_PROGRESS task. Empty file sets never clash and a bot's own active
 * tasks never block it.
 */
class SharedTaskBoard(private val file: File) {

    /** SQLite table next to the legacy file; transactional writes. JSON file stays the fallback without SQLite. */
    private val table: com.suarez.coder.data.SqliteDocTable? by lazy {
        com.suarez.coder.data.SqliteDocTable.open(File(file.parentFile, file.nameWithoutExtension + ".db"))?.also { t ->
            if (t.count() == 0L && file.isFile && file.length() > 0L) {
                val legacy = readFile()
                if (legacy.isNotEmpty()) t.replaceAll(legacy.map { it.id to BotJson.encode(toMap(it)) })
                file.renameTo(File(file.parentFile, file.name + ".migrated"))
            }
        }
    }

    private val _stream = MutableStateFlow(read())
    val stream: StateFlow<List<BoardTask>> = _stream.asStateFlow()

    @Synchronized
    fun all(): List<BoardTask> = read().toList()

    @Synchronized
    fun add(task: BoardTask): BoardTask {
        val tasks = read().toMutableList()
        tasks.add(task)
        write(tasks)
        return task
    }

    /**
     * Claims the first OPEN task that does not clash with another bot's active task.
     * A clash means the target file sets intersect; empty file sets never clash and a
     * bot's own active tasks never block it.
     */
    @Synchronized
    fun claim(botId: String): BoardTask? {
        val tasks = read()
        val active = tasks.filter {
            it.status == BoardTaskStatus.CLAIMED || it.status == BoardTaskStatus.IN_PROGRESS
        }
        val candidate = tasks.firstOrNull { task ->
            task.status == BoardTaskStatus.OPEN && !blockedFor(task, active, botId)
        } ?: return null
        val claimed = candidate.copy(
            status = BoardTaskStatus.CLAIMED,
            ownerBotId = botId,
            updatedAt = System.currentTimeMillis(),
        )
        write(tasks.map { if (it.id == claimed.id) claimed else it })
        return claimed
    }

    @Synchronized
    fun update(task: BoardTask): BoardTask {
        val tasks = read().toMutableList()
        val stamped = task.copy(updatedAt = System.currentTimeMillis())
        val index = tasks.indexOfFirst { it.id == stamped.id }
        if (index >= 0) tasks[index] = stamped else tasks.add(stamped)
        write(tasks)
        return stamped
    }

    @Synchronized
    fun summary(): Map<BoardTaskStatus, Int> {
        val tasks = read()
        return BoardTaskStatus.values().associateWith { status -> tasks.count { it.status == status } }
    }

    @Synchronized
    fun conflicts(task: BoardTask): List<BoardTask> {
        val active = read().filter {
            it.status == BoardTaskStatus.CLAIMED || it.status == BoardTaskStatus.IN_PROGRESS
        }
        return active.filter { other ->
            other.id != task.id &&
                other.ownerBotId != task.ownerBotId &&
                task.targetFiles.isNotEmpty() &&
                other.targetFiles.isNotEmpty() &&
                task.targetFiles.any { it in other.targetFiles }
        }
    }

    private fun blockedFor(task: BoardTask, active: List<BoardTask>, botId: String): Boolean {
        if (task.targetFiles.isEmpty()) return false
        return active.any { other ->
            other.id != task.id &&
                other.ownerBotId != botId &&
                other.targetFiles.isNotEmpty() &&
                task.targetFiles.any { it in other.targetFiles }
        }
    }

    private fun read(): List<BoardTask> {
        table?.let { t -> return t.readAll().mapNotNull { runCatching { toTask(BotJson.decode(it) as? Map<*, *>) }.getOrNull() } }
        return readFile()
    }

    private fun readFile(): List<BoardTask> {
        if (!file.exists()) return emptyList()
        val text = runCatching { file.readText() }.getOrDefault("")
        if (text.isBlank()) return emptyList()
        val parsed = runCatching { BotJson.decode(text) }.getOrNull() as? List<*> ?: return emptyList()
        return parsed.mapNotNull { toTask(it as? Map<*, *>) }
    }

    private fun toTask(raw: Map<*, *>?): BoardTask? {
        if (raw == null) return null
        val id = raw["id"] as? String ?: return null
        val status = (raw["status"] as? String)
            ?.let { name -> runCatching { BoardTaskStatus.valueOf(name) }.getOrNull() }
            ?: BoardTaskStatus.OPEN
        val files = (raw["targetFiles"] as? List<*>)
            ?.mapNotNull { it as? String }
            ?.toSet()
            ?: emptySet()
        val createdAt = (raw["createdAt"] as? Number)?.toLong() ?: 0L
        return BoardTask(
            id = id,
            title = raw["title"] as? String ?: id,
            status = status,
            ownerBotId = raw["ownerBotId"] as? String,
            targetFiles = files,
            missionId = raw["missionId"] as? String ?: "",
            createdAt = createdAt,
            updatedAt = (raw["updatedAt"] as? Number)?.toLong() ?: createdAt,
        )
    }

    private fun toMap(task: BoardTask): Map<String, Any?> =
        mapOf(
            "id" to task.id,
            "title" to task.title,
            "status" to task.status.name,
            "ownerBotId" to task.ownerBotId,
            "targetFiles" to task.targetFiles.sorted(),
            "missionId" to task.missionId,
            "createdAt" to task.createdAt,
            "updatedAt" to task.updatedAt,
        )

    private fun write(tasks: List<BoardTask>) {
        table?.let { t ->
            runCatching { t.replaceAll(tasks.map { it.id to BotJson.encode(toMap(it)) }) }
            _stream.value = tasks
            return
        }
        val payload = tasks.map { toMap(it) }
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(BotJson.encode(payload))
        }
        _stream.value = tasks
    }
}
