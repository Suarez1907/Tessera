package com.suarez.coder.evolution

import com.suarez.coder.data.Settings
import kotlinx.coroutines.delay

data class ModelRef(val id: String, val family: String)

data class Candidate(val candidateId: String, val diff: String, val model: ModelRef, val producedAt: Long)

data class Verdict(val winner: Candidate?, val reason: String, val allReports: Map<String, String>)

/**
 * Best-of-N deterministik doğrulayıcı: her aday sırayla CompiledGuardEngine check → AutoFixer →
 * (sandbox preflight açıksa) sıcak VPS derlemesi zincirinden geçer; ilk geçen aday winner olur.
 * Adaylar arasında :free 3200ms hız freni uygulanır.
 */
class FreeBestOfNVerifier(
    private val settings: Settings,
    private val guardEngineCheck: suspend (candidate: Candidate, changes: List<Triple<String, String?, String?>>) -> Boolean,
    private val autoFixer: suspend (candidate: Candidate, changes: List<Triple<String, String?, String?>>) -> List<Triple<String, String?, String?>> = { _, c -> c },
    private val vpsCompile: suspend (repo: String, branch: String, changes: List<Triple<String, String?, String?>>) -> Boolean = { _, _, _ -> true },
) {
    suspend fun verify(
        repo: String,
        branch: String,
        generateCandidate: suspend (n: Int) -> Candidate,
        changes: List<Triple<String, String?, String?>>,
        n: Int = settings.freeBestOfN.coerceIn(1, 3),
    ): Verdict {
        val reports = mutableMapOf<String, String>()
        val useVps = settings.executionBackend == "sandbox" && settings.sandboxPreflightCompile
        for (i in 1..n) {
            delay(3200L) // :free hız freni
            val candidate = generateCandidate(i)
            val guardOk = guardEngineCheck(candidate, changes)
            if (!guardOk) {
                reports[candidate.candidateId] = "guard_failed"
                continue
            }
            val fixed = autoFixer(candidate, changes)
            if (!useVps) {
                reports[candidate.candidateId] = "ok_no_vps"
                return Verdict(candidate, "vps_skipped", reports)
            }
            val compiled = vpsCompile(repo, branch, fixed)
            if (compiled) {
                reports[candidate.candidateId] = "ok"
                return Verdict(candidate, "passed", reports)
            }
            reports[candidate.candidateId] = "vps_compile_failed"
        }
        return Verdict(null, "all_failed", reports)
    }
}
