package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class IncrementalTestSelectorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun gradleRepo(): File = tmp.newFolder("gradle").also { File(it, "gradlew").writeText("") }

    @Test
    fun gradleMapsChangedFilesToAffectedModules() {
        val repo = gradleRepo()

        val plan =
            IncrementalTestSelector.selectPlan(
                listOf("core/src/main/A.kt", "vps-runner/src/test/B.kt", "app/src/main/C.kt"),
                repo,
            )

        assertEquals("gradle", plan.buildSystem)
        assertFalse(plan.fallbackToFull)
        assertEquals(listOf(":core", ":vps-runner", ":app"), plan.affectedModules)
        assertEquals(
            listOf("./gradlew :core:test", "./gradlew :vps-runner:test", "./gradlew :app:testDebugUnitTest"),
            plan.commands,
        )
    }

    @Test
    fun gradleRootBuildScriptForcesFullFallback() {
        val repo = gradleRepo()

        val plan = IncrementalTestSelector.selectPlan(listOf("core/src/A.kt", "gradle/libs.versions.toml"), repo)

        assertTrue(plan.fallbackToFull)
        assertEquals(listOf("./gradlew test"), plan.commands)
    }

    @Test
    fun cargoMapsChangedFilesToCrates() {
        val repo = tmp.newFolder("cargo")
        File(repo, "Cargo.toml").writeText("[workspace]")

        val plan =
            IncrementalTestSelector.selectPlan(
                listOf("crates/odds/src/lib.rs", "crates/engine/src/main.rs"),
                repo,
            )

        assertEquals("cargo", plan.buildSystem)
        assertFalse(plan.fallbackToFull)
        assertEquals(listOf("odds", "engine"), plan.affectedModules)
        assertEquals(listOf("cargo test -p odds", "cargo test -p engine"), plan.commands)
    }

    @Test
    fun cargoManifestForcesWorkspaceFallback() {
        val repo = tmp.newFolder("cargo-root")
        File(repo, "Cargo.toml").writeText("[workspace]")

        val plan = IncrementalTestSelector.selectPlan(listOf("Cargo.lock"), repo)

        assertTrue(plan.fallbackToFull)
        assertEquals(listOf("cargo test"), plan.commands)
    }

    @Test
    fun emptyChangesAndUnknownRepoFallBack() {
        val repo = tmp.newFolder("unknown")

        val empty = IncrementalTestSelector.selectPlan(emptyList(), repo)
        val unknown = IncrementalTestSelector.selectPlan(listOf("README.md"), repo)

        assertTrue(empty.fallbackToFull)
        assertTrue(unknown.fallbackToFull)
        assertTrue(empty.commands.isEmpty())
        assertTrue(unknown.commands.isEmpty())
    }
}
