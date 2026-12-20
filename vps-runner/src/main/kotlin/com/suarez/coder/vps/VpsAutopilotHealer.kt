package com.suarez.coder.vps

import com.suarez.coder.autopilot.AutopilotDiagnosis
import com.suarez.coder.autopilot.AutopilotFailureClassifier
import com.suarez.coder.autopilot.AutopilotFailureSource
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.util.UUID

/**
 * Bounded self-healing repair launcher. Always produces a focused [VpsJobSpec]
 * on a new `fix/autopilot-<fingerprint>` branch with `allowAutoMerge=false`
 * and `blockMain=true` (enforced by [VpsJobSpec] getters), so the result is
 * always a human-reviewed Draft PR — never a direct main push or auto-merge.
 */
class VpsAutopilotHealer(
    private val registry: VpsJobRegistry,
    private val ledger: AutopilotLedger,
    private val ciWatcher: VpsGitHubCiWatcher = VpsGitHubCiWatcher(),
    private val jobStarter: (VpsJobRegistry.Job) -> Unit = {},
) {
    sealed class HealOutcome {
        data class Started(
            val jobId: String,
            val branch: String,
            val diagnosis: AutopilotDiagnosis,
        ) : HealOutcome()

        data class NotHealable(
            val diagnosis: AutopilotDiagnosis,
        ) : HealOutcome()

        data class Paused(
            val reason: String,
        ) : HealOutcome()

        data class Cooldown(
            val retryAfterMs: Long,
            val fingerprint: String,
        ) : HealOutcome()

        data class QuotaExceeded(
            val activeCount: Int,
            val maxActive: Int,
        ) : HealOutcome()

        data class Invalid(
            val message: String,
        ) : HealOutcome()

        data class Failed(
            val jobId: String,
        ) : HealOutcome()
    }

    suspend fun heal(
        repo: String,
        baseBranch: String = "main",
        log: String = "",
        commitSha: String = "",
        githubToken: String = "",
        source: AutopilotFailureSource = AutopilotFailureSource.CI_RUN,
        maxHealAttempts: Int = DEFAULT_MAX_HEAL_ATTEMPTS,
        bindings: List<VpsModelBinding> = emptyList(),
        apiKey: String = "",
        baseUrl: String = "",
        model: String = "",
        jobId: String = "",
    ): HealOutcome {
        val cleanRepo = repo.trim()
        if (cleanRepo.isBlank()) return HealOutcome.Invalid("repo alanı zorunlu")
        val base = baseBranch.trim().ifBlank { "main" }
        if (base.equals("master", true)) return HealOutcome.Invalid("baseBranch master olamaz; blockMain=true")
        val attempts = maxHealAttempts.coerceIn(1, 3)
        // Async HTTP callers pre-generate the id so the 202 response can carry it; blank -> generate here.
        val effectiveJobId =
            jobId.trim().ifBlank {
                "job-" +
                    UUID
                        .randomUUID()
                        .toString()
                        .replace("-", "")
                        .take(12)
            }

        var effectiveLog = log
        if (effectiveLog.isBlank() && commitSha.isNotBlank() && githubToken.isNotBlank()) {
            val watched =
                try {
                    ciWatcher.watch(cleanRepo, commitSha.trim(), githubToken.trim())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
            effectiveLog = watched?.detail.orEmpty()
        }
        if (effectiveLog.isBlank()) {
            val d = AutopilotFailureClassifier.classify("", source)
            return HealOutcome.NotHealable(d)
        }

        val diagnosis = AutopilotFailureClassifier.classify(effectiveLog, source)
        if (!diagnosis.healable) return HealOutcome.NotHealable(diagnosis)

        when (val admission = ledger.tryAdmit(cleanRepo, diagnosis.fingerprint, effectiveJobId)) {
            is AutopilotLedger.Admission.Paused -> return HealOutcome.Paused(admission.reason)
            is AutopilotLedger.Admission.Cooldown -> return HealOutcome.Cooldown(admission.retryAfterMs, diagnosis.fingerprint)
            is AutopilotLedger.Admission.QuotaExceeded -> return HealOutcome.QuotaExceeded(admission.activeCount, admission.maxActive)
            is AutopilotLedger.Admission.Admitted -> Unit
        }

        val branch = "fix/autopilot-" + diagnosis.fingerprint.take(8)
        val spec =
            VpsJobSpec(
                repo = cleanRepo,
                baseBranch = base,
                newBranch = branch,
                prompt = repairPrompt(diagnosis, attempts),
                bindings = bindings,
                githubToken = githubToken.trim(),
                apiKey = apiKey,
                baseUrl = baseUrl.trim().trimEnd('/'),
                model = model.trim(),
                waitForCi = true,
                maxCiRepairCycles = attempts,
                readOnly = false,
            )
        check(!spec.allowAutoMerge && spec.blockMain) { "red lines violated" }
        check(spec.newBranch != "main" && spec.newBranch != "master") { "blockMain violated" }

        val job = registry.create(spec, effectiveJobId)
        job.emit(
            "autopilot_heal",
            JSONObject()
                .put("jobId", effectiveJobId)
                .put("repo", cleanRepo)
                .put("branch", branch)
                .put("baseBranch", base)
                .put("fingerprint", diagnosis.fingerprint)
                .put("category", diagnosis.category.name)
                .put("healable", diagnosis.healable)
                .put("primaryFile", diagnosis.primaryFile ?: JSONObject.NULL)
                .put("primaryLine", diagnosis.primaryLine ?: JSONObject.NULL)
                .put("failingSymbol", diagnosis.failingSymbol ?: JSONObject.NULL)
                .put("allowAutoMerge", false)
                .put("blockMain", true)
                .put("draftPr", true)
                .put("maxHealAttempts", attempts),
        )
        try {
            jobStarter(job)
        } catch (ce: CancellationException) {
            ledger.complete(cleanRepo, diagnosis.fingerprint, effectiveJobId, "cancelled")
            registry.finish(job, "cancelled", JSONObject().put("message", "Autopilot işi başlatılmadan iptal edildi."))
            spec.wipeSecrets()
            throw ce
        } catch (_: Throwable) {
            ledger.complete(cleanRepo, diagnosis.fingerprint, effectiveJobId, "error")
            registry.finish(job, "error", JSONObject().put("message", "Autopilot işi başlatılamadı."))
            spec.wipeSecrets()
            return HealOutcome.Failed(effectiveJobId)
        }
        return HealOutcome.Started(effectiveJobId, branch, diagnosis)
    }

    companion object {
        const val DEFAULT_MAX_HEAL_ATTEMPTS = 2

        fun repairPrompt(
            diagnosis: AutopilotDiagnosis,
            maxHealAttempts: Int,
        ): String =
            buildString {
                appendLine("[SELF-HEALING AUTOPILOT — bounded repair, maxHealAttempts=${maxHealAttempts.coerceIn(1, 3)}]")
                appendLine("Category: ${diagnosis.category.name} · fingerprint: ${diagnosis.fingerprint}")
                appendLine("Summary: ${diagnosis.summary}")
                diagnosis.primaryFile?.let { appendLine("Primary file: $it${diagnosis.primaryLine?.let { l -> ":$l" } ?: ""}") }
                diagnosis.failingSymbol?.let { appendLine("Failing symbol: $it") }
                diagnosis.recommendedGradleTask?.let { appendLine("Recommended verification task: $it") }
                appendLine("Redacted excerpt:")
                appendLine(diagnosis.redactedExcerpt.take(2_000))
                appendLine("Fix ONLY the diagnosed failure above; keep the change minimal and focused.")
                appendLine("Never push directly to main/master. allowAutoMerge=false, blockMain=true.")
                appendLine("Result must be a human-reviewed Draft PR; do not enable auto-merge.")
            }.trimEnd()
    }
}
