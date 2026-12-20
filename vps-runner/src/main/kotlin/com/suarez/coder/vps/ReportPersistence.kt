package com.suarez.coder.vps

import org.json.JSONObject
import java.io.File

/**
 * readOnly / review işlerinde kesilmemiş final raporu job reports dizinine yazar.
 */
object ReportPersistence {
    data class PersistedReport(
        val path: String,
        val summary: String,
        val bytes: Int,
    )

    fun persistFullReport(
        reportsDir: File,
        report: String,
        fileName: String = "readonly-final-report.md",
    ): PersistedReport {
        reportsDir.mkdirs()
        val dest = File(reportsDir, fileName)
        dest.writeText(report)
        val summary =
            report
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotBlank() }
                ?.take(200)
                .orEmpty()
                .ifBlank { "readOnly report (${report.length} chars)" }
        return PersistedReport(
            path = dest.absolutePath,
            summary = summary,
            bytes = report.length,
        )
    }

    fun toMetadata(persisted: PersistedReport): JSONObject =
        JSONObject()
            .put("reportPath", File(persisted.path).name)
            .put("reportSummary", VpsOutputRedactor.text(persisted.summary))
            .put("reportBytes", persisted.bytes)
}
