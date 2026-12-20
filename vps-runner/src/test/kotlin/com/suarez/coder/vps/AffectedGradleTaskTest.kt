package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AffectedGradleTaskTest {
    @Test
    fun benchAndDocsChangesRunNoGradle() {
        assertEquals(
            VpsLocalTools.NO_GRADLE_MODULE_TASK,
            VpsLocalTools.resolveAffectedGradleTask(listOf("bench/run.py"), "testDebugUnitTest"),
        )
        assertEquals(
            VpsLocalTools.NO_GRADLE_MODULE_TASK,
            VpsLocalTools.resolveAffectedGradleTask(listOf("docs/x.md"), "testDebugUnitTest"),
        )
    }

    @Test
    fun rootSourceFilesKeepDefaultTask() {
        assertEquals("testDebugUnitTest", VpsLocalTools.resolveAffectedGradleTask(listOf("Calc.kt"), "testDebugUnitTest"))
        assertEquals("testDebugUnitTest", VpsLocalTools.resolveAffectedGradleTask(listOf("src/main/A.kt"), "testDebugUnitTest"))
        assertEquals("testDebugUnitTest", VpsLocalTools.resolveAffectedGradleTask(listOf("bench/run.py", "Calc.kt"), "testDebugUnitTest"))
    }

    @Test
    fun mixedBenchAndCoreRunsCoreTasks() {
        assertEquals(
            ":core:test :vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(listOf("bench/run.py", "core/src/main/kotlin/A.kt"), "testDebugUnitTest"),
        )
    }

    @Test
    fun emptyInputKeepsDefaultTask() {
        assertEquals("testDebugUnitTest", VpsLocalTools.resolveAffectedGradleTask(emptyList(), "testDebugUnitTest"))
    }

    @Test
    fun gradleBuildFileStillRunsAppSuite() {
        assertEquals(
            ":app:testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(listOf("gradle/libs.versions.toml"), "testDebugUnitTest"),
        )
    }

    @Test
    fun pythonTargetsAreTopLevelDirectoriesOrRootFiles() {
        assertEquals(
            listOf("bench", "tools"),
            VpsLocalTools.pythonVerifyTargets(listOf("bench/run.py", "bench/x/y.py", "tools/a.py", "docs/x.md")),
        )
        assertEquals(listOf("setup.py"), VpsLocalTools.pythonVerifyTargets(listOf("setup.py")))
        assertNull(VpsLocalTools.pythonVerifyTargets(listOf("docs/x.md")))
    }

    @Test
    fun pythonCommandNeedsChangedPythonAndPython3() {
        assertEquals(
            "python3 -m pytest -q 'bench'",
            VpsLocalTools.pythonVerifyCommand(listOf("bench/run.py"), python3Available = true),
        )
        assertNull(VpsLocalTools.pythonVerifyCommand(listOf("bench/run.py"), python3Available = false))
        assertNull(VpsLocalTools.pythonVerifyCommand(listOf("docs/x.md"), python3Available = true))
        assertEquals(
            "python3 -m pytest -q 'tool.py'",
            VpsLocalTools.pythonVerifyCommand(listOf("tool.py"), python3Available = true),
        )
    }
}
