package com.suarez.coder.debug

import com.suarez.coder.security.SecretDetector
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * One shareable ZIP of the app's own measurements (evolution curve, champions, frozen set, session traces, benchmark
 * records, cost ledger, CTG scores, …) so they can be analysed off the phone. Every text is passed through the secret
 * detector plus the literal key values; settings go in without any key, token or password field.
 */
object DiagnosticsBundle {
    private val TEXT_EXT = setOf(
        "json", "jsonl", "ndjson", "csv", "tsv", "md", "txt", "log", "xml", "yaml", "yml", "toml", "properties",
        "html", "diff", "patch", "kt", "kts", "py", "sh",
    )
    /** SQLite side files: the table is exported once, from the main `.db` file. */
    private val DB_SIDE_SUFFIXES = listOf("-wal", "-shm", "-journal")
    /** Large or binary stores that say nothing about how tasks went. */
    private val SKIP_DIRS = setOf("models", "tier0", "litert", "embeddings", "repomaps", "repomap", "cache", "cloud", "apk", "webview")
    private val SECRET_NAME = Regex("(?i)(key|token|secret|password|passwd|credential|cookie|bearer|auth)")
    /** A JSON field named like a credential, inside any text (role bindings, bot profiles, MCP configs). */
    private val SECRET_FIELD = Regex("(?i)(\"[A-Za-z_]*(?:key|token|secret|password|credential|auth)[A-Za-z_]*\"\\s*:\\s*)\"[^\"]*\"")
    const val MAX_FILE_BYTES = 4L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 40L * 1024 * 1024

    fun scrub(text: String, secrets: Collection<String>): String =
        SECRET_FIELD.replace(SecretDetector.mask(text, secrets)) { m ->
            val v = m.value.substringAfterLast(':').trim().trim('"')
            if (v.isEmpty() || v.length < 6) m.value else m.groupValues[1] + "\"***REDACTED***\""
        }

    /** Every credential-named string in the settings, to be masked wherever it appears. */
    fun secretValues(all: Map<String, *>): List<String> =
        all.filterKeys { SECRET_NAME.containsMatchIn(it) }.values.filterIsInstance<String>().map { it.trim() }.filter { it.length >= 8 }

    data class Result(val file: File, val files: Int, val bytes: Long, val skipped: Int)

    /** Settings without anything that looks like a credential; values are masked as well. */
    fun safeSettings(all: Map<String, *>, secrets: Collection<String>): JSONObject {
        val out = JSONObject()
        for ((k, v) in all.toSortedMap()) {
            if (SECRET_NAME.containsMatchIn(k)) continue
            when (v) {
                is String -> out.put(k, scrub(v, secrets))
                is Set<*> -> out.put(k, JSONArray(v.map { scrub(it.toString(), secrets) }))
                null -> {}
                else -> out.put(k, v)
            }
        }
        return out
    }

    fun build(
        filesDir: File,
        out: File,
        settings: JSONObject,
        secrets: Collection<String>,
        meta: JSONObject = JSONObject(),
        /** Reads a SQLite store's rows as JSON documents; null when it cannot be read. */
        dbReader: ((File) -> List<String>?)? = null,
        /** Extra named texts gathered outside the data folder (app log, VPS state, …). */
        extras: Map<String, String> = emptyMap(),
    ): Result {
        out.parentFile?.mkdirs()
        val manifest = JSONArray()
        var total = 0L
        var count = 0
        var skipped = 0
        val candidates = filesDir.walkTopDown()
            .onEnter { d -> d == filesDir || d.name.lowercase() !in SKIP_DIRS }
            .filter { it.isFile && isTextLike(it) }
            .sortedByDescending { it.lastModified() }
            .toList()
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun put(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray())
                zip.closeEntry()
            }
            if (dbReader != null) {
                val dbs = filesDir.walkTopDown()
                    .onEnter { d -> d == filesDir || d.name.lowercase() !in SKIP_DIRS }
                    .filter { it.isFile && it.extension.lowercase() == "db" }
                    .toList()
                for (db in dbs) {
                    val rel = db.relativeTo(filesDir).invariantSeparatorsPath
                    val rows = runCatching { dbReader(db) }.getOrNull() ?: continue
                    val text = scrub(rows.joinToString("\n"), secrets).let { if (it.length > MAX_FILE_BYTES) it.takeLast(MAX_FILE_BYTES.toInt()) else it }
                    put("data/$rel.jsonl", text)
                    total += text.length
                    count++
                    manifest.put(JSONObject().put("path", "$rel.jsonl").put("rows", rows.size).put("modified", db.lastModified()))
                }
            }
            for ((name, raw) in extras) {
                if (raw.isBlank()) continue
                val text = scrub(raw, secrets).let { if (it.length > MAX_FILE_BYTES) it.takeLast(MAX_FILE_BYTES.toInt()) else it }
                put("extra/$name", text)
                total += text.length
                manifest.put(JSONObject().put("path", "extra/$name").put("bytes", text.length))
            }
            for (f in candidates) {
                val rel = f.relativeTo(filesDir).invariantSeparatorsPath
                if (total >= MAX_TOTAL_BYTES) { skipped++; continue }
                // Big append-only logs: the newest tail is what matters.
                val raw = if (f.length() > MAX_FILE_BYTES) tail(f, MAX_FILE_BYTES) else f.readText()
                val text = scrub(raw, secrets)
                put("data/$rel", text)
                total += text.length
                count++
                manifest.put(JSONObject().put("path", rel).put("bytes", f.length()).put("truncated", f.length() > MAX_FILE_BYTES)
                    .put("modified", f.lastModified()))
            }
            put("settings.json", settings.toString(2))
            put("manifest.json", JSONObject(meta.toString()).put("createdAt", System.currentTimeMillis())
                .put("files", manifest).put("skippedForSize", skipped)
                .put("excludedDirs", JSONArray(SKIP_DIRS.sorted())).toString(2))
        }
        return Result(out, count, total, skipped)
    }

    /** Known text extensions, or an extension-less file whose first bytes hold no NUL (plain text). */
    internal fun isTextLike(f: File): Boolean {
        val name = f.name.lowercase()
        if (DB_SIDE_SUFFIXES.any { name.endsWith(it) }) return false
        val ext = f.extension.lowercase()
        if (ext in TEXT_EXT) return true
        if (ext.isNotEmpty() || f.length() == 0L) return false
        val head = ByteArray(4_096)
        val n = runCatching { f.inputStream().use { it.read(head) } }.getOrNull() ?: return false
        return n > 0 && (0 until n).none { head[it] == 0.toByte() }
    }

    private fun tail(f: File, bytes: Long): String =
        f.inputStream().use { s ->
            s.skip(f.length() - bytes)
            val text = s.readBytes().toString(Charsets.UTF_8)
            text.substringAfter('\n') // drop the partial first line
        }
}
