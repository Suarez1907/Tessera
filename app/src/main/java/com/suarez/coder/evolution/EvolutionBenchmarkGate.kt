package com.suarez.coder.evolution

import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.reflex.ReflexCompiler
import com.suarez.coder.reflex.ReflexExecutor
import com.suarez.coder.security.ArchitecturalImmunity

/**
 * Kanıtlı Öz-Evrim Benchmark Kapısı (`EvolutionBenchmarkGate`).
 *
 * Üretilen antikor kurallarını (`ImmunityRule`), refleks programlarını (`ReflexProgram`) veya
 * istem mutasyonlarını (`PromptEvolver`) canlıya almadan önce geçmiş oturum izleri ve kontrol
 * örnekleri üzerinde sıfır LLM maliyetiyle sınar: yanlış pozitif veya regresyon üreten adayı eler.
 */
object EvolutionBenchmarkGate {

    data class BenchmarkVerdict(
        val approved: Boolean,
        val caughtFailures: Int,
        val falsePositives: Int,
        val reason: String,
    )

    fun evaluateImmunityRule(
        rule: ArchitecturalImmunity.ImmunityRule,
        traces: List<SessionTrace>,
    ): BenchmarkVerdict {
        val anti = rule.forbiddenAntiPattern.trim()
        if (anti.length < 4 || rule.triggerPattern.isBlank()) {
            return BenchmarkVerdict(false, 0, 0, "Aşırı geniş veya boş kural kalıbı reddedildi.")
        }
        val re = runCatching { Regex(anti, RegexOption.IGNORE_CASE) }.getOrNull()
        val passed = traces.filter { it.success }
        val failed = traces.filter { !it.success }

        var falsePositives = 0
        for (t in passed) {
            val corpus = (t.failureWindows + t.diffErrorSamples).joinToString("\n")
            if (corpus.isNotBlank() && (re?.containsMatchIn(corpus) == true || corpus.contains(anti, ignoreCase = true))) {
                falsePositives++
            }
        }
        var caught = 0
        val trigRe = runCatching { Regex(rule.triggerPattern, RegexOption.IGNORE_CASE) }.getOrNull()
        for (t in failed) {
            val corpus = (t.ciSignatures + t.failureWindows + t.diffErrorSamples).joinToString("\n")
            if (corpus.isNotBlank() && (
                    trigRe?.containsMatchIn(corpus) == true ||
                        corpus.contains(rule.triggerPattern, ignoreCase = true) ||
                        re?.containsMatchIn(corpus) == true
                    )
            ) {
                caught++
            }
        }
        if (falsePositives > 0) {
            return BenchmarkVerdict(false, caught, falsePositives, "Yeşil oturum izlerinde $falsePositives yanlış pozitif üretti.")
        }
        val ok = caught >= 1 || rule.confidence >= ArchitecturalImmunity.DEFAULT_CONFIDENCE_THRESHOLD
        val reason = if (ok) "Benchmark geçti (yakalanan=$caught, FP=0)." else "Düşük güven ve eşleşen başarısız iz yok."
        return BenchmarkVerdict(ok, caught, 0, reason)
    }

    fun evaluateReflexPromotion(
        candidate: ReflexCompiler.ReflexProgram,
        positiveExamples: List<ReflexCompiler.ReplayExample>,
        negativeControls: List<ReflexCompiler.ReplayExample> = emptyList(),
        invariants: List<InvariantMiner.Invariant> = emptyList(),
    ): BenchmarkVerdict {
        val compiled = ReflexCompiler.compileAndVerify(candidate, positiveExamples)
        if (!compiled.accepted) {
            return BenchmarkVerdict(false, 0, 0, compiled.reason)
        }
        val activeProbe = candidate.copy(status = ReflexCompiler.Status.ACTIVE)
        var fp = 0
        for (neg in negativeControls) {
            val res = ReflexExecutor.tryExecute(neg.request, listOf(activeProbe), neg.filesBefore, invariants)
            if (res.matched && res.succeeded) fp++
        }
        if (fp > 0) {
            return BenchmarkVerdict(false, compiled.passedExamples, fp, "Negatif kontrol örneklerinde $fp istenmeyen eşleşme.")
        }
        for (pos in positiveExamples) {
            val res = ReflexExecutor.tryExecute(pos.request, listOf(activeProbe), pos.filesBefore, invariants)
            if (!res.succeeded) {
                return BenchmarkVerdict(false, compiled.passedExamples, 0, "Kanıt kapısı veya PreFlight doğrulaması başarısız: ${res.reason}")
            }
            val preflight = res.staged.edits().flatMap { e -> PreFlightValidator.check(e.path, e.before, e.after) }
            if (preflight.isNotEmpty() || (invariants.isNotEmpty() && ProofCarryingPatchGate.verify(res.staged, invariants).blocked)) {
                return BenchmarkVerdict(false, compiled.passedExamples, 0, "Refleks yaması kanıt/ön-kontrol kapısından geçemedi.")
            }
        }
        return BenchmarkVerdict(true, compiled.passedExamples, 0, "Refleks terfi benchmarkı %100 geçti (${compiled.passedExamples} pozitif, 0 FP).")
    }

    fun evaluatePromptSection(
        sectionId: String,
        current: String,
        candidate: String,
        traces: List<SessionTrace>,
    ): BenchmarkVerdict {
        val cleaned = PromptEvolver.clean(sectionId, candidate, current)
            ?: return BenchmarkVerdict(false, 0, 0, "İstem mutasyonu güvenlik/uzunluk kurallarını korumadı.")
        val failed = traces.count { !it.success }
        val minKeep = (current.length * 0.35).toInt().coerceAtLeast(24)
        if (cleaned.length < minKeep) {
            return BenchmarkVerdict(false, 0, 1, "İstem mutasyonu kritik talimatları aşırı kırptı.")
        }
        return BenchmarkVerdict(true, failed, 0, "İstem mutasyonu benchmark ön elemesinden geçti ($failed başarısız iz hedeflendi).")
    }
}
