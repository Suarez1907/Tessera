package com.suarez.coder.vps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CoreShellTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val repo by lazy { CoreTestRepo(tmp.newFolder("wt").canonicalFile) }
    private val shell by lazy { CoreShell(repo.root, repo.tools) }

    private val failingBuild =
        """
        echo "> Task :core:compileKotlin FAILED"
        echo "e: file://${'$'}PWD/core/src/main/java/a/Foo.kt:12:5 Unresolved reference 'bar'."
        for i in ${'$'}(seq 1 60); do echo "noise ${'$'}i"; done
        echo "FAILURE: Build failed with an exception."
        echo "BUILD FAILED in 3s"
        exit 1
        """.trimIndent()

    @Test
    fun aPipeCannotHideAFailedBuild() {
        repo.gradlew(failingBuild)
        val run = shell.run("./gradlew :core:test 2>&1 | tail -3", null)

        assertEquals(1, run.exitCode)
        assertTrue(run.text, run.text.startsWith("exit=1 "))
        assertTrue(run.text, run.text.contains("the last command of the line returned 0"))
        assertTrue("the compile error above the tail is listed", run.text.contains("core/src/main/java/a/Foo.kt:12:5 Unresolved reference 'bar'"))
        assertFalse(run.check!!.passed)
        assertEquals(BuildCommands.Kind.TEST, run.check!!.kind)
    }

    @Test
    fun grepWithoutAMatchDoesNotFailAPassingBuild() {
        repo.gradlew("echo 'BUILD SUCCESSFUL in 1s'")
        val run = shell.run("./gradlew :core:test 2>&1 | grep FAILED", null)

        assertTrue(run.text, run.text.startsWith("exit=0 "))
        assertTrue(run.text, run.text.contains("a later command of the line returned 1"))
        assertTrue(run.check!!.passed)
        assertTrue(run.check!!.failures.isEmpty())
    }

    @Test
    fun aClosedPipeDoesNotStopTheBuild() {
        repo.gradlew("for i in \$(seq 1 5000); do echo \"line \$i\"; done; echo finished > done.txt; exit 0")
        val run = shell.run("./gradlew :core:test 2>&1 | head -2", null)

        assertTrue(run.text, run.check!!.passed)
        assertEquals("finished", repo.read("done.txt").trim())
    }

    @Test
    fun readsTheStatusOfBuildsInLongerLines() {
        repo.gradlew(failingBuild)
        assertFalse(shell.run("./gradlew :core:test > out.log 2>&1; echo \"exit=\$?\"; tail -2 out.log", null).check!!.passed)
        assertFalse(shell.run("./gradlew :core:test || true", null).check!!.passed)
        assertFalse(shell.run("(cd . && ./gradlew :core:test 2>&1) | tail -1", null).check!!.passed)
        assertFalse(shell.run("set -euo pipefail\n./gradlew :core:test 2>&1 | tail -1", null).check!!.passed)
        val redirected = shell.run("./gradlew :core:test > out.log 2>&1; tail -1 out.log", null)
        assertTrue(redirected.text, redirected.check!!.failures.single().contains("Unresolved reference 'bar'"))
    }

    @Test
    fun listsFailingTestsFromTheReports() {
        repo.gradlew(
            """
            mkdir -p core/build/test-results/test
            cat > core/build/test-results/test/TEST-a.FooTest.xml <<'XML'
            <testsuite><testcase name="adds" classname="a.FooTest"><failure message="expected:&lt;3&gt; but was:&lt;4&gt;"/></testcase></testsuite>
            XML
            echo "2 tests completed, 1 failed"; echo "BUILD FAILED in 1s"; exit 1
            """.trimIndent(),
        )
        val run = shell.run("./gradlew :core:test --tests '*.FooTest' 2>&1 | tail -1", null)
        assertEquals(listOf("a.FooTest.adds: expected:<3> but was:<4>"), run.check!!.failures)
        assertTrue(run.text, run.text.contains("- a.FooTest.adds: expected:<3> but was:<4>"))
    }

    @Test
    fun plainCommandsKeepTheirExitCode() {
        val run = shell.run("echo hi; exit 3", null)
        assertEquals(3, run.exitCode)
        assertTrue(run.text.startsWith("exit=3 "))
        assertTrue(run.text.contains("hi"))
        assertNull(run.check)
    }

    @Test
    fun blocksWhatLeavesTheWorktree() {
        assertEquals(126, shell.run("git push origin main", null).exitCode)
        assertEquals(126, shell.run("sudo ls", null).exitCode)
        assertEquals(126, shell.run("cat /etc/passwd", null).exitCode)
    }

    @Test
    fun longOutputKeepsItsStartAndItsEnd() {
        val run = shell.run("seq 1 40000", null)
        assertTrue(run.text.contains("\n1\n2\n"))
        assertTrue(run.text.endsWith("40000"))
        assertTrue(run.text.length < 20_000)
        assertTrue(run.text.contains("left out here"))
    }

    @Test
    fun aRunLeavesNoTraceInTheTree() {
        repo.gradlew("exit 0")
        repo.commit()
        val before = repo.toolbox.tree.fingerprint()
        shell.run("./gradlew :core:test | tail -1", null)
        assertEquals(before, repo.toolbox.tree.fingerprint())
        assertEquals(emptyList<String>(), repo.toolbox.changedPaths())
    }
}
