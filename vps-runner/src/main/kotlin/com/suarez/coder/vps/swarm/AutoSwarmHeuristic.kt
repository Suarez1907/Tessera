package com.suarez.coder.vps.swarm

data class SwarmDecision(
    val enabled: Boolean,
    val recommendedBranches: Int,
    val reason: String,
)

/**
 * Decides whether a job gets the parallel Swarm DAG without an explicit opt-in.
 *
 * A production file and its matching test file form one logical target. Files that the plan lists only under a
 * read-only or reference section are not targets. Swarm needs at least [MIN_LOGICAL_TARGETS] logical targets spread
 * over at least [MIN_DISJOINT_GROUPS] disjoint groups (module plus package).
 */
object AutoSwarmHeuristic {
    private val hubFiles = setOf("VpsWheelJobRunner.kt", "VpsHttpServer.kt")

    internal const val MIN_LOGICAL_TARGETS = 4
    internal const val MIN_DISJOINT_GROUPS = 2

    private val sourceSetNames = setOf("main", "test", "androidTest", "integrationTest", "testFixtures")
    private val testNameSuffix = Regex("(Tests?|Spec)$")
    private val urlToken = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val pathToken = Regex("(?<![A-Za-z0-9_./-])((?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+\\.[A-Za-z][A-Za-z0-9]{0,11})")
    private val boldHeading = Regex("\\*\\*[^*]+\\*\\*:?")
    private val readOnlyLabel =
        Regex(
            "(?i)(read[\\s-]?only|\\breference\\b|\\breferans|salt[\\s-]okunur|sadece\\s+okun|" +
                "do\\s+not\\s+(modify|edit|change)|context\\s+only)",
        )

    fun shouldEnableSwarm(
        planSummary: String? = null,
        plannedFiles: List<String>,
        explicitOptIn: Boolean,
        readOnly: Boolean,
        activeJobs: Int,
        maxConcurrentJobs: Int,
    ): SwarmDecision {
        if (readOnly) return SwarmDecision(false, 0, "readOnly mode")
        if (activeJobs >= maxConcurrentJobs) return SwarmDecision(false, 0, "capacity limit")

        val referenceOnly = readOnlyReferencePaths(planSummary)
        val targets =
            plannedFiles
                .asSequence()
                .map(::normalizePath)
                .filter { it.isNotBlank() && it.substringAfterLast('/') !in hubFiles && it !in referenceOnly }
                .distinct()
                .map(::logicalTargetOf)
                .distinctBy { it.unitKey }
                .toList()

        if (targets.size < MIN_LOGICAL_TARGETS) {
            return SwarmDecision(false, 0, "insufficient independent scope")
        }

        val groups = targets.mapTo(mutableSetOf()) { it.group }
        if (groups.size < MIN_DISJOINT_GROUPS) {
            return SwarmDecision(false, 0, "insufficient independent scope")
        }

        val branches = if (groups.size == 2) 2 else 3
        val optIn = if (explicitOptIn) " (explicit opt-in)" else ""
        return SwarmDecision(true, branches, "${groups.size} disjoint groups detected$optIn")
    }

    private data class LogicalTarget(
        /** Module plus package. Targets in different groups are disjoint. */
        val group: String,
        /** Group plus file stem with the test suffix removed. Production and test files share this key. */
        val unitKey: String,
    )

    private fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

    private fun logicalTargetOf(path: String): LogicalTarget {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        val sourceRoot = parts.indexOfFirst { it == "kotlin" || it == "java" }
        val module: String
        val packagePath: String
        if (sourceRoot in 1 until parts.size - 1) {
            var moduleParts = parts.subList(0, sourceRoot)
            if (moduleParts.lastOrNull() in sourceSetNames) moduleParts = moduleParts.dropLast(1)
            if (moduleParts.lastOrNull() == "src") moduleParts = moduleParts.dropLast(1)
            module = moduleParts.joinToString("/")
            packagePath = parts.subList(sourceRoot + 1, parts.size - 1).joinToString("/")
        } else {
            module = if (parts.size > 1) parts.first() else ""
            packagePath = parts.drop(1).dropLast(1).joinToString("/")
        }
        val stem = parts.lastOrNull().orEmpty().substringBeforeLast('.')
        val unitStem = stem.replace(testNameSuffix, "").ifBlank { stem }
        val group = "$module|$packagePath"
        return LogicalTarget(group, "$group|$unitStem")
    }

    /**
     * Paths the plan mentions only under a read-only or reference section. A section starts at a heading
     * (`## Read-only`, `**Reference**`, `Read-only files:`) and lasts until the next heading. A path on a line
     * like `Read-only: src/Foo.kt` counts too. A path that the plan also mentions outside such a section stays a target.
     */
    private fun readOnlyReferencePaths(planSummary: String?): Set<String> {
        if (planSummary.isNullOrBlank()) return emptySet()
        val referenceOnly = mutableSetOf<String>()
        val writable = mutableSetOf<String>()
        var inReferenceSection = false
        for (raw in planSummary.lineSequence()) {
            val line = urlToken.replace(raw.trim(), " ")
            if (line.isEmpty()) continue
            val paths = pathToken.findAll(line).map { normalizePath(it.groupValues[1]) }.toList()
            if (isHeading(line, hasPaths = paths.isNotEmpty())) {
                inReferenceSection = readOnlyLabel.containsMatchIn(line)
                continue
            }
            val label = line.substringBefore(':', missingDelimiterValue = "")
            val inlineReference = line.contains(':') && readOnlyLabel.containsMatchIn(label)
            if (inlineReference || inReferenceSection) referenceOnly += paths else writable += paths
        }
        return referenceOnly - writable
    }

    private fun isHeading(
        line: String,
        hasPaths: Boolean,
    ): Boolean =
        line.startsWith("#") ||
            boldHeading.matches(line) ||
            (line.endsWith(":") && !hasPaths)
}
