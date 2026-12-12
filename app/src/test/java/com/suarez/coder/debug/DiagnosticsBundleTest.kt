package com.suarez.coder.debug

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedOutputStream
import java.io.File
import java.util.zip.ZipFile

class DiagnosticsBundleTest {
    @get:Rule val tmp = TemporaryFolder()

    private val qwenKey = "qw-" + "Q1w2E3r4T5y6U7i8O9p0"
    private val ghToken = "ghp_" + "abcdefghijklmnopqrstuvwxyz0123456789"

    @Test fun measurementsGoInAndNoCredentialLeaves() {
        val files = tmp.newFolder("files")
        files.resolve("evolution").mkdirs()
        files.resolve("evolution/curve.csv").writeText("round,date,axis\n1,2026-12-12,5\n")
        files.resolve("evolution/traces.jsonl").writeText("""{"task":"x","note":"token $ghToken used"}""" + "\n")
        files.resolve("bots").mkdirs()
        files.resolve("bots/profile.json").writeText("""{"name":"b","apiKey":"$qwenKey","model":"qwen/x"}""")
        files.resolve("models").mkdirs()
        files.resolve("models/big.json").writeText("{}")
        val prefs =
            mapOf(
                "qwen_key" to qwenKey,
                "github_token" to ghToken,
                "evo_model_ref" to "qwen/qwen3-coder",
                "evo_daily_budget" to 1.5f,
                "role_bindings" to """[{"role":"worker","apiKey":"$qwenKey"}]""",
            )
        val secrets = DiagnosticsBundle.secretValues(prefs)
        val r = DiagnosticsBundle.build(files, tmp.root.resolve("out.zip"), DiagnosticsBundle.safeSettings(prefs, secrets), secrets)

        val zip = ZipFile(r.file)
        val names = zip.entries().toList().map { it.name }
        assertTrue(names.contains("data/evolution/curve.csv"))
        assertTrue(names.contains("data/evolution/traces.jsonl"))
        assertFalse("binary/model stores are skipped", names.any { it.startsWith("data/models/") })
        val all = names.joinToString("\n") { zip.getInputStream(zip.getEntry(it)).readBytes().toString(Charsets.UTF_8) }
        assertFalse(all.contains(qwenKey))
        assertFalse(all.contains(ghToken))
        val settings = zip.getInputStream(zip.getEntry("settings.json")).readBytes().toString(Charsets.UTF_8)
        assertTrue(settings.contains("qwen/qwen3-coder"))
        assertFalse(settings.contains("qwen_key"))
        assertEquals(3, r.files)
    }

    /** Reads one ZIP entry fully as UTF-8 text. */
    private fun entryText(
        zip: ZipFile,
        name: String,
    ): String = zip.getInputStream(zip.getEntry(name)).use { it.readBytes().toString(Charsets.UTF_8) }

    /** Writes a file of exactly [size] bytes: a [tag] header line, then 'x' filler lines. ASCII only, so chars == bytes and scrubbing is a no-op. */
    private fun writeExactSizeFile(
        file: File,
        size: Long,
        tag: String,
    ) {
        val line = ByteArray(64) { 'x'.code.toByte() }.also { it[63] = '\n'.code.toByte() }
        BufferedOutputStream(file.outputStream()).use { out ->
            val header = "$tag\n".toByteArray(Charsets.UTF_8)
            out.write(header)
            var remaining = size - header.size
            while (remaining >= line.size) {
                out.write(line)
                remaining -= line.size
            }
            if (remaining > 0) {
                if (remaining > 1) out.write(ByteArray((remaining - 1).toInt()) { 'x'.code.toByte() })
                out.write('\n'.code)
            }
        }
        assertEquals(size, file.length())
    }

    @Test fun fileOver4MbKeepsOnlyLast4Mb() {
        val files = tmp.newFolder("files")
        val big = files.resolve("big.log")
        val headMarker = "HEADMARKER-START-DO-NOT-INCLUDE"
        val tailMarker = "TAILMARKER-END-INTACT"
        // Head line, then 64-byte filler lines until past 4 MiB + slack, then a distinct final line.
        // Frequent newlines matter: production drops the partial first line of the tail slice.
        val fillerLine = ByteArray(64) { 'a'.code.toByte() }.also { it[63] = '\n'.code.toByte() }
        BufferedOutputStream(big.outputStream()).use { out ->
            out.write("$headMarker\n".toByteArray(Charsets.UTF_8))
            var written = headMarker.length + 1L
            val target = DiagnosticsBundle.MAX_FILE_BYTES + 128L * 1024
            while (written <= target) {
                out.write(fillerLine)
                written += fillerLine.size
            }
            out.write("$tailMarker\n".toByteArray(Charsets.UTF_8))
        }
        assertTrue(big.length() > DiagnosticsBundle.MAX_FILE_BYTES)

        val r = DiagnosticsBundle.build(files, tmp.root.resolve("out.zip"), JSONObject(), emptyList())
        assertEquals(1, r.files)
        assertEquals(0, r.skipped)

        ZipFile(r.file).use { zip ->
            val entry = entryText(zip, "data/big.log")
            val entryBytes = entry.toByteArray(Charsets.UTF_8)
            // Independently recompute the documented tail: last MAX_FILE_BYTES bytes, partial first line dropped.
            val raw = big.readBytes()
            val expected =
                raw
                    .copyOfRange(raw.size - DiagnosticsBundle.MAX_FILE_BYTES.toInt(), raw.size)
                    .toString(Charsets.UTF_8)
                    .substringAfter('\n')
            assertEquals(expected, entry)
            assertTrue(entryBytes.size <= DiagnosticsBundle.MAX_FILE_BYTES)
            assertFalse("head of the file must not be included", entry.contains(headMarker))
            assertTrue("tail marker must survive intact", entry.contains(tailMarker))
            assertTrue(entry.endsWith("$tailMarker\n"))

            val manifest = JSONObject(entryText(zip, "manifest.json"))
            val filesArr = manifest.getJSONArray("files")
            assertEquals(1, filesArr.length())
            val m = filesArr.getJSONObject(0)
            assertEquals("big.log", m.getString("path"))
            assertEquals(big.length(), m.getLong("bytes"))
            assertTrue("manifest must flag truncation", m.getBoolean("truncated"))
            assertEquals(0, manifest.getInt("skippedForSize"))
        }
    }

