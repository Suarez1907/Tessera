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
    fun `Kotlin transitive call-graph test targeting`() {
        // Create module structure
        val appDir = File(repoRoot, "app/src/main/kotlin/com/example")
        appDir.mkdirs()
        val vpsDir = File(repoRoot, "vps-runner/src/main/kotlin/com/example")
        vpsDir.mkdirs()
        val appTestDir = File(repoRoot, "app/src/test/kotlin/com/example")
        appTestDir.mkdirs()

        // Create source files
        File(appDir, "Foo.kt").writeText("package com.example\nclass Foo { fun bar() = 1 }")
        File(vpsDir, "Consumer.kt").writeText("package com.example\nclass Consumer { fun use() = Foo().bar() }")
        File(appTestDir, "FooTest.kt").writeText("package com.example\nclass FooTest { fun testBar() {} }")

        // Create gradle files
        File(repoRoot, "gradlew").writeText("#!/bin/sh\nexit 0")
        File(repoRoot, "gradlew").setExecutable(true)
        File(repoRoot, "build.gradle.kts").writeText("plugins {}")
        File(repoRoot, "app/build.gradle.kts").writeText("plugins {}")
        File(repoRoot, "vps-runner/build.gradle.kts").writeText("plugins {}")

        val plan = planner.planTests(repoRoot, listOf("app/src/main/kotlin/com/example/Foo.kt"))

        // Should target affected modules
        assertFalse(plan.fallbackToFull)
        assertTrue(plan.commands.isNotEmpty())
        assertTrue(plan.planSummary.contains("affected"))
    }

    @Test
    fun `Rust crate module test targeting`() {
        // Create Rust structure
        val crateDir = File(repoRoot, "crates/core/src")
        crateDir.mkdirs()
        val testDir = File(repoRoot, "crates/core/tests")
        testDir.mkdirs()

        File(crateDir, "lib.rs").writeText("pub fn foo() -> i32 { 1 }")
        File(crateDir, "utils.rs").writeText("pub fn util() {}")
        File(testDir, "integration_test.rs").writeText("#[test]\nfn test_foo() {}")

        File(repoRoot, "Cargo.toml").writeText("[workspace]\nmembers = [\"crates/core\"]")
        File(repoRoot, "crates/core/Cargo.toml").writeText("[package]\nname = \"core\"\nversion = \"0.1.0\"")

        val plan = planner.planTests(repoRoot, listOf("crates/core/src/lib.rs"))

        // Should generate cargo test commands
        assertTrue(plan.commands.isNotEmpty())
        if (!plan.fallbackToFull) {
            assertTrue(plan.commands.any { it.contains("cargo test") })
        }
    }

    @Test
    fun `full-suite fallback on build gradle kts changes`() {
        File(repoRoot, "gradlew").writeText("#!/bin/sh\nexit 0")
        File(repoRoot, "gradlew").setExecutable(true)
        File(repoRoot, "build.gradle.kts").writeText("plugins {}")
        File(repoRoot, "app").mkdirs()
        File(repoRoot, "app/build.gradle.kts").writeText("plugins {}")

        val plan = planner.planTests(repoRoot, listOf("build.gradle.kts"))

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.commands.isNotEmpty())
        assertTrue(plan.planSummary.contains("shared config"))
    }

    @Test
    fun `full-suite fallback on Cargo toml changes`() {
        val crateDir = File(repoRoot, "crates/core/src")
        crateDir.mkdirs()
        File(repoRoot, "Cargo.toml").writeText("[workspace]\nmembers = []")
        File(repoRoot, "crates/core/Cargo.toml").writeText("[package]\nname = \"core\"\nversion = \"0.1.0\"")
        File(crateDir, "lib.rs").writeText("pub fn foo() {}")

        val plan = planner.planTests(repoRoot, listOf("Cargo.toml"))

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.commands.isNotEmpty())
        assertTrue(plan.planSummary.contains("shared config"))
    }

    @Test
    fun `full-suite fallback when affected count exceeds max`() {
        File(repoRoot, "gradlew").writeText("#!/bin/sh\nexit 0")
        File(repoRoot, "gradlew").setExecutable(true)
        File(repoRoot, "build.gradle.kts").writeText("plugins {}")
        File(repoRoot, "app").mkdirs()
        File(repoRoot, "app/build.gradle.kts").writeText("plugins {}")
        File(repoRoot, "vps-runner").mkdirs()
        File(repoRoot, "vps-runner/build.gradle.kts").writeText("plugins {}")

        // Create many files to exceed maxTargetedTests
        val files = mutableListOf<String>()
        repeat(15) { i ->
            val dir = File(repoRoot, "app/src/main/kotlin/com/example$i")
            dir.mkdirs()
            File(dir, "File$i.kt").writeText("package com.example$i\nclass File$i")
            files.add("app/src/main/kotlin/com/example$i/File$i.kt")
        }

        val smallPlanner = SmartAffectedTestPlanner(maxTargetedTests = 5)
        val plan = smallPlanner.planTests(repoRoot, files)

        assertTrue(plan.fallbackToFull)
        assertTrue(plan.planSummary.contains("too many affected"))
    }
}