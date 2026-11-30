package com.suarez.coder.agent

import com.suarez.coder.diff.SearchReplace
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.harness.PreFlightValidator
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.security.ArchitecturalImmunity
import com.suarez.coder.validate.CodeValidator
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/**
 * Best-of-N Worktree Turnuvası (Upgrade #3).
 *
 * Birden fazla model/sıcaklık adayının ürettiği dosya yamalarını (varsa VPS üzerinde izole
 * `git worktree` + canlı derleyici tanılaması ile) paralel doğrular; mevcut `Candidates`
 * oylama/sıralama motorunu kullanarak geçen, değişmez/bağışıklık kapılarından temiz çıkan,
 * en yüksek oylu ve en küçük satır farkına sahip yamayı seçer.
 */
object WorktreeTournament {

    data class PatchCandidate(
        val label: String,
        val files: Map<String, String?>,
    )

    data class EvaluatedCandidate(
        val index: Int,
        val label: String,
        val files: Map<String, String?>,
        val localOk: Boolean,
        val vpsOk: Boolean?,
        val proofClean: Boolean,
        val immunityClean: Boolean,
        val lineDelta: Int,
        val votes: Int,
        val reason: String,
    ) {
        val passes: Boolean get() = localOk && (vpsOk != false) && proofClean && immunityClean
    }

    data class TournamentOutcome(
        val winner: EvaluatedCandidate,
        val ranked: List<EvaluatedCandidate>,
    ) {
        fun summary(): String = buildString {
            append("Worktree Turnuvası (${ranked.size} aday): kazanan=#${winner.index} (${winner.label}, ")
            append("passes=${winner.passes}, oy=${winner.votes}, satır=${winner.lineDelta})")
            if (!winner.reason.isBlank()) append(" [${winner.reason}]")
        }
    }

    /**
     * Adayları paralel olarak yerel statik kapılardan ve (verilirse) VPS worktree tanılamasından geçirip sıralar.
     * En az bir aday verilmelidir.
     */
    suspend fun evaluateAndSelect(
        candidates: List<PatchCandidate>,
        beforeFiles: Map<String, String?> = emptyMap(),
        invariants: List<InvariantMiner.Invariant> = emptyList(),
        immunityStore: ArchitecturalImmunity.Store? = null,
        vpsVerifier: (suspend (worktreeId: String, nonDeletedFiles: Map<String, String>) -> Boolean?)? = null,
    ): TournamentOutcome {
        require(candidates.isNotEmpty()) { "Turnuva için en az 1 aday gereklidir." }

        val fingerprints = candidates.map { Candidates.fingerprint(it.files) }
        val voteCounts = fingerprints.groupingBy { it }.eachCount()

        val evaluated = coroutineScope {
            candidates.mapIndexed { idx, candidate ->
                async {
                    evaluateOne(
                        index = idx,
                        candidate = candidate,
                        votes = voteCounts[fingerprints[idx]] ?: 1,
                        beforeFiles = beforeFiles,
                        invariants = invariants,
                        immunityStore = immunityStore,
                        vpsVerifier = vpsVerifier,
                    )
                }
            }.map { it.await() }
        }

        val scored = evaluated.map { e ->
            Candidates.Scored(
                index = e.index,
                passes = e.passes,
                reviewOk = e.proofClean && e.immunityClean,
                votes = e.votes,
                size = e.lineDelta,
            )
        }
        val order = Candidates.rank(scored).map { it.index }
        val ranked = order.map { idx -> evaluated.first { it.index == idx } }
        return TournamentOutcome(winner = ranked.first(), ranked = ranked)
    }

    /**
     * VPS `HotSandboxBackend` üzerinde her aday için geçici izole `git worktree` oluşturup canlı derleme/LSP
     * tanılaması çalıştıran varsayılan doğrulayıcı.
     */
    fun hotSandboxVerifier(
        backend: HotSandboxBackend,
        repo: String,
        branch: String,
        runId: String = java.util.UUID.randomUUID().toString().take(8),
    ): suspend (String, Map<String, String>) -> Boolean? = { worktreeSuffix, files ->
        if (files.isEmpty()) {
            true
        } else {
            val wtId = "tour-$runId-$worktreeSuffix"
            val created = runCatching { backend.createWorktree(repo, branch, wtId) }.getOrNull()
            try {
                if (created == null) null
                else {
                    val diag = runCatching { backend.checkDiagnostics(repo, branch, files, wtId) }.getOrNull()
                    diag?.let { it.ok && it.diagnostics.none { d -> d.severity == "error" } }
                }
            } finally {
                if (created != null) {
                    withContext(NonCancellable) {
                        runCatching { backend.removeWorktree(wtId) }
                    }
                }
            }
        }
    }

    private suspend fun evaluateOne(
        index: Int,
        candidate: PatchCandidate,
        votes: Int,
        beforeFiles: Map<String, String?>,
        invariants: List<InvariantMiner.Invariant>,
        immunityStore: ArchitecturalImmunity.Store?,
        vpsVerifier: (suspend (String, Map<String, String>) -> Boolean?)?,
    ): EvaluatedCandidate {
        val reasons = ArrayList<String>()
        var localOk = candidate.files.isNotEmpty()
        if (!localOk) reasons += "boş yama"

        val changes = ArrayList<Triple<String, String?, String?>>(candidate.files.size)
        var lineDelta = 0
        for ((path, after) in candidate.files) {
            val before = beforeFiles[path]
            changes += Triple(path, before, after)
            val (added, removed) = SearchReplace.lineDelta(before, after)
            lineDelta += added + removed
            if (after != null) {
                val cvErr = CodeValidator.validate(path, before, after)
                if (cvErr != null) {
                    localOk = false
                    reasons += "$path: $cvErr"
                }
                val pf = PreFlightValidator.check(path, before, after)
                if (pf.isNotEmpty()) {
                    localOk = false
                    reasons += pf.joinToString("; ") { "$path[${it.rule}]" }
                }
            }
        }

        val proof = ProofCarryingPatchGate.verifyChanges(changes, invariants)
        val proofClean = !proof.blocked
        if (!proofClean) reasons += "değişmez ihlali (${proof.brokenInvariants.size})"

        val immunityHits = immunityStore?.checkAll(changes).orEmpty()
        val immunityClean = immunityHits.isEmpty()
        if (!immunityClean) reasons += "mimari bağışıklık (${immunityHits.size})"

        val nonDeleted = candidate.files.mapNotNull { (k, v) -> if (v != null) k to v else null }.toMap()
        val vpsOk = if (localOk && proofClean && immunityClean && vpsVerifier != null) {
            runCatching { vpsVerifier("c$index", nonDeleted) }.getOrNull()
        } else {
            null
        }
        if (vpsOk == false) reasons += "VPS derleme/LSP hatası"

        return EvaluatedCandidate(
            index = index,
            label = candidate.label,
            files = candidate.files,
            localOk = localOk,
            vpsOk = vpsOk,
            proofClean = proofClean,
            immunityClean = immunityClean,
            lineDelta = lineDelta,
            votes = votes,
            reason = reasons.joinToString(" | ").take(240),
        )
    }
}
