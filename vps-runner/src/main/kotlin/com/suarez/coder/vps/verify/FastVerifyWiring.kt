package com.suarez.coder.vps.verify

import com.suarez.coder.vps.VpsJobSpec
import com.suarez.coder.vps.VpsLocalTools
import com.suarez.coder.vps.swarm.AutoSwarmHeuristic
import com.suarez.coder.vps.swarm.SwarmDecision
import com.suarez.coder.vps.test.SmartAffectedTestPlanner
import com.suarez.coder.vps.test.TestPlan
import org.json.JSONObject
import java.io.File

data class FastVerifyResolution(
    val task: String,
    val testsFilter: String?,
    val narrowed: Boolean,
    val plan: FastVerifyPlan,
    val smartPlan: TestPlan? = null,
) {
    fun toSsePayload(): JSONObject {
        val reason = smartPlan?.planSummary ?: plan.skippedFullSuiteReason.orEmpty()
        val cmdLabel = if (testsFilter.isNullOrBlank()) task else "$task --tests $testsFilter"
        val prefix = if (narrowed) "FastVerify · hedefli iç-döngü doğrulaması" else "FastVerify · tam modül doğrulaması"
        return JSONObject()
            .put("task", task)
            .put("tests", testsFilter.orEmpty())
            .put("innerLoopCommand", plan.innerLoopCommand)
            .put("finalGateCommand", plan.finalGateCommand)
            .put("reason", reason)
            .put("planner", if (smartPlan != null && narrowed) "smart_affected_test_planner" else "fast_verify_policy")
            .put("estimatedSavingsPct", plan.estimatedSavingsPct ?: 0)
            .put(
                "message",
                "$prefix: $cmdLabel" + (reason.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""),
            )
    }
}

data class SwarmActivation(
    val enabled: Boolean,
    val autoEnabled: Boolean,
    val plannedFiles: List<String>,
    val decision: SwarmDecision,
    val message: String,
) {
    fun toSsePayload(explicitOptIn: Boolean): JSONObject =
        JSONObject()
            .put("enabled", enabled)
            .put("autoEnabled", autoEnabled)
            .put("explicitOptIn", explicitOptIn)
            .put("recommendedBranches", decision.recommendedBranches)
            .put("plannedFileCount", plannedFiles.size)
            .put("reason", decision.reason)
            .put("message", message)
}

object FastVerifyWiring {
    private val testTokenRegex = Regex("[A-Za-z0-9._-]+")
    private val urlStripRegex = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    private val plannedFileRegex =
        Regex("(?<![A-Za-z0-9_./-])((?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+\\.[A-Za-z][A-Za-z0-9]{0,11})(?::\\d+(?:-\\d+)?)?")
    private val namedFileRegex =
        Regex(
            "(?<![A-Za-z0-9_.-])((?:[A-Za-z0-9_.-]+/)+[A-Za-z0-9_.-]+\\.[A-Za-z][A-Za-z0-9]{0,11}|" +
                "[A-Za-z0-9_.-]+\\.(?:kt|kts|java|py|js|jsx|ts|tsx|go|rs|cs|cpp|h|hpp|c|swift|rb|php|" +
                "md|json|ya?ml|toml|xml|gradle|properties|sh|sql|txt|html|css))(?![A-Za-z0-9_])",
        )
    private val namedTestRegex =
        Regex(
            "(?<![A-Za-z0-9_$])(?:test[A-Z][A-Za-z0-9_$]*|" +
                "(?:[A-Za-z_$][A-Za-z0-9_$]*\\.)*[A-Za-z_$][A-Za-z0-9_$]*(?:Test|Tests|Spec))(?![A-Za-z0-9_$])",
        )
    private val testSourceSets = setOf("test", "tests", "androidTest", "integrationTest", "testFixtures")
    private val testFileSuffix = Regex(".*(?:Test|Tests|Spec)$")

