package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class VpsLocalToolsTest {
    @Test
    fun resolveAffectedGradleTask_emptyReturnsDefault() {
        assertEquals(
            "testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(emptyList()),
        )
        assertEquals(
            ":core:test",
            VpsLocalTools.resolveAffectedGradleTask(emptyList(), ":core:test"),
        )
    }

    @Test
    fun resolveAffectedGradleTask_vpsRunnerOnly() {
        assertEquals(
            ":vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(
                listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/VpsLocalTools.kt"),
            ),
        )
    }

    @Test
    fun resolveAffectedGradleTask_coreOnlyAndCorePlusVpsRunner() {
        assertEquals(
            ":core:test :vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(listOf("core/src/main/java/A.kt")),
        )
        assertEquals(
            ":core:test :vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(
                listOf("core/src/main/java/A.kt", "vps-runner/src/main/kotlin/B.kt"),
            ),
        )
    }

    @Test
    fun resolveAffectedGradleTask_appAndRootBuildIncludeAppTask() {
        assertEquals(
            ":app:testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(listOf("app/src/main/java/A.kt")),
        )
        assertEquals(
            ":app:testDebugUnitTest :core:test :vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(
                listOf(
                    "app/src/main/java/A.kt",
                    "core/src/main/java/B.kt",
                    "vps-runner/src/main/kotlin/C.kt",
                ),
            ),
        )
        assertEquals(
            ":app:testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(listOf("build.gradle.kts")),
        )
        assertEquals(
            ":app:testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(listOf("settings.gradle.kts")),
        )
        assertEquals(
            ":app:testDebugUnitTest",
            VpsLocalTools.resolveAffectedGradleTask(listOf("gradle/libs.versions.toml")),
        )
        assertEquals(
            ":app:testDebugUnitTest :vps-runner:test",
            VpsLocalTools.resolveAffectedGradleTask(
                listOf("build.gradle", "vps-runner/src/main/kotlin/C.kt"),
            ),
        )
    }

    @Test
    fun resolveAffectedGradleTask_docsOnlyRunsNoGradle() {
        assertEquals(
            VpsLocalTools.NO_GRADLE_MODULE_TASK,
            VpsLocalTools.resolveAffectedGradleTask(listOf("docs/readme.md")),
        )
    }

    @Test
    fun buildGradleCommand_multiTaskAndTestsFilter() {
        val cmd =
            VpsLocalTools.buildGradleCommand(
                ":core:test :vps-runner:test",
                tests = "com.suarez.coder.vps.VpsLocalToolsTest",
            )
        assertEquals(
            listOf(
                "./gradlew",
                ":core:test",
                ":vps-runner:test",
                "--tests",
                "com.suarez.coder.vps.VpsLocalToolsTest",
                "--build-cache",
                "--parallel",
            ),
            cmd,
        )
    }

    @Test
    fun buildGradleCommand_testsViaExtraArgsAndNoDaemonFiltered() {
        val cmd =
            VpsLocalTools.buildGradleCommand(
                ":vps-runner:test --no-daemon",
                extraArgs = listOf("--tests", "com.suarez.coder.vps.VpsLocalToolsTest"),
            )
        assertTrue(cmd.contains("--tests"))
        assertTrue(cmd.contains("com.suarez.coder.vps.VpsLocalToolsTest"))
        assertFalse(cmd.contains("--no-daemon"))
        assertEquals(1, cmd.count { it == "--build-cache" })
        assertEquals(1, cmd.count { it == "--parallel" })
    }

    @Test
    fun buildGradleCommand_rejectsUnsafeTokens() {
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand("test; rm -rf /") }.isFailure)
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand("test && echo hi") }.isFailure)
        assertTrue(
            runCatching {
                VpsLocalTools.buildGradleCommand(":vps-runner:test", tests = "Foo;rm")
            }.isFailure,
        )
        assertTrue(
            runCatching {
                VpsLocalTools.buildGradleCommand(":vps-runner:test", tests = "Foo|Bar")
            }.isFailure,
        )
        assertTrue(runCatching { VpsLocalTools.buildGradleCommand("--no-daemon") }.isFailure)
    }

    @Test
    fun resolveFinalGradleTask_onlyDefaultIsDynamic() {
        val runner = VpsWheelJobRunner()
        assertEquals(
            ":vps-runner:test",
            runner.resolveFinalGradleTask(
                "testDebugUnitTest",
                listOf("vps-runner/src/main/kotlin/A.kt"),
            ),
        )
        assertEquals(
            ":core:test :vps-runner:test",
            runner.resolveFinalGradleTask(
                "testDebugUnitTest",
                listOf("core/src/main/java/A.kt"),
            ),
        )
        assertEquals(
            "testDebugUnitTest",
            runner.resolveFinalGradleTask("testDebugUnitTest", emptyList()),
        )
        assertEquals(
            ":app:testDebugUnitTest",
            runner.resolveFinalGradleTask(
                ":app:testDebugUnitTest",
                listOf("vps-runner/src/main/kotlin/A.kt"),
            ),
        )
    }

    @Test
    fun evalFinalVerificationUsesChangedModulesAndNamedTests() {
        val runner = VpsWheelJobRunner()
        val core = listOf("core/src/main/java/A.kt")
        assertEquals(":core:test", runner.resolveFinalGradleTask("testDebugUnitTest", core, true))
        assertEquals(
            ":core:test --tests ExampleTest --tests com.example.OtherTests",
            runner.resolveFinalGradleTask(
                "testDebugUnitTest", core, true,
                "Run ExampleTest.kt, ExampleTest and com.example.OtherTests.",
            ),
        )
        assertEquals(
            ":core:test --tests CoreTest :vps-runner:test --tests RunnerTest",
            runner.resolveFinalGradleTask(
                "testDebugUnitTest", core + listOf(
                    "vps-runner/src/main/kotlin/B.kt", "core/src/test/CoreTest.kt", "vps-runner/src/test/RunnerTest.kt",
                ), true,
                "CoreTest and RunnerTest",
            ),
        )
        assertEquals(
            ":core:test --tests TestUnknown :vps-runner:test --tests TestUnknown",
            runner.resolveFinalGradleTask(
                "testDebugUnitTest", core + "vps-runner/src/main/kotlin/B.kt", true, "TestUnknown",
            ),
        )
        assertEquals(
            ":core:test :vps-runner:test",
            runner.resolveFinalGradleTask("testDebugUnitTest", core, false, "ExampleTest"),
        )
        assertEquals(
            ":core:compileKotlin",
            runner.resolveFinalGradleTask(":core:compileKotlin", core, true, "ExampleTest"),
        )
        assertEquals(
            ":core:test --tests ExampleTest",
            runner.resolveFinalGradleTask(":core:test", core, true, "ExampleTest"),
        )
    }

    @Test
    fun evalFinalVerificationDoesNotFilterToHiddenTestsNotYetInstalled() {
        val root = Files.createTempDirectory("eval-final-tests").toFile()
        try {
            val runner = VpsWheelJobRunner()
            val core = listOf("core/src/main/java/A.kt")
            val hidden = setOf("core/src/test/kotlin/HiddenTest.kt")
            assertEquals(
                ":core:test",
                runner.resolveFinalGradleTask("testDebugUnitTest", core, true, "HiddenTest", root),
            )
            val test = File(root, hidden.single())
            test.parentFile.mkdirs()
            test.writeText("class HiddenTest")
            assertEquals(
                ":core:test --tests HiddenTest",
                runner.resolveFinalGradleTask("testDebugUnitTest", core, true, "HiddenTest", root),
            )
        } finally {
            root.deleteRecursively()
        }
    }
}
