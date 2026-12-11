package com.suarez.coder.evolution

import com.suarez.coder.evolution.EvolutionProposalStore.OpenedEvolutionPr
import com.suarez.coder.evolution.EvolutionProposalStore.ProposalSource
import com.suarez.coder.evolution.EvolutionProposalStore.UnifiedEvolutionProposal
import com.suarez.coder.tools.GitHub
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * `PR Onayla` aksiyonu için gerçek GitHub dal + commit + Taslak PR (`draft = true`) oluşturucu.
 *
 * Kırmızı çizgiler:
 *  - `allowAutoMerge` daima `false` kalır; asla merge çağrısı yapmaz.
 *  - `main`/`master` dallarına asla doğrudan push yapılmaz; yalnızca Draft PR (`draft = true`) açılır ve
 *    varsayılan hedef dal `main` kullanılır (`master` dahil boş/korumalı değerler `DEFAULT_TARGET_BRANCH`'e yönlenir).
 *  - Tüm değişen dosya yolları [ImmutableCoreGuard.validate] üzerinden doğrulanır.
 */
object EvolutionPrPublisher {

    const val DEFAULT_TARGET_BRANCH = "main"
    const val ALLOW_AUTO_MERGE = false

    interface EvolutionGitHubGateway {
        suspend fun branchSha(repo: String, branch: String): String?
        suspend fun readFileRaw(repo: String, path: String, ref: String?): String?
        suspend fun commitFiles(
            repo: String,
            branch: String,
            message: String,
            files: List<GitHub.FileChange>,
            baseBranch: String?,
        ): String

        suspend fun createPullRequest(
            repo: String,
            title: String,
            head: String,
            base: String?,
            body: String?,
            draft: Boolean,
        ): String
    }

    class RealEvolutionGitHubGateway(private val github: GitHub) : EvolutionGitHubGateway {
        override suspend fun branchSha(repo: String, branch: String): String? =
            github.branchSha(repo, branch)

        override suspend fun readFileRaw(repo: String, path: String, ref: String?): String? =
            github.readFileRaw(repo, path, ref)

        override suspend fun commitFiles(
            repo: String,
            branch: String,
            message: String,
            files: List<GitHub.FileChange>,
            baseBranch: String?,
        ): String = github.commitFiles(repo, branch, message, files, baseBranch)

        override suspend fun createPullRequest(
            repo: String,
            title: String,
            head: String,
            base: String?,
            body: String?,
            draft: Boolean,
        ): String = github.createPullRequest(repo, title, head, base, body, draft)
    }

    sealed class PublishResult {
        data class Success(val openedPr: OpenedEvolutionPr) : PublishResult()
        data class Failure(val errorMessage: String) : PublishResult()
    }

    fun resolveTargetBaseBranch(repo: String, configuredBase: String?): String {
        val clean = configuredBase?.trim().orEmpty()
        if (clean.isBlank()) return DEFAULT_TARGET_BRANCH
        if (repo.equals(EvolutionGuard.SELF_REPO, ignoreCase = true) &&
            (clean.equals("main", ignoreCase = true) || clean.equals("master", ignoreCase = true))
        ) {
            return DEFAULT_TARGET_BRANCH
        }
        return clean
    }

    /** Present only in summaries produced by VPS replays (measured evolution). */
    val MEASURED_MARKER = "[ölçüldü:vps-replay]"

    suspend fun publishDraftPr(
        proposal: UnifiedEvolutionProposal,
        gateway: EvolutionGitHubGateway,
        repo: String = EvolutionGuard.SELF_REPO,
        configuredBaseBranch: String? = DEFAULT_TARGET_BRANCH,
        githubToken: String,
        proposalStore: EvolutionProposalStore? = null,
        evoStore: EvolutionStore? = null,
        paretoGate: ParetoEvolutionGate? = null,
        metaController: MetaEvolutionController? = null,
        alphaRunner: AlphaEvolveKernelRunner? = null,
    ): PublishResult = withContext(Dispatchers.IO) {
        check(!ALLOW_AUTO_MERGE && !proposal.allowAutoMerge) { "allowAutoMerge must always remain false" }
        val targetRepo = repo.trim().ifBlank { EvolutionGuard.SELF_REPO }
        if (githubToken.isBlank()) {
            return@withContext PublishResult.Failure(
                "GitHub token girilmemiş. Ayarlar > GitHub bölümünden token ekleyin ve Tekrar Dene'ye dokunun.",
            )
        }
        // V1/V2/V3/AlphaEvolve candidates are scored by fixed scenarios and cost multipliers (SIMULATED), not by
        // running the agent. A simulated score never becomes a pull request with "held-out" numbers: real changes go
        // through the measured evolution (VPS replays) instead.
        if (!proposal.selectionVsHeldOutSummary.contains(MEASURED_MARKER)) {
            return@withContext PublishResult.Failure(
                "Bu öneri SİMÜLASYON sonucudur (${proposal.source.badge}); gerçek bir yeniden oynatma olmadan PR açılmaz. " +
                    "Evrim ekranındaki \"Ölçülen evrim\" kartından gerçek tur çalıştırın.",
            )
        }
        val baseBranch = resolveTargetBaseBranch(targetRepo, configuredBaseBranch)

        try {
            val baseSha = gateway.branchSha(targetRepo, baseBranch)
            if (baseSha.isNullOrBlank()) {
                return@withContext PublishResult.Failure(
                    "Hedef dal ($baseBranch) $targetRepo reposunda bulunamadı.",
                )
            }

            val headBranch = pickAvailableBranchName(targetRepo, proposal, gateway)
            val changes = buildFileChanges(
                proposal = proposal,
                repo = targetRepo,
                baseBranch = baseBranch,
                headBranch = headBranch,
                gateway = gateway,
            )
            if (changes.isEmpty()) {
                return@withContext PublishResult.Failure("Evrim PR'ı için uygulanacak dosya değişikliği üretilemedi.")
            }

            val combinedText = changes.joinToString("\n") { it.content.orEmpty() }
            val guardCheck = ImmutableCoreGuard.validate(
                touchedPaths = changes.map { it.path },
                diffOrPlanText = combinedText,
                requireWhitelist = true,
            )
            if (!guardCheck.allowed) {
                return@withContext PublishResult.Failure(
                    guardCheck.violationReason ?: "ImmutableCoreGuard güvenlik sınırı nedeniyle PR engellendi.",
                )
            }

            val commitMsg = "evo(${proposal.source.idPrefix}): ${proposal.title.take(72)}"
            gateway.commitFiles(
                repo = targetRepo,
                branch = headBranch,
                message = commitMsg,
                files = changes,
                baseBranch = baseBranch,
            )

            val prTitle = "[Evrim] ${proposal.title.take(100)}"
            val prBody = buildPrBody(proposal, baseBranch, headBranch, changes.map { it.path })
            val prResponse = gateway.createPullRequest(
                repo = targetRepo,
                title = prTitle,
                head = headBranch,
                base = baseBranch,
                body = prBody,
                draft = true,
            )

            val prNumber = Regex("#(\\d+)").find(prResponse)?.groupValues?.get(1)?.toIntOrNull()
            val prUrl = Regex("https://\\S+").find(prResponse)?.value?.trimEnd('.', ',', ')')
            if (prNumber == null || prNumber <= 0 || prUrl.isNullOrBlank()) {
                return@withContext PublishResult.Failure(
                    "GitHub Taslak PR yanıtı ayrıştırılamadı: ${prResponse.take(180)}",
                )
            }

            val opened = OpenedEvolutionPr(
                proposalId = proposal.proposalId,
                rawCandidateId = proposal.rawCandidateId,
                title = proposal.title,
                source = proposal.source,
                repo = targetRepo,
                baseBranch = baseBranch,
                headBranch = headBranch,
                prNumber = prNumber,
                prUrl = prUrl,
                touchedFiles = changes.map { it.path },
                draft = true,
                allowAutoMerge = false,
            )
            proposalStore?.recordOpenedPr(opened)
            when (proposal.source) {
                ProposalSource.V1_TRAJECTORY_GUIDED,
                ProposalSource.V2_MAP_ELITES -> paretoGate?.markPrOpened(proposal.proposalId, prNumber, prUrl)
                ProposalSource.V3_META_EVOLUTION -> metaController?.markPrOpened(proposal.proposalId, prNumber, prUrl)
                ProposalSource.ALPHA_EVOLVE -> alphaRunner?.approveRecord(proposal.proposalId, prNumber, prUrl)
            }
            evoStore?.bump("prs")
            evoStore?.addLog(
                EvoTier.SELF_PR,
                "Taslak PR #$prNumber açıldı ($headBranch → $baseBranch, ${proposal.source.badge}): $prUrl",
            )
            PublishResult.Success(opened)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            PublishResult.Failure(formatReadableError(t))
        }
    }

    private suspend fun pickAvailableBranchName(
        repo: String,
        proposal: UnifiedEvolutionProposal,
        gateway: EvolutionGitHubGateway,
    ): String {
        val raw = proposal.branchName.trim().removePrefix("/")
        val normalized = if (raw.startsWith(EvolutionGuard.BRANCH_PREFIX)) {
            raw
        } else {
            EvolutionGuard.BRANCH_PREFIX + EvolutionGuard.normalizeTopic(
                proposal.title.ifBlank { proposal.rawCandidateId },
            )
        }
        val clean = normalized.replace(Regex("[^A-Za-z0-9/_-]+"), "-").trim('-').ifBlank {
            "${EvolutionGuard.BRANCH_PREFIX}candidate"
        }
        val existing = runCatching { gateway.branchSha(repo, clean) }.getOrNull()
        return if (existing == null) clean else "$clean-${System.currentTimeMillis() % 10000}"
    }

    internal suspend fun buildFileChanges(
        proposal: UnifiedEvolutionProposal,
        repo: String,
        baseBranch: String,
        headBranch: String,
        gateway: EvolutionGitHubGateway,
    ): List<GitHub.FileChange> {
        val changes = ArrayList<GitHub.FileChange>(2)
        val safeTarget = proposal.targetPath.trim()
        if (safeTarget.endsWith(".kt") &&
            ImmutableCoreGuard.isWhitelistedTarget(safeTarget) &&
            !ImmutableCoreGuard.isImmutablePath(safeTarget)
        ) {
            val currentSource = runCatching { gateway.readFileRaw(repo, safeTarget, baseBranch) }.getOrNull()
            if (!currentSource.isNullOrBlank()) {
                val patched = applySafeParameterPatch(safeTarget, currentSource, proposal)
                if (patched != null && patched != currentSource) {
                    changes += GitHub.FileChange(path = safeTarget, content = patched, delete = false)
                }
            }
        }

        val slug = EvolutionGuard.normalizeTopic(
            "${proposal.source.idPrefix}-${proposal.rawCandidateId.ifBlank { proposal.title }}",
        ).ifBlank { "candidate" }
        val specPath = ".coder/rules/evo-$slug.md"
        changes += GitHub.FileChange(
            path = specPath,
            content = buildSpecMarkdown(proposal, baseBranch, headBranch),
            delete = false,
        )
        return changes
    }

    private fun applySafeParameterPatch(
        path: String,
        src: String,
        proposal: UnifiedEvolutionProposal,
    ): String? {
        return when {
            path.endsWith("SmartToolOutputCompressor.kt") -> {
                val nextLine = proposal.parameters["line_threshold"]?.toIntOrNull()?.coerceIn(90, 280)
                    ?: return null
                replaceIntConst(src, "LINE_THRESHOLD", nextLine)
            }
            path.endsWith("HistoryPruner.kt") -> {
                val nextChars = proposal.parameters["old_tool_chars"]?.toIntOrNull()?.coerceIn(100, 400)
                    ?: return null
                replaceIntConst(src, "OLD_TOOL_RESULT_CHARS", nextChars)
            }
            path.endsWith("ConfidenceGatedRouter.kt") -> {
                val nextFast = proposal.parameters["fastCheapMax"]?.toIntOrNull()?.coerceIn(15, 55)
                    ?: return null
                replaceIntConst(src, "DEFAULT_FAST_CHEAP_MAX", nextFast)
            }
            else -> null
        }
    }

    private fun replaceIntConst(src: String, constName: String, nextValue: Int): String? {
        val re = Regex("""(const\s+val\s+$constName\s*=\s*)(\d+)""")
        val match = re.find(src) ?: return null
        if (match.groupValues[2].toIntOrNull() == nextValue) return null
        return re.replaceFirst(src, "$1$nextValue")
    }

    private fun buildSpecMarkdown(
        proposal: UnifiedEvolutionProposal,
        baseBranch: String,
        headBranch: String,
    ): String = buildString {
        appendLine("# Evrim Adayı Taslak Önerisi")
        appendLine("- **Aday ID:** `${proposal.proposalId}`")
        appendLine("- **Kaynak Motor:** `${proposal.source.badge}`")
        appendLine("- **Başlık:** ${proposal.title}")
        appendLine("- **Dal:** `$headBranch` → `$baseBranch`")
        if (proposal.summaryLine.isNotBlank()) {
            appendLine("- **Kanıt:** ${proposal.summaryLine}")
        }
        if (proposal.selectionVsHeldOutSummary.isNotBlank()) {
            appendLine("- **Selection vs Held-Out:** ${proposal.selectionVsHeldOutSummary}")
        }
        if (proposal.diffSummary.isNotBlank()) {
            appendLine("- **Diff Özeti:** ${proposal.diffSummary}")
        }
        proposal.judgeRecommendation?.let { j ->
            appendLine("- **Hakem Kararı:** ${j.formattedHeader()} — ${j.reasonTr}")
        }
        appendLine("- **Otomatik Merge:** Kapalı (yalnızca insan onaylı taslak inceleme)")
    }

    private fun buildPrBody(
        proposal: UnifiedEvolutionProposal,
        baseBranch: String,
        headBranch: String,
        touchedFiles: List<String>,
    ): String = buildString {
        appendLine("## Otonom Evrim Taslak PR (${proposal.source.badge})")
        appendLine("- **Aday Kimliği:** `${proposal.proposalId}`")
        appendLine("- **Başlık:** ${proposal.title}")
        appendLine("- **Kaynak → Hedef Dal:** `$headBranch` → `$baseBranch`")
        if (proposal.summaryLine.isNotBlank()) {
            appendLine("- **Doğrulama Özeti:** ${proposal.summaryLine}")
        }
        if (proposal.selectionVsHeldOutSummary.isNotBlank()) {
            appendLine("- **Selection vs Held-Out:** ${proposal.selectionVsHeldOutSummary}")
        }
        if (proposal.diffSummary.isNotBlank()) {
            appendLine("\n### Teknik Değişiklik Özeti\n${proposal.diffSummary}")
        }
        proposal.judgeRecommendation?.let { j ->
            appendLine("\n### Hakem Değerlendirmesi")
            appendLine("- **${j.formattedHeader()}**")
            appendLine("- ${j.reasonTr}")
        }
        appendLine("\n### Değiştirilen / Eklenen Dosyalar")
        touchedFiles.forEach { appendLine("- `$it`") }
        appendLine("\n---")
        appendLine(
            String.format(
                Locale.US,
                "_Bu taslak PR kullanıcı onayı ile açılmıştır; otomatik merge kapalıdır (draft=true, manual review required)._",
            ),
        )
    }

    private fun formatReadableError(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        if (raw.isBlank()) return "Taslak PR açılırken ağ veya GitHub hatası oluştu."
        return raw.take(220)
    }
}
