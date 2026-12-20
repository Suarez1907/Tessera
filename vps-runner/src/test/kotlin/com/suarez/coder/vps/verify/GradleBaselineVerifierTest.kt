package com.suarez.coder.vps.verify

import com.suarez.coder.vps.VpsLocalTools
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class GradleBaselineVerifierTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val old = TestId(":core:test", "example.ExampleTest", "old")
    private val fresh = TestId(":core:test", "example.ExampleTest", "fresh")

    private fun output(count: Int) = """
        2 tests completed, $count failed
        FAILURE: Build failed with an exception.
        * What went wrong:
        Execution failed for task ':core:test'.
        > There were failing tests. See the report at: file:///report
        BUILD FAILED in 1s
    """.trimIndent()

    private fun report(root: File, failures: Set<TestId>, passed: Set<TestId> = emptySet()) {
        val xml = (failures + passed).joinToString("") {
            """<testcase classname="${it.testClass}" name="${it.test}">""" +
                (if (it in failures) "<failure/>" else "") + "</testcase>"
        }
        File(root, "core/build/test-results/test/TEST-example.xml").apply {
            parentFile.mkdirs()
            writeText("<testsuite>$xml</testsuite>")
        }
    }

    private fun git(root: File, vararg args: String): String {
        val result = VpsLocalTools.DefaultCommandRunner.run(listOf("git") + args, root)
        check(result.exitCode == 0) { result.output }
        return result.output.trim()
    }

    @Test
    fun decisionExcludesOnlyConfirmedBaselineFailures() {
        val mixed = BaselineVerification.decide(setOf(old, fresh), setOf(old))
        assertEquals(setOf(old), mixed.alreadyRed)
        assertEquals(setOf(fresh), mixed.remaining)
        assertFalse(mixed.passed)
        assertTrue(BaselineVerification.decide(setOf(old), setOf(old)).passed)
        assertFalse(BaselineVerification.decide(emptySet(), emptySet()).passed)
    }

    @Test
    fun refusesIncompleteStaleAndNonTestFailureEvidence() {
        val root = tmp.newFolder()
        val verifier = GradleBaselineVerifier()
        report(root, setOf(old))
        assertEquals(setOf(old), verifier.testFailures(output(1), root, 0))
        assertNull(verifier.testFailures(output(2), root, 0))
        assertNull(verifier.testFailures(output(1), root, System.currentTimeMillis() + 10_000))
        assertNull(
            verifier.testFailures(
                output(1) + "\n* What went wrong:\nExecution failed for task ':core:compileKotlin'.\n> Compilation error",
                root,
                0,
            ),
        )
        assertNull(verifier.testFailures("Compilation failed", root, 0))
    }

    @Test
    fun checksCleanBaseOnceAndCachesByRepositoryAndSha() {
        val root = tmp.newFolder()
        git(root, "init", "-q")
        git(root, "config", "user.email", "test@example.invalid")
        git(root, "config", "user.name", "Test")
        File(root, "gradlew").writeText("wrapper")
        File(root, "settings.gradle.kts").writeText("")
        File(root, "tracked").writeText("base")
        git(root, "add", ".")
        git(root, "commit", "-qm", "base")
        val sha = git(root, "rev-parse", "HEAD")
        File(root, "tracked").writeText("job change")
        report(root, setOf(old, fresh))
        var calls = 0
        val verifier = GradleBaselineVerifier()
        val run: (List<String>, File) -> VpsLocalTools.CommandResult = { args, dir ->
            if (args.first() == "./gradlew") {
                calls++
                assertEquals("base", File(dir, "tracked").readText())
                assertTrue(args.containsAll(listOf("--tests", old.filter, fresh.filter, "--no-build-cache")))
                report(dir, setOf(old), setOf(fresh))
                VpsLocalTools.CommandResult(1, output(1))
            } else {
                VpsLocalTools.DefaultCommandRunner.run(args, dir)
            }
        }
        val first = verifier.check("owner/repo", sha, root, output(2), 0, null, run)!!
        assertEquals(setOf(old), first.decision.alreadyRed)
        assertEquals(setOf(fresh), first.decision.remaining)
        assertFalse(first.decision.passed)
        assertEquals(1, calls)
        val second = verifier.check("owner/repo", sha, root, output(2), 0, null, run)!!
        assertEquals(first, second)
        assertEquals(1, calls)
        report(root, setOf(old))
        val mixedOutput =
            output(1) + "\n* What went wrong:\nExecution failed for task ':core:compileKotlin'.\n> Compilation error"
        val mixed = verifier.check("owner/repo", sha, root, mixedOutput, 0, null, run)!!
        assertEquals(setOf(old), mixed.decision.alreadyRed)
        assertFalse(mixed.passed)
        report(root, setOf(old, fresh))
        verifier.check("other/repo", sha, root, output(2), 0, null, run)
        assertEquals(2, calls)
        File(root, "another").writeText("next base")
        git(root, "add", "another")
        git(root, "commit", "-qm", "next base")
        val nextSha = git(root, "rev-parse", "HEAD")
        verifier.check("owner/repo", nextSha, root, output(2), 0, null, run)
        assertEquals(3, calls)
        assertEquals("job change", File(root, "tracked").readText())
        assertEquals(1, git(root, "worktree", "list", "--porcelain").lines().count { it.startsWith("worktree ") })
    }

    @Test
    fun unsuccessfulBaselineRunDoesNotExcludeFailures() {
        val root = tmp.newFolder()
        git(root, "init", "-q")
        git(root, "config", "user.email", "test@example.invalid")
        git(root, "config", "user.name", "Test")
        File(root, "gradlew").writeText("wrapper")
        File(root, "settings.gradle.kts").writeText("")
        git(root, "add", ".")
        git(root, "commit", "-qm", "base")
        report(root, setOf(old))
        val sha = git(root, "rev-parse", "HEAD")
        val run: (List<String>, File) -> VpsLocalTools.CommandResult = { args, dir ->
            if (args.first() == "./gradlew") VpsLocalTools.CommandResult(1, "Compilation failed")
            else VpsLocalTools.DefaultCommandRunner.run(args, dir)
        }
        val decision = GradleBaselineVerifier().check("owner/repo", sha, root, output(1), 0, null, run)!!.decision
        assertEquals(setOf(old), decision.remaining)
        assertFalse(decision.passed)
    }

    @Test
    fun tests_named_in_the_prompt_or_changed_by_the_job_are_never_excused() {
        val other = TestId(":core:test", "example.OtherTest", "x")
        val nested = TestId(":core:test", "example.ChangedTest\$Inner", "y")
        val red = setOf(old, other, nested)
        assertEquals(setOf(old), BaselineVerification.protectedTests(red, listOf("ExampleTest"), emptyList()))
        assertEquals(
            setOf(nested),
            BaselineVerification.protectedTests(red, emptyList(), listOf("core/src/test/java/example/ChangedTest.kt")),
        )
        assertTrue(BaselineVerification.protectedTests(red, listOf("Unrelated"), listOf("README.md")).isEmpty())
    }
}
