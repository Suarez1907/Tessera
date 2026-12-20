package com.suarez.coder.vps.verify

import com.suarez.coder.vps.BuildRootDetector
import com.suarez.coder.vps.VpsLocalTools
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

/** Uses only complete, fresh Gradle/JUnit evidence; unknown results never make the gate green. */
class GradleBaselineVerifier {
    private data class CacheKey(val repo: String, val sha: String, val id: TestId)
    private val cache = ConcurrentHashMap<CacheKey, Boolean>()
    private val locks = ConcurrentHashMap<Pair<String, String>, Any>()

    data class Result(val decision: BaselineVerification.Decision, val onlyTestFailures: Boolean) {
        val passed: Boolean get() = onlyTestFailures && decision.passed
    }

    private data class Evidence(val failures: Set<TestId>, val onlyTestFailures: Boolean)

    fun check(
        repo: String,
        sha: String,
        root: File,
        output: String,
        startedMs: Long,
        gradleExecutable: String?,
        run: (List<String>, File) -> VpsLocalTools.CommandResult,
    ): Result? {
        if (!sha.matches(Regex("[0-9a-fA-F]{40,64}"))) return null
        val buildRoot = BuildRootDetector.gradleRoot(root) ?: root.takeIf { gradleExecutable != null } ?: return null
        if (!inside(root, buildRoot)) return null
        val evidence = testEvidence(output, buildRoot, startedMs) ?: return null
        val failures = evidence.failures
        if (failures.isEmpty()) return null
        synchronized(locks.computeIfAbsent(repo to sha) { Any() }) {
            val unknown = failures.filter { !cache.containsKey(CacheKey(repo, sha, it)) }.toSet()
            if (unknown.isNotEmpty()) {
                val parent = Files.createTempDirectory("tessera-baseline-").toFile()
                val checkout = File(parent, "checkout")
                var added = false
                try {
                    added = run(listOf("git", "worktree", "add", "--detach", checkout.absolutePath, sha), root).exitCode == 0
                    if (added) {
                        val relativeRoot = buildRoot.relativeTo(root).path
                        val baseRoot = File(checkout, relativeRoot)
                        if (!inside(checkout, baseRoot)) return null
                        for ((task, ids) in unknown.groupBy { it.task }) {
                            val executable =
                                if (File(baseRoot, "gradlew").isFile && inside(checkout, File(baseRoot, "gradlew"))) {
                                    "./gradlew"
                                } else {
                                    gradleExecutable ?: continue
                                }
                            val args = mutableListOf(executable, task)
                            ids.forEach { args.addAll(listOf("--tests", it.filter)) }
                            args.addAll(listOf("--rerun-tasks", "--no-build-cache", "--no-configuration-cache"))
                            val start = System.currentTimeMillis()
                            val result = run(args, baseRoot)
                            val observed =
                                if (result.exitCode == 0) {
                                    reports(baseRoot, setOf(task), start)
                                } else {
                                    val red = testFailures(result.output, baseRoot, start) ?: continue
                                    reports(baseRoot, setOf(task), start)?.takeIf { it.filterValues { failed -> failed }.keys == red }
                                } ?: continue
                            for (id in ids) observed[id]?.let { cache[CacheKey(repo, sha, id)] = it }
                        }
                    }
                } finally {
                    val removed =
                        !added || runCatching {
                            run(listOf("git", "worktree", "remove", "--force", checkout.absolutePath), root).exitCode == 0
                        }.getOrDefault(false)
                    if (removed) parent.deleteRecursively()
                }
            }
        }
        val red = failures.filter { cache[CacheKey(repo, sha, it)] == true }.toSet()
        return Result(BaselineVerification.decide(failures, red), evidence.onlyTestFailures)
    }

    internal fun testFailures(output: String, root: File, sinceMs: Long): Set<TestId>? =
        testEvidence(output, root, sinceMs)?.takeIf { it.onlyTestFailures }?.failures

    private fun testEvidence(output: String, root: File, sinceMs: Long): Evidence? {
        if (output.length >= VpsLocalTools.OUTPUT_CAP * 4 || !output.contains("BUILD FAILED")) return null
        val tasks = taskFailure.findAll(output).map { it.groupValues[1] }.toList()
        if (tasks.isEmpty() || tasks.toSet().size != tasks.size) return null
        if (whatWentWrong.findAll(output).count() != tasks.size) return null
        val testTasks = failingTests.findAll(output).map { it.groupValues[1] }.toSet()
        if (testTasks.isEmpty() || !tasks.containsAll(testTasks)) return null
        val count = failureCount.findAll(output).sumOf { it.groupValues[1].toIntOrNull() ?: return null }
        if (count == 0) return null
        val observed = reports(root, testTasks, sinceMs) ?: return null
        val failures = observed.filterValues { it }.keys
        if (failures.size != count || failures.map { it.task }.toSet() != testTasks) return null
        return Evidence(failures, testTasks.size == tasks.size)
    }

    private fun reports(root: File, tasks: Set<String>, sinceMs: Long): Map<TestId, Boolean>? {
        val found = mutableMapOf<TestId, Boolean>()
        for (task in tasks) {
            if (!task.matches(Regex(":(?:[A-Za-z0-9_.-]+:)*[A-Za-z0-9_.-]+"))) return null
            val parts = task.removePrefix(":").split(':')
            val project = parts.dropLast(1).fold(root) { dir, part -> File(dir, part) }
            val dir = File(project, "build/test-results/${parts.last()}")
            if (!inside(root, dir)) return null
            val files = dir.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
                ?.takeIf { it.isNotEmpty() } ?: return null
            for (file in files) {
                if (!inside(root, file) || file.lastModified() < sinceMs || file.length() !in 1..5L * 1024 * 1024) return null
                val cases = runCatching {
                    val factory = DocumentBuilderFactory.newInstance()
                    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    factory.isExpandEntityReferences = false
                    factory.newDocumentBuilder().parse(file).getElementsByTagName("testcase")
                }.getOrNull() ?: return null
                for (i in 0 until cases.length) {
                    val case = cases.item(i) as? Element ?: return null
                    val id = TestId(task, case.getAttribute("classname"), case.getAttribute("name"))
                    if (id.testClass.isBlank() || id.test.isBlank() || id.filter.any { it == '*' || it == '?' || it.isISOControl() }) return null
                    if (case.getElementsByTagName("skipped").length > 0) continue
                    val failed = case.getElementsByTagName("failure").length > 0 || case.getElementsByTagName("error").length > 0
                    if (found.put(id, failed) != null) return null
                }
            }
        }
        return found
    }

    private fun inside(root: File, file: File): Boolean =
        file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath())

    private companion object {
        val taskFailure = Regex("(?m)^Execution failed for task '([^']+)'\\.")
        val whatWentWrong = Regex("(?m)^\\* What went wrong:")
        val failingTests = Regex("(?m)^Execution failed for task '([^']+)'\\.\\r?\\n> There were failing tests\\.")
        val failureCount = Regex("(?m)^\\s*\\d+ tests? completed, (\\d+) failed(?:, \\d+ skipped)?\\s*$")
    }
}
