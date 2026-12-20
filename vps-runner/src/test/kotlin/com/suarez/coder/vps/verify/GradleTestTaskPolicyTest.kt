package com.suarez.coder.vps.verify

import com.suarez.coder.vps.VpsLocalTools
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GradleTestTaskPolicyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val compileTasks =
        listOf(
            ":core:compileKotlin",
            ":core:compileTestKotlin",
            ":app:compileDebugKotlin",
            ":app:compileDebugUnitTestKotlin",
            ":core:compileJava",
            "compileKotlin",
            ":core:assemble",
            ":app:assembleDebug",
            ":app:assembleDebugAndroidTest",
            ":vps-runner:jar",
            ":core:processTestResources",
        )

    @Test
    fun `compile assemble and jar tasks never get --tests on a non-test task`() {
        for (task in compileTasks) {
            val cmd = VpsLocalTools.buildGradleCommand(task, tests = "FooTest")
            val idx = cmd.indexOf("--tests")
            if (idx >= 0) {
                // A filter is only allowed directly after a test task (the module's :test replacement).
                val taskBefore = cmd.subList(0, idx).filter { !it.startsWith("-") && it != "./gradlew" }.last()
                assertTrue("$task: --tests must follow a test task, got $cmd", GradleTestTaskPolicy.isTestTask(taskBefore))
            }
        }
    }

    @Test
    fun `compile task with a filter moves to the module test task`() {
        assertEquals(":core:test" to "FooTest", GradleTestTaskPolicy.sanitize(":core:compileKotlin", "FooTest"))
        assertEquals(":app:testDebugUnitTest" to "FooTest", GradleTestTaskPolicy.sanitize(":app:compileDebugKotlin", "FooTest"))
        val cmd = VpsLocalTools.buildGradleCommand(":core:compileKotlin", tests = "FooTest")
        assertTrue(cmd.contains(":core:test"))
        assertEquals(1, cmd.count { it == "--tests" })
        assertFalse(cmd.contains(":core:compileKotlin"))
    }

    @Test
    fun `compile task without a derivable module drops the filter and keeps the task`() {
        assertEquals("compileKotlin" to null, GradleTestTaskPolicy.sanitize("compileKotlin", "FooTest"))
        assertEquals(":compileKotlin" to null, GradleTestTaskPolicy.sanitize(":compileKotlin", "FooTest"))
        val cmd = VpsLocalTools.buildGradleCommand("compileKotlin", tests = "FooTest")
        assertFalse(cmd.contains("--tests"))
    }

    @Test
    fun `test tasks keep the filter unchanged`() {
        assertEquals(":core:test" to "FooTest", GradleTestTaskPolicy.sanitize(":core:test", "FooTest"))
        assertEquals(":vps-runner:test" to "A --tests B", GradleTestTaskPolicy.sanitize(":vps-runner:test", "A --tests B"))
        assertEquals(":app:testDebugUnitTest" to "FooTest", GradleTestTaskPolicy.sanitize(":app:testDebugUnitTest", "FooTest"))
        assertEquals(":app:connectedDebugAndroidTest" to "FooTest", GradleTestTaskPolicy.sanitize(":app:connectedDebugAndroidTest", "FooTest"))
        assertEquals(1, VpsLocalTools.buildGradleCommand(":core:test", tests = "FooTest A").count { it == "--tests" })
    }

    @Test
    fun `blank filter is dropped and never adds --tests`() {
        assertEquals(":core:compileKotlin" to null, GradleTestTaskPolicy.sanitize(":core:compileKotlin", "  "))
        assertEquals(":core:compileKotlin" to null, GradleTestTaskPolicy.sanitize(":core:compileKotlin", null))
        assertEquals(":core:test" to null, GradleTestTaskPolicy.sanitize(":core:test", ""))
    }

    @Test
    fun `mixed task lists count as non-test and are not left with --tests`() {
        assertFalse(GradleTestTaskPolicy.isTestTask(":core:compileKotlin :core:test"))
        assertEquals(":core:compileKotlin :core:test" to null, GradleTestTaskPolicy.sanitize(":core:compileKotlin :core:test", "FooTest"))
        val cmd = VpsLocalTools.buildGradleCommand(":core:compileKotlin :vps-runner:test", tests = "FooTest")
        assertFalse(cmd.contains("--tests"))
    }

    @Test
    fun `runGradle through a runner never passes --tests to a compile task`() {
        val seen = mutableListOf<String>()
        val tools =
            VpsLocalTools(
                root = tmp.newFolder("gradle-compile"),
                gradleRunner = { effective ->
                    seen += effective
                    VpsLocalTools.GradleResult(0, "BUILD SUCCESSFUL")
                },
            )
        tools.runGradle(":core:compileKotlin", tests = "FooTest")
        tools.runGradle(":core:compileKotlin")
        assertEquals(listOf(":core:test --tests FooTest", ":core:compileKotlin"), seen)
        assertTrue(seen.none { it.contains("compileKotlin --tests") })
    }

    @Test
    fun testTaskOfMapsCompileTasksToTheirModuleTestTask() {
        assertEquals(":core:test", GradleTestTaskPolicy.testTaskOf(":core:compileKotlin"))
        assertEquals(":app:testDebugUnitTest", GradleTestTaskPolicy.testTaskOf(":app:compileDebugKotlin"))
        assertEquals(":core:test", GradleTestTaskPolicy.testTaskOf(":core:test"))
        assertEquals("testDebugUnitTest", GradleTestTaskPolicy.testTaskOf("testDebugUnitTest"))
        assertEquals(null, GradleTestTaskPolicy.testTaskOf("compileKotlin"))
    }
}
