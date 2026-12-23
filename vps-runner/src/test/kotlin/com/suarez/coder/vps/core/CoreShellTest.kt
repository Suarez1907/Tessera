package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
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
    fun namesTheProjectLinesOfAFailure() {
        repo.gradlew(
            """
            mkdir -p core/build/test-results/test
            cat > core/build/test-results/test/TEST-a.FooTest.xml <<'XML'
            <testsuite name="a.FooTest" tests="2"><testcase name="adds" classname="a.FooTest"><failure message="java.lang.NullPointerException">java.lang.NullPointerException
            	at java.base/java.util.Objects.requireNonNull(Objects.java:209)
            	at a.Foo.sum(Foo.kt:33)
            	at a.FooTest.adds(FooTest.kt:12)
            	at org.junit.runners.ParentRunner.run(ParentRunner.java:413)</failure></testcase></testsuite>
            XML
            echo "BUILD FAILED in 1s"; exit 1
            """.trimIndent(),
        )
        val run = shell.run("./gradlew :core:test", null)
        assertTrue(run.text, run.text.contains("- a.FooTest.adds: java.lang.NullPointerException (at Foo.kt:33, FooTest.kt:12)"))
        assertEquals("line numbers shift with every edit, so they are not part of the failure", listOf("a.FooTest.adds: java.lang.NullPointerException"), run.check!!.failures)
    }

    @Test
    fun aPassedTestRunSaysWhatRanAndNothingElse() {
        repo.gradlew(
            """
            mkdir -p core/build/test-results/test
            echo '<?xml version="1.0"?><testsuite name="a.FooTest" tests="3" skipped="0" failures="0"/>' > core/build/test-results/test/TEST-a.FooTest.xml
            echo "Reusing configuration cache."
            echo "> Task :core:compileKotlin UP-TO-DATE"
            echo "w: file:///x/Foo.kt:3:1 Parameter 'a' is never used"
            echo "> Task :core:test"
            echo
            echo "BUILD SUCCESSFUL in 3s"
            echo "4 actionable tasks: 1 executed, 3 up-to-date"
            """.trimIndent(),
        )
        val run = shell.run("./gradlew :core:test 2>&1 | tail -20", null)
        assertEquals("> Task :core:test\n\nBUILD SUCCESSFUL in 3s\n[harness] 3 tests ran and passed: FooTest", run.text.substringAfter('\n'))
    }

    @Test
    fun aTestTaskThatDidNotRunAgainIsExplained() {
        repo.gradlew(
            """
            echo "> Task :app:packageDebugUnitTestForUnitTest UP-TO-DATE"
            echo "> Task :app:testDebugUnitTest FROM-CACHE"
            echo "> Task :core:test UP-TO-DATE"
            echo
            echo "BUILD SUCCESSFUL in 1s"
            """.trimIndent(),
        )
        val run = shell.run("./gradlew test", null)
        assertEquals(
            "> Task :app:testDebugUnitTest FROM-CACHE\n> Task :core:test UP-TO-DATE\n\nBUILD SUCCESSFUL in 1s\n" +
                "[harness] :app:testDebugUnitTest, :core:test did not have to run again: the same tests passed before on exactly these files.",
            run.text.substringAfter('\n'),
        )
    }

    @Test
    fun aForcedRerunBuildsOnlyWhatWasAskedFor() {
        repo.gradlew("echo \"args: $@\"")
        fun shellWith(gradle: String): CoreShell {
            repo.write("gradle/wrapper/gradle-wrapper.properties", "distributionUrl=https\\://services.gradle.org/distributions/gradle-$gradle-bin.zip\n")
            return CoreShell(repo.root, repo.tools)
        }
        val run = shellWith("8.14.3").run("./gradlew :core:test --rerun-tasks", null)
        assertEquals("args: :core:test --rerun\n[harness] Ran the named tasks again with --rerun. --rerun-tasks builds every module again.", run.text.substringAfter('\n'))
        assertEquals("args: :core:test", shellWith("8.14.3").run("./gradlew :core:test", null).text.substringAfter('\n'))
        assertEquals("the option is newer than this Gradle", "args: :core:test --rerun-tasks", shellWith("7.5.1").run("./gradlew :core:test --rerun-tasks", null).text.substringAfter('\n'))
        assertEquals("args: :core:test --rerun-tasks", shell.run("./gradlew :core:test --rerun-tasks", null).text.substringAfter('\n'))
    }

    @Test
    fun aCheckThatCouldNotRunIsNoFailedCheck() {
        repo.program("python3", "case \"\$*\" in *pytest*) echo \"/usr/bin/python3: No module named pytest\"; exit 1 ;; esac")
        val withoutPytest = shell.run("python3 -m pytest -q test_a.py", null)
        assertEquals(1, withoutPytest.exitCode)
        assertNull(withoutPytest.check)
        assertTrue(withoutPytest.text, "says nothing about the code" in withoutPytest.text)

        assertNull("a program that is not there", shell.run("flutter test", null).check)

        repo.program("cargo", "echo \"error: 'cargo-clippy' is not installed for the toolchain 'stable-x86_64-unknown-linux-gnu'\" >&2; exit 1")
        assertNull(shell.run("cargo clippy", null).check)

        repo.program("pytest", "echo 'no tests ran in 0.01s'; exit 5")
        assertNull("no test to run", shell.run("pytest -q", null).check)
        repo.program("pytest", "echo 'FAILED test_a.py::test_adds - assert 3 == 4'; exit 1")
        val failed = shell.run("pytest -q", null)
        assertEquals(listOf("FAILED test_a.py::test_adds - assert 3 == 4"), failed.check!!.failures)
        assertFalse("says nothing about the code" in failed.text)
    }

    @Test
    fun rustErrorsNameTheirPlaceAndFailuresLookTheSameInEveryRun() {
        repo.program(
            "cargo",
            """
            echo "error[E0308]: mismatched types"
            echo "  --> crates/api/src/lib.rs:2:18"
            echo "   |"
            echo "error: could not compile \`api\` (lib) due to 1 previous error"
            exit 101
            """.trimIndent(),
        )
        assertEquals(listOf("crates/api/src/lib.rs:2:18: error[E0308]: mismatched types"), shell.run("cargo test", null).check!!.failures)

        repo.program("cargo", "echo \"thread 'price::tests::adds' (\$\$) panicked at crates/core/src/price.rs:11:9:\"; exit 101")
        val failures = List(2) { shell.run("cargo test", null).check!!.failures }
        assertEquals(listOf("thread 'price::tests::adds' panicked at crates/core/src/price.rs:11:9:"), failures[0])
        assertEquals("the number of the thread is another one in every run", failures[0], failures[1])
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
        assertEquals("as another user", 126, shell.run("sudo -u nobody ls", null).exitCode)
        assertEquals(126, shell.run("cat /etc/passwd", null).exitCode)
    }

    @Test
    fun sudoOutOfHabitIsNoReasonToRefuse() {
        val run = shell.run("sudo echo one && (sudo echo two) | sudo cat", null)
        assertTrue(run.text, run.exitCode == 0 && run.text.endsWith("\none\ntwo"))
    }

    @Test
    fun aCommandThatReadsItsInputDoesNotWaitForOne() {
        repo.write("a.kt", "fun merge() = 1\n")
        assertTrue(shell.run("cat; echo done", 5).text.endsWith("\ndone"))
        if (VpsLocalTools.RIPGREP_AVAILABLE) {
            assertTrue("rg without a path searches the files", shell.run("rg -n merge | head -5", 5).text.contains("a.kt:1:fun merge()"))
        }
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
