package com.suarez.coder.vps.test

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SmartAffectedTestPlannerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `Kotlin transitive call graph targets only affected test class`() {
        val repo = gradleRepo()
        repo.write(
            "core/src/main/kotlin/com/example/A.kt",
            "package com.example\nclass A\n",
        )
        repo.write(
            "core/src/main/kotlin/com/example/B.kt",
            "package com.example\nclass B { fun useA() = A() }\n",
        )
        repo.write(
            "core/src/test/kotlin/com/example/ATest.kt",
            "package com.example\nclass ATest { fun verifiesA() = B().useA() }\n",
        )
        repo.write(
            "core/src/test/kotlin/com/example/UnrelatedTest.kt",
            "package com.example\nclass UnrelatedTest\n",
        )

        val plan = SmartAffectedTestPlanner().plan(
            repo.toPath(),
            listOf(repo.toPath().resolve("core/src/main/kotlin/com/example/A.kt")),
        )

        assertFalse(plan.fallbackToFull)
        assertEquals(listOf(":core"), plan.affectedModules)
        assertEquals(listOf("com.example.ATest"), plan.targetedTests)
        assertEquals(
            listOf("./gradlew :core:test --tests com.example.ATest"),
            plan.commands,
        )
        assertFalse(plan.commands.single().contains("UnrelatedTest"))
        assertTrue(plan.planSummary.contains("Targeted 1 test class"))
    }

    @Test
    fun `Rust crate and transitive integration test use module and test target filters`() {
        val repo = tmp.newFolder("cargo")
        repo.write("Cargo.toml", "[workspace]\nmembers = [\"crates/engine\"]\n")
        repo.write("crates/engine/Cargo.toml", "[package]\nname = \"engine\"\nversion = \"0.1.0\"\n")
        repo.write("crates/engine/src/lib.rs", "pub mod engine;\n")
        repo.write(
            "crates/engine/src/engine.rs",
            "pub struct Engine;\n#[cfg(test)]\nmod tests { #[test] fn works() {} }\n",
        )
        repo.write(
            "crates/engine/tests/engine_test.rs",
            "use engine::engine::Engine;\n#[test]\nfn integration() { let _ = Engine; }\n",
        )

        val plan = SmartAffectedTestPlanner().plan(
            repo.toPath(),
            listOf(repo.toPath().resolve("crates/engine/src/engine.rs")),
        )

        assertFalse(plan.fallbackToFull)
        assertEquals(listOf("engine"), plan.affectedModules)
        assertEquals(
            listOf(
                "cargo test -p engine --test engine_test",
                "cargo test -p engine engine::tests",
            ),
            plan.commands,
        )
        assertTrue(plan.planSummary.contains("Rust test target"))
    }

    @Test
    fun `Gradle build script falls back to full suite`() {
        val repo = gradleRepo()
        repo.write("build.gradle.kts", "plugins {}\n")

        val plan = SmartAffectedTestPlanner().plan(
            repo.toPath(),
            listOf(repo.toPath().resolve("build.gradle.kts")),
        )

        assertTrue(plan.fallbackToFull)
        assertEquals(listOf("./gradlew test"), plan.commands)
        assertTrue(plan.targetedTests.isEmpty())
        assertTrue(plan.planSummary.contains("shared build/config"))
    }

    @Test
    fun `Cargo manifest falls back to full workspace suite`() {
        val repo = tmp.newFolder("cargo-manifest")
        repo.write("Cargo.toml", "[workspace]\n")

        val plan = SmartAffectedTestPlanner().plan(
            repo.toPath(),
            listOf(repo.toPath().resolve("Cargo.toml")),
        )

        assertTrue(plan.fallbackToFull)
        assertEquals(listOf("cargo test"), plan.commands)
        assertTrue(plan.targetedTests.isEmpty())
        assertTrue(plan.planSummary.contains("Full cargo test suite"))
    }

    @Test
    fun `too many affected tests fall back to module test without test filters`() {
        val repo = gradleRepo()
        repo.write("core/src/main/kotlin/A.kt", "class A\n")
        (1..3).forEach { index ->
            repo.write("core/src/test/kotlin/A${index}Test.kt", "class A${index}Test { fun a() = A() }\n")
        }

        val plan = SmartAffectedTestPlanner(maxTargetedTests = 2).plan(
            repo.toPath(),
            listOf(repo.toPath().resolve("core/src/main/kotlin/A.kt")),
        )

        assertFalse(plan.fallbackToFull)
        assertEquals(listOf("./gradlew :core:test"), plan.commands)
        assertTrue(plan.targetedTests.isEmpty())
        assertTrue(plan.planSummary.contains("exceed limit 2"))
    }

    private fun gradleRepo(): File = tmp.newFolder("gradle-${System.nanoTime()}").also {
        it.write("gradlew", "#!/bin/sh\n")
        it.write("settings.gradle.kts", "include(\":core\")\n")
    }

    private fun File.write(relativePath: String, content: String) {
        resolve(relativePath).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }
}
