package com.suarez.coder.gardener

enum class GardenerRunMode { RED_TEAM_ONLY, REPO_HYGIENE_ONLY, FULL_OVERNIGHT }

enum class GardenerSeverity { CRITICAL, HIGH, MEDIUM, LOW, INFO }

enum class GardenerCategory {
    SECRET_LEAK,
    COMMAND_INJECTION,
    PATH_TRAVERSAL,
    UNSAFE_DESERIALIZATION,
    INSECURE_TLS,
    IGNORED_TEST,
    STALE_TODO,
    DEAD_CODE,
}

data class GardenerFinding(
    val id: String,
    val category: GardenerCategory,
    val severity: GardenerSeverity,
    val filePath: String,
    val lineNumber: Int,
    val title: String,
    val evidenceSnippet: String,
    val remediationHint: String,
    val fingerprint: String,
    val autoFixEligible: Boolean,
)

/**
 * Constructor signature matches the spec exactly; numeric fields are clamped
 * (`maxDraftPrs` to 0..3, `maxFindingsPerCategory` to 1..50). Implemented as a
 * regular class with manual data-class semantics (copy/componentN/equals)
 * because a `data class` primary constructor cannot shadow-clamp parameters.
 */
class GardenerRunConfig(
    val repo: String,
    val baseBranch: String = "main",
    val mode: GardenerRunMode = GardenerRunMode.FULL_OVERNIGHT,
    maxFindingsPerCategory: Int = 20,
    maxDraftPrs: Int = 3,
    val maxCostUsd: Double = 0.50,
) {
    val maxFindingsPerCategory: Int = maxFindingsPerCategory.coerceIn(1, 50)
    val maxDraftPrs: Int = maxDraftPrs.coerceIn(0, 3)

    operator fun component1() = repo

    operator fun component2() = baseBranch

    operator fun component3() = mode

    operator fun component4() = maxFindingsPerCategory

    operator fun component5() = maxDraftPrs

    operator fun component6() = maxCostUsd

    fun copy(
        repo: String = this.repo,
        baseBranch: String = this.baseBranch,
        mode: GardenerRunMode = this.mode,
        maxFindingsPerCategory: Int = this.maxFindingsPerCategory,
        maxDraftPrs: Int = this.maxDraftPrs,
        maxCostUsd: Double = this.maxCostUsd,
    ) = GardenerRunConfig(repo, baseBranch, mode, maxFindingsPerCategory, maxDraftPrs, maxCostUsd)

    override fun equals(other: Any?): Boolean =
        other is GardenerRunConfig && repo == other.repo && baseBranch == other.baseBranch &&
            mode == other.mode && maxFindingsPerCategory == other.maxFindingsPerCategory &&
            maxDraftPrs == other.maxDraftPrs && maxCostUsd == other.maxCostUsd

    override fun hashCode(): Int {
        var r = repo.hashCode()
        r = 31 * r + baseBranch.hashCode()
        r = 31 * r + mode.hashCode()
        r = 31 * r + maxFindingsPerCategory
        r = 31 * r + maxDraftPrs
        r = 31 * r + maxCostUsd.hashCode()
        return r
    }

    override fun toString() =
        "GardenerRunConfig(repo=$repo, baseBranch=$baseBranch, mode=$mode, " +
            "maxFindingsPerCategory=$maxFindingsPerCategory, maxDraftPrs=$maxDraftPrs, maxCostUsd=$maxCostUsd)"
}

data class GardenerRunReport(
    val runId: String,
    val repo: String,
    val baseBranch: String,
    val mode: GardenerRunMode,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val scannedFiles: Int,
    val findings: List<GardenerFinding>,
    val newFindingCount: Int,
    val suppressedDuplicateCount: Int,
    val summary: String,
    val morningBriefMarkdown: String,
)

/** Concise Turkish morning brief grouped by severity; never emits raw evidence beyond already-redacted snippets. */
fun buildMorningBriefMarkdown(report: GardenerRunReport): String {
    val sb = StringBuilder()
    sb.appendLine("# 🌅 Sabah Brifingi — Repo Gardener")
    sb.appendLine()
    sb.appendLine("- **Repo:** `${report.repo}` (dal: `${report.baseBranch}`)")
    sb.appendLine("- **Mod:** `${report.mode.name}`")
    sb.appendLine("- **Taranan dosya:** ${report.scannedFiles}")
    sb.appendLine("- **Yeni bulgu:** ${report.newFindingCount} · **Bastırılan tekrar:** ${report.suppressedDuplicateCount}")
    sb.appendLine()
    if (report.findings.isEmpty()) {
        sb.appendLine("✅ Kritik bulgu yok. Repo temiz görünüyor.")
        return sb.toString().trimEnd()
    }
    for (severity in GardenerSeverity.entries) {
        val group = report.findings.filter { it.severity == severity }
        if (group.isEmpty()) continue
        sb.appendLine("## ${severity.name} (${group.size})")
        for (f in group) {
            sb.appendLine("- `${f.filePath}:${f.lineNumber}` — **${f.title}** [${f.category.name}]")
        }
        sb.appendLine()
    }
    sb.appendLine("## 🛠 Öncelikli Aksiyonlar")
    val seen = LinkedHashSet<String>()
    for (f in report.findings.sortedBy { it.severity.ordinal }) {
        if (seen.add(f.remediationHint)) sb.appendLine("- ${f.remediationHint} (`${f.filePath}:${f.lineNumber}`)")
        if (seen.size >= 5) break
    }
    return sb.toString().trimEnd()
}
