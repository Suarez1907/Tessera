package com.suarez.coder.vps.swarm

data class SwarmDecision(
    val enabled: Boolean,
    val recommendedBranches: Int,
    val reason: String,
)

object AutoSwarmHeuristic {
    private val hubFiles = setOf("VpsWheelJobRunner.kt", "VpsHttpServer.kt")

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

        val independentFiles =
            plannedFiles
                .asSequence()
                .map { it.replace('\\', '/').removePrefix("./") }
                .filter { it.isNotBlank() && it.substringAfterLast('/') !in hubFiles }
                .distinct()
                .toList()

        if (independentFiles.size < 3) {
            return SwarmDecision(false, 0, "insufficient independent scope")
        }

        val groups = independentFiles.mapTo(mutableSetOf(), ::groupFor)
        if (groups.size < 2) {
            return SwarmDecision(false, 0, "insufficient independent scope")
        }

        val branches = if (groups.size == 2) 2 else 3
        val optIn = if (explicitOptIn) " (explicit opt-in)" else ""
        return SwarmDecision(true, branches, "${groups.size} disjoint groups detected$optIn")
    }

    private fun groupFor(path: String): String {
        val parts = path.trim('/').split('/').filter { it.isNotEmpty() }
        val sourceRoot = parts.indexOfLast { it == "kotlin" || it == "java" }
        val module =
            when {
                sourceRoot > 0 -> parts.subList(0, sourceRoot - 1).joinToString("/")
                parts.size > 1 -> parts.first()
                else -> ""
            }
        val packagePath =
            if (sourceRoot >= 0) {
                parts.subList(sourceRoot + 1, parts.size - 1).joinToString("/")
            } else {
                parts.drop(1).dropLast(1).joinToString("/")
            }
        return "$module|$packagePath"
    }
}
