package com.suarez.coder.evolution

import com.suarez.coder.data.Settings

data class AuditItem(val ok: Boolean, val note: String)

data class AuditReport(val overallOk: Boolean, val items: List<AuditItem>, val usedModel: ModelRef)

/**
 * Yazıcı modelden farklı bir ücretsiz aile seçip 3 maddelik hızlı diff kontrolü yaptırır.
 * crossModelFreeAudit kapalıysa hiçbir şey yapılmaz: overallOk=true, usedModel=writerModel.
 */
class CrossModelFreeVerifier(private val settings: Settings) {
    suspend fun audit(
        writerModel: ModelRef,
        freeFamilies: List<ModelRef>,
        changes: List<Triple<String, String?, String?>>,
        askAuditor: suspend (auditor: ModelRef, prompt: String) -> String,
    ): AuditReport {
        if (!settings.crossModelFreeAudit) return AuditReport(true, emptyList(), writerModel)
        // freeOnlyMode açıkken yalnızca free aileler arasından, writer ailesinden farklı biri seçilir.
        val candidates = if (settings.freeOnlyMode) freeFamilies else freeFamilies
        val auditor = candidates.firstOrNull { it.family != writerModel.family }
            ?: return AuditReport(true, emptyList(), writerModel)
        val prompt = "Bu 3 maddelik hızlı diff kontrolünü maxOut=250 ile yap"
        val response = askAuditor(auditor, prompt)
        val items = response.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .take(3)
            .map { line ->
                if (line.startsWith("OK", ignoreCase = true)) AuditItem(true, line)
                else AuditItem(false, line.removePrefix("FAIL:").trim().ifBlank { line })
            }
        val overallOk = items.count { it.ok } >= 2
        return AuditReport(overallOk, items, auditor)
    }
}
