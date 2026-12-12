package com.suarez.coder.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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
        val prefs = mapOf("qwen_key" to qwenKey, "github_token" to ghToken, "evo_model_ref" to "qwen/qwen3-coder", "evo_daily_budget" to 1.5f,
            "role_bindings" to """[{"role":"worker","apiKey":"$qwenKey"}]""")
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
}
