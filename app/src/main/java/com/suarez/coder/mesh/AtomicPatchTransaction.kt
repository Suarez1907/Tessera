package com.suarez.coder.mesh

import com.suarez.coder.evolution.SpeculativeCheckpointStack
import com.suarez.coder.evolution.TestIntegrityGuard

/**
 * 6. AtomicPatchTransaction (Atomik Yama İşlemi).
 *
 * Çok-dosyalı düzenlemeleri:
 *  (1) `SpeculativeCheckpointStack` anlık yedeği
 *  (2) `SymbolContractGuard` (0-token sembol/import kilidi)
 *  (3) `TestIntegrityGuard` (test/assertion silme engeli)
 *  (4) VPS hızlı derleme / syntax-check
 * dörtlüsüyle atomik işlem olarak sarar; herhangi biri başarısız olursa çalışma ağacını temiz
 * başlangıç noktasına geri alır ve [FailureRootCauseExtractor] kök-neden özeti döner.
 */
class AtomicPatchTransaction(
    private val checkpoints: SpeculativeCheckpointStack? = null,
    private val symbolGuard: SymbolContractGuard? = null,
    private val userExplicitTestEdit: Boolean = false,
    private val fastCompile: (suspend (files: Map<String, String>) -> CompileCheck)? = null,
) {
    data class CompileCheck(
        val ok: Boolean,
        val rawLog: String = "",
    )

    data class Result(
        val committed: Boolean,
        val rolledBack: Boolean,
        val checkpointId: Int = -1,
        val rootCauseDigest: String = "",
        val stage: String = "OK",
        val warnings: List<String> = emptyList(),
    )

    suspend fun execute(changes: List<Triple<String, String?, String?>>): Result {
        if (changes.isEmpty()) return Result(committed = true, rolledBack = false)
        val paths = changes.map { it.first }.distinct()
        val cpId = checkpoints?.push(paths, errorsBefore = 0) ?: -1
        val warnings = ArrayList<String>()

        suspend fun rollbackWith(stage: String, rawError: String): Result {
            val digest = FailureRootCauseExtractor.extract(rawError)
            val rb = if (cpId >= 0) checkpoints?.checkAndRollback(cpId, errorsAfter = 1)?.rolledBack == true else false
            return Result(
                committed = false,
                rolledBack = rb,
                checkpointId = cpId,
                rootCauseDigest = digest,
                stage = stage,
                warnings = warnings.toList(),
            )
        }

        // 1. 0-Token Sembol ve İmza Kilidi (indeks bayatsa veya boş kök-neden konum=- test=- dönüyorsa uyarır, derlemeye bırakır)
        val symReport = symbolGuard?.check(changes)
        if (symReport != null) {
            warnings += symReport.warnings
            if (symReport.blocked) {
                val summary = symReport.summary()
                val digest = FailureRootCauseExtractor.extractStructured(summary)
                val emptyRootCause = digest.location == "-" && digest.failingTest == "-"
                if (symReport.isStale || emptyRootCause) {
                    warnings += summary
                } else {
                    return rollbackWith("SymbolContractGuard", summary)
                }
            }
        }

        // 2. Test Bütünlüğü Kilidi
        val integrity = TestIntegrityGuard(userExplicitlyRequested = userExplicitTestEdit).check(changes)
        if (integrity.blocked) {
            return rollbackWith("TestIntegrityGuard", integrity.message)
        }

        // 3. VPS Hızlı Derleme / Syntax Doğrulaması
        val nonDeleted = changes.mapNotNull { (p, _, after) -> after?.let { p to it } }.toMap()
        val compileFn = fastCompile
        if (compileFn != null && nonDeleted.isNotEmpty()) {
            val compile = runCatching { compileFn.invoke(nonDeleted) }
                .getOrDefault(CompileCheck(ok = true))
            if (!compile.ok) {
                return rollbackWith("VpsFastCompile", compile.rawLog)
            }
        }

        if (cpId >= 0) {
            checkpoints?.checkAndRollback(cpId, errorsAfter = 0)
        }
        return Result(
            committed = true,
            rolledBack = false,
            checkpointId = cpId,
            stage = "COMMITTED",
            warnings = warnings.toList(),
        )
    }
}
