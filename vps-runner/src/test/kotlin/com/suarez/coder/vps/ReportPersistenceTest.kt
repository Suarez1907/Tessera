package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ReportPersistenceTest {
    @Test
    fun writes_untruncated_report_and_metadata() {
        val dir = Files.createTempDirectory("reports").toFile()
        try {
            val body = "Full review\n" + "x".repeat(8_000)
            val persisted = ReportPersistence.persistFullReport(dir, body)
            assertTrue(java.io.File(persisted.path).isFile)
            assertEquals(body, java.io.File(persisted.path).readText())
            assertEquals(body.length, persisted.bytes)
            assertEquals("Full review", persisted.summary)
            val meta = ReportPersistence.toMetadata(persisted)
            assertEquals("readonly-final-report.md", meta.getString("reportPath"))
            assertEquals("Full review", meta.getString("reportSummary"))
            assertEquals(body.length, meta.getInt("reportBytes"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
