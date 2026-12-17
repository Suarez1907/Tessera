package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FastVerifyPolicyTest {
    @Test
    fun `finalGate true returns full command with skipped null`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt"),
                buildSystem = "gradle",
                isFinalGate = true,
            )
        assertEquals("./gradlew :vps-runner:test", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertNull(plan.skippedFullSuiteReason)
        assertNull(plan.estimatedSavingsPct)
    }

    @Test
    fun `gradle inner loop targets matching test class`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test --tests \"FooTest\"", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertEquals("targeted unit tests only", plan.skippedFullSuiteReason)
        assertEquals(70, plan.estimatedSavingsPct)
    }

    @Test
    fun `gradle inner loop handles test file directly`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/test/kotlin/com/suarez/coder/vps/FooTest.kt"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test --tests \"FooTest\"", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
    }

    @Test
    fun `gradle build config change forces full suite`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/build.gradle.kts"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertNull(plan.skippedFullSuiteReason)
        assertNull(plan.estimatedSavingsPct)
    }

    @Test
    fun `gradle settings change forces full suite`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("settings.gradle.kts"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertNull(plan.skippedFullSuiteReason)
        assertNull(plan.estimatedSavingsPct)
    }

    @Test
    fun `cargo inner loop targets crate`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Bar.rs"),
                buildSystem = "cargo",
                isFinalGate = false,
            )
        assertEquals("cargo test -p vps-runner --lib", plan.innerLoopCommand)
        assertEquals("cargo test --workspace", plan.finalGateCommand)
        assertEquals("targeted crate tests only", plan.skippedFullSuiteReason)
        assertEquals(60, plan.estimatedSavingsPct)
    }

    @Test
    fun `cargo toml change forces full workspace`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("Cargo.toml"),
                buildSystem = "cargo",
                isFinalGate = false,
            )
        assertEquals("cargo test --workspace", plan.innerLoopCommand)
        assertEquals("cargo test --workspace", plan.finalGateCommand)
        assertNull(plan.skippedFullSuiteReason)
        assertNull(plan.estimatedSavingsPct)
    }

    @Test
    fun `multiple files produce combined test filter`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles =
                    listOf(
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt",
                        "vps-runner/src/main/kotlin/com/suarez/coder/vps/Bar.kt",
                    ),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        val inner = plan.innerLoopCommand
        assert(inner.contains("--tests"))
        assert(inner.contains("FooTest"))
        assert(inner.contains("BarTest"))
    }
}