    fun resolveFastVerifyGradle(
        configuredTask: String,
        explicitTests: String = "",
        changedPaths: List<String>,
        isFinalGate: Boolean,
        resolveFinalTask: (String, List<String>) -> String = { task, paths ->
            if (task.trim() == "testDebugUnitTest") {
                VpsLocalTools.resolveAffectedGradleTask(paths, "testDebugUnitTest")
            } else {
                task
            }
        },
        repoRoot: File? = null,
        smartTestPlanner: SmartAffectedTestPlanner = SmartAffectedTestPlanner(),
    ): FastVerifyResolution {
        val plan = FastVerifyPolicy.createPlan(changedFiles = changedPaths, buildSystem = "gradle", isFinalGate = isFinalGate)
        val resolvedTask = resolveFinalTask(configuredTask, changedPaths)
        if (isFinalGate) return FastVerifyResolution(resolvedTask, null, false, plan)
        val explicit = explicitTests.trim()
        if (explicit.isNotBlank()) return resolutionWithTestPolicy(configuredTask, explicit, narrowed = false, plan = plan)
        if (plan.skippedFullSuiteReason == null || plan.innerLoopCommand == plan.finalGateCommand) {
            return FastVerifyResolution(configuredTask, null, false, plan)
        }
        SmartAffectedTestWiring
            .resolveSmartGradleFastVerify(
                configuredTask,
                resolvedTask,
                changedPaths,
                plan,
                repoRoot,
                smartTestPlanner,
            )?.let { return it }
        val tests =
            plan.innerLoopCommand
                .substringAfter("--tests ", "")
                .split(',')
                .map { it.trim().removePrefix("*") }
                .filter { it.isNotBlank() && testTokenRegex.matches(it) }
                .distinct()
        val targetTask =
            when {
                !resolvedTask.contains(' ') -> resolvedTask
                changedPaths.all { it.replace('\\', '/').removePrefix("./").startsWith("core/") } -> ":core:test"
                else -> null
            }
        return if (tests.isEmpty() || targetTask == null) {
            FastVerifyResolution(configuredTask, null, false, plan)
        } else {
            resolutionWithTestPolicy(targetTask, tests.joinToString(" --tests "), narrowed = true, plan = plan)
        }
    }

    /** Moves a test filter off non-test tasks (see [GradleTestTaskPolicy]). `narrowed` only holds when a filter survives. */
    private fun resolutionWithTestPolicy(
        task: String,
        tests: String,
        narrowed: Boolean,
        plan: FastVerifyPlan,
    ): FastVerifyResolution {
        val (safeTask, safeTests) = GradleTestTaskPolicy.sanitize(task, tests)
        return FastVerifyResolution(safeTask, safeTests, narrowed && safeTests != null, plan)
    }

    fun extractPlannedFiles(
        plan: String,
        prompt: String = "",
    ): List<String> {
        val promptTestPaths = extractPaths(prompt).filter(::isTestPath).toSet()
        return (extractPaths(plan) + extractPaths(prompt))
            .filterNot { it in promptTestPaths }
            .distinct()
    }

    fun shouldSkipPlanner(prompt: String): Boolean {
        val text = urlStripRegex.replace(prompt, " ")
        val namedFiles =
            namedFileRegex
                .findAll(text)
                .map {
                    it.groupValues[1]
                        .replace('\\', '/')
                        .removePrefix("./")
                        .substringAfterLast('/')
                        .substringBeforeLast('.')
                }
                .toSet()
        val namedTests =
            namedTestRegex
                .findAll(text)
                .map { it.value.substringAfterLast('.') }
                .toSet()
        val targetCount = namedFiles.size + namedTests.count { it !in namedFiles }
        return targetCount in 1..3
    }

    private fun extractPaths(text: String): List<String> =
        plannedFileRegex
            .findAll(urlStripRegex.replace(text, " "))
            .map { it.groupValues[1].replace('\\', '/').removePrefix("./") }
            .filter { it.isNotBlank() && !it.contains("..") }
            .distinct()
            .toList()

    private fun isTestPath(path: String): Boolean {
        val parts = path.split('/')
        return parts.any { it in testSourceSets } ||
            testFileSuffix.matches(parts.lastOrNull().orEmpty().substringBeforeLast('.'))
    }

    fun resolveSwarmActivation(
        spec: VpsJobSpec,
        plan: String,
        activeJobs: Int,
        maxConcurrentJobs: Int,
    ): SwarmActivation {
        val plannedFiles = extractPlannedFiles(plan, spec.prompt)
        val decision =
            AutoSwarmHeuristic.shouldEnableSwarm(
                planSummary = plan,
                plannedFiles = plannedFiles,
                explicitOptIn = spec.parallelSwarmEnabled,
                readOnly = spec.readOnly,
                activeJobs = activeJobs,
                maxConcurrentJobs = maxConcurrentJobs,
            )
        val explicitEnabled = spec.effectiveParallelSwarmEnabled()
        val enabled = explicitEnabled || decision.enabled
        val autoEnabled = !explicitEnabled && decision.enabled
        val message =
            when {
                autoEnabled -> "AutoSwarm · Paralel Swarm DAG v2 otomatik etkinleştirildi (${decision.recommendedBranches} dal · ${decision.reason})"
                explicitEnabled -> "Swarm · Paralel Swarm DAG v2 açık opt-in ile etkinleştirildi (${decision.reason})"
                else -> "AutoSwarm · tek-dal akışı seçildi (${decision.reason})"
            }
        return SwarmActivation(enabled, autoEnabled, plannedFiles, decision, message)
    }
}
