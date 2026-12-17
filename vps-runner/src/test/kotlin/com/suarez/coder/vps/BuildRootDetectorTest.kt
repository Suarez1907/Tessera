package com.suarez.coder.vps

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuildRootDetectorTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun gradleRootPrefersRepoThenAndroidThenApp() {
        val repo = tmp.newFolder("repo")
        assertNull(BuildRootDetector.gradleRoot(repo))

        File(repo, "app").mkdirs()
        File(repo, "app/gradlew").writeText("")
        assertEquals(File(repo, "app"), BuildRootDetector.gradleRoot(repo))

        File(repo, "android").mkdirs()
        File(repo, "android/gradlew").writeText("")
        assertEquals(File(repo, "android"), BuildRootDetector.gradleRoot(repo))

        File(repo, "gradlew").writeText("")
        assertEquals(repo, BuildRootDetector.gradleRoot(repo))
    }

    @Test
    fun cargoRootPrefersRepoThenBackend() {
        val repo = tmp.newFolder("cargo")
        assertNull(BuildRootDetector.cargoRoot(repo))

        File(repo, "backend").mkdirs()
        File(repo, "backend/Cargo.toml").writeText("[package]")
        assertEquals(File(repo, "backend"), BuildRootDetector.cargoRoot(repo))

        File(repo, "Cargo.toml").writeText("[workspace]")
        assertEquals(repo, BuildRootDetector.cargoRoot(repo))
    }

    @Test
    fun localToolsRunsNestedGradleWrapperInItsBuildRoot() {
        val repo = tmp.newFolder("monorepo")
        File(repo, "android").mkdirs()
        File(repo, "android/gradlew").writeText("")
        var invocation: Pair<List<String>, File>? = null
        val tools =
            VpsLocalTools(
                root = repo,
                commandRunner =
                    VpsLocalTools.CommandRunner { args, cwd ->
                        invocation = args to cwd
                        VpsLocalTools.CommandResult(0, "ok")
                    },
                envProvider = { null },
            )

        assertTrue(tools.hasGradleWrapper())
        assertEquals(0, tools.runGradle("test").exitCode)
        assertEquals(File(repo, "android"), invocation?.second)
        assertEquals("./gradlew", invocation?.first?.first())
    }
}
