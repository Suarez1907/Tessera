package com.suarez.coder.vps.test

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmartAffectedTestPlannerTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var repoRoot: File
    private lateinit var planner: SmartAffectedTestPlanner

    @Before
    fun setUp() {
        repoRoot = tempFolder.root
        planner = SmartAffectedTestPlanner()
    }

    @Test
    fun `kotlin transitive call graph test targeting`() {
        // Setup Gradle project
        File(repoRoot, "gradlew").createNewFile()
        File(repoRoot, "settings.gradle.kts").writeText("include(\":core\")")
        val coreDir = File(repoRoot, "core/src/main/kotlin/com/example")
        coreDir.mkdirs()
        File(coreDir, "Foo.kt").writeText("class Foo { fun bar() = 1 }")
        File(coreDir, "Bar.kt").writeText("class Bar { fun use() = Foo().bar() }")
        val testDir = File(repoRoot, "core/src/test/kotlin/com/example")
        testDir.mkdirs()
        File(testDir, "FooTest.kt").writeText("class FooTest { fun testBar() {} }")

        val plan = planner.planTests(repoRoot, listOf("core/src/main/kotlin/com/example/Foo.kt"))

        assertFalse(plan.fallbackToFull)
        assertTrue(plan.commands.any { it.contains(":core:test") })
        assertTrue(plan.planSummary.contains("Targeted"))
    }

    @Test
    fun `rust crate module test targeting`() {
        // Setup Cargo project
        File(repoRoot, "Cargo.toml").writeText("[package]\nname = \"test\"")
        val srcDir = File(repoRoot, "src")
        srcDir.mkdirs()
        File(srcDir, "lib.rs").writeText("pub mod foo;")
        File(srcDir, "foo.rs").writeText("pub fn bar() -> i32 { 1 }")

        val plan = planner.planTests(repoRoot, listOf("src/foo.rs"))

        assertFalse(plan.fallbackToFull)
        assertTrue(plan.commands.any { it.contains("cargo test") })
        assertTrue(plan.planSummary.contains("Targeted"))
    }

    @Test
    fun `full suite fallback on build gradle kts change`() {
        File(repoRoot, "gradlew").createNewFile()
        File(repoRoot, "build.gradle.kts").writeText("plugins {}")

        val plan = planner.planTests(repoRoot, listOf("build.gradle.kts"))

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.commands.any { it.contains("./gradlew test") })
        assertTrue(plan.planSummary.contains("shared config"))
    }

    @Test
    fun `full suite fallback on cargo toml change`() {
        File(repoRoot, "Cargo.toml").writeText("[package]\nname = \"test\"")

        val plan = planner.planTests(repoRoot, listOf("Cargo.toml"))

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.commands.any { it.contains("cargo test") })
        assertTrue(plan.planSummary.contains("shared config"))
    }

    @Test
    fun `full suite fallback when affected count exceeds max`() {
        File(repoRoot, "gradlew").createNewFile()
        File(repoRoot, "settings.gradle.kts").writeText("include(\":core\")")
        val coreDir = File(repoRoot, "core/src/main/kotlin/com/example")
        coreDir.mkdirs()
        File(coreDir, "Foo.kt").writeText("class Foo { fun bar() = 1 }")
        // Create many dependents
        repeat(15) { i ->
            File(coreDir, "Dependent$i.kt").writeText("class Dependent$i { fun use() = Foo().bar() }")
        }

        val plan = planner.planTests(repoRoot, listOf("core/src/main/kotlin/com/example/Foo.kt"))

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.planSummary.contains("too many affected"))
    }
}