    @Test fun totalOver40MbSkipsRemainingFilesAtBoundary() {
        val files = tmp.newFolder("files")
        // 12 files of exactly MAX_FILE_BYTES each (not over it, so none is tail-truncated).
        // Distinct lastModified (newest = highest index) fixes production's newest-first order:
        // the 10 newest fill exactly 40 MiB, the 2 oldest are then skipped by the >= MAX_TOTAL_BYTES check.
        val count = 12
        val baseModified = 1_700_000_000_000L
        for (i in 0 until count) {
            val name = "f%02d.log".format(i)
            val f = files.resolve(name)
            writeExactSizeFile(f, DiagnosticsBundle.MAX_FILE_BYTES, "FILE%02d-START".format(i))
            assertTrue(f.setLastModified(baseModified + i * 10_000L))
        }
        val kept = (2 until count).map { "f%02d.log".format(it) } // f02..f11, newest first
        val dropped = listOf("f00.log", "f01.log")

        val r = DiagnosticsBundle.build(files, tmp.root.resolve("out.zip"), JSONObject(), emptyList())
        assertEquals(kept.size, r.files)
        assertEquals(dropped.size, r.skipped)
        assertEquals(DiagnosticsBundle.MAX_TOTAL_BYTES, r.bytes)

        ZipFile(r.file).use { zip ->
            val names = zip.entries().toList().map { it.name }
            for (name in kept) assertTrue("expected $name in bundle", names.contains("data/$name"))
            for (name in dropped) assertFalse("expected $name skipped for size", names.contains("data/$name"))
            // Bundle stays readable and the collected raw data content never exceeds the 40 MiB total limit.
            var dataBytes = 0L
            for (name in kept) {
                val text = entryText(zip, "data/$name")
                assertEquals(DiagnosticsBundle.MAX_FILE_BYTES, text.length.toLong())
                assertTrue(text.startsWith("FILE"))
                dataBytes += text.toByteArray(Charsets.UTF_8).size
            }
            assertEquals(DiagnosticsBundle.MAX_TOTAL_BYTES, dataBytes)
            assertTrue(dataBytes <= DiagnosticsBundle.MAX_TOTAL_BYTES)

            val manifest = JSONObject(entryText(zip, "manifest.json"))
            assertEquals(dropped.size, manifest.getInt("skippedForSize"))
            val filesArr = manifest.getJSONArray("files")
            assertEquals(kept.size, filesArr.length())
            for (idx in 0 until filesArr.length()) {
                val m = filesArr.getJSONObject(idx)
                assertEquals(DiagnosticsBundle.MAX_FILE_BYTES, m.getLong("bytes"))
                assertFalse("files at (not over) 4 MiB are not truncated", m.getBoolean("truncated"))
            }
            // settings.json is still written after the data files.
            assertTrue(names.contains("settings.json"))
            assertTrue(names.contains("manifest.json"))
        }
    }

    @Test fun sqliteStoresOtherTextFilesAndExtrasGoIn_secretsStillMasked() {
        val files = tmp.newFolder("files2")
        files.resolve("bots").mkdirs()
        files.resolve("bots/queue.db").writeBytes(byteArrayOf(0x53, 0x51, 0x4c, 0x00, 0x01))
        files.resolve("bots/queue.db-wal").writeBytes(byteArrayOf(0x00, 0x01))
        files.resolve("evolution").mkdirs()
        files.resolve("evolution/state.yaml").writeText("round: 4\n")
        files.resolve("evolution/NOTES").writeText("plain text without extension\n")
        files.resolve("evolution/blob").writeBytes(byteArrayOf(0x01, 0x00, 0x02))
        val prefs = mapOf("qwen_key" to qwenKey)
        val secrets = DiagnosticsBundle.secretValues(prefs)
        val r =
            DiagnosticsBundle.build(
                files,
                tmp.root.resolve("out2.zip"),
                DiagnosticsBundle.safeSettings(prefs, secrets),
                secrets,
                dbReader = { f -> if (f.name == "queue.db") listOf("""{"id":"1","note":"key $qwenKey"}""") else null },
                extras = mapOf("logcat.txt" to "E/Tessera: boom $qwenKey", "vps/gardener-status.json" to "HTTP 200\n{\"rounds\":3}"),
            )
        val zip = ZipFile(r.file)
        val names = zip.entries().toList().map { it.name }
        assertTrue(names.toString(), names.contains("data/bots/queue.db.jsonl"))
        assertFalse(names.any { it.endsWith(".db-wal") || it.endsWith("queue.db") })
        assertTrue(names.contains("data/evolution/state.yaml"))
        assertTrue(names.contains("data/evolution/NOTES"))
        assertFalse("binary extension-less files stay out", names.contains("data/evolution/blob"))
        assertTrue(entryText(zip, "extra/logcat.txt").contains("boom"))
        assertTrue(entryText(zip, "extra/vps/gardener-status.json").contains("rounds"))
        val all = names.joinToString("\n") { entryText(zip, it) }
        assertFalse(all.contains(qwenKey))
        assertTrue(entryText(zip, "manifest.json").contains("excludedDirs"))
    }
}

