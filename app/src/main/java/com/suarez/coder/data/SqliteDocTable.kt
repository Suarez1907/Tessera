package com.suarez.coder.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A small ordered document table in SQLite: (id, pos, json). Replaces whole-file JSON rewrites for the stores that
 * several components update concurrently. Every write is one transaction (a crash never leaves a half-written file),
 * and a single-row update touches one row instead of rewriting the whole list.
 *
 * [open] returns null when SQLite is not usable (plain JVM unit tests): callers keep their JSON file then.
 */
class SqliteDocTable private constructor(private val db: SQLiteDatabase) {

    @Synchronized
    fun readAll(): List<String> {
        val out = ArrayList<String>()
        db.rawQuery("SELECT json FROM docs ORDER BY pos ASC", null).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    @Synchronized
    fun count(): Long = db.rawQuery("SELECT COUNT(*) FROM docs", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }

    /** Replaces every row in one transaction, keeping the given order. */
    @Synchronized
    fun replaceAll(rows: List<Pair<String, String>>) {
        db.beginTransaction()
        try {
            db.delete("docs", null, null)
            rows.forEachIndexed { i, (id, json) ->
                db.insertWithOnConflict("docs", null, values(id, i.toLong(), json), SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Updates one row in place, or appends it at the end. */
    @Synchronized
    fun upsert(id: String, json: String) {
        db.beginTransaction()
        try {
            val updated = db.update("docs", ContentValues().apply { put("json", json) }, "id = ?", arrayOf(id))
            if (updated == 0) {
                val next = db.rawQuery("SELECT COALESCE(MAX(pos), -1) + 1 FROM docs", null).use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
                db.insertWithOnConflict("docs", null, values(id, next, json), SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun values(id: String, pos: Long, json: String) = ContentValues().apply {
        put("id", id)
        put("pos", pos)
        put("json", json)
    }

    companion object {
        private val open = ConcurrentHashMap<String, SqliteDocTable>()

        /** One connection per database file in the process. Null when SQLite is unavailable. */
        fun open(file: File): SqliteDocTable? {
            val key = file.absoluteFile.normalize().path
            open[key]?.let { return it }
            synchronized(open) {
                open[key]?.let { return it }
                val table = runCatching {
                    file.parentFile?.mkdirs()
                    // With unit-test stubs (returnDefaultValues) this returns null instead of throwing.
                    @Suppress("SENSELESS_COMPARISON")
                    val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(file, null) ?: return@runCatching null
                    db.execSQL("CREATE TABLE IF NOT EXISTS docs (id TEXT PRIMARY KEY NOT NULL, pos INTEGER NOT NULL, json TEXT NOT NULL)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS docs_pos ON docs(pos)")
                    SqliteDocTable(db)
                }.getOrNull() ?: return null
                // A store that cannot round-trip a row is not usable (stubbed SQLite).
                val probeOk = runCatching { table.count() >= 0 && table.readAll() != null }.getOrDefault(false)
                if (!probeOk) return null
                open[key] = table
                return table
            }
        }
    }
}
