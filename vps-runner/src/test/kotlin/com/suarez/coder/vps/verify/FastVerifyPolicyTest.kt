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
    fun `build gradle kts changed returns full gradle`() {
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
    fun `settings gradle kts changed returns full gradle`() {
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
    fun `cargo toml changed returns full cargo`() {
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
    fun `intermediate gradle with isolated source kt returns inner loop with tests`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Foo.kt"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test --tests *FooTest", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertEquals("isolated source/test changes", plan.skippedFullSuiteReason)
        assertEquals(50, plan.estimatedSavingsPct)
    }

    @Test
    fun `intermediate gradle with isolated test kt returns inner loop targeting test`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/test/kotlin/com/suarez/coder/vps/FooTest.kt"),
                buildSystem = "gradle",
                isFinalGate = false,
            )
        assertEquals("./gradlew :vps-runner:test --tests *FooTest", plan.innerLoopCommand)
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertEquals("isolated source/test changes", plan.skippedFullSuiteReason)
        assertEquals(50, plan.estimatedSavingsPct)
    }

    @Test
    fun `intermediate cargo isolated source returns crate lib and workspace final`() {
        val plan =
            FastVerifyPolicy.createPlan(
                changedFiles = listOf("vps-runner/src/main/kotlin/com/suarez/coder/vps/Bar.rs"),
                buildSystem = "cargo",
                isFinalGate = false,
            )
        assertEquals("cargo test -p vps-runner --lib", plan.innerLoopCommand)
        assertEquals("cargo test --workspace", plan.finalGateCommand)
        assertEquals("isolated source/test changes", plan.skippedFullSuiteReason)
        assertEquals(50, plan.estimatedSavingsPct)
    }

    @Test
    fun `multiple changed files isolated returns correct test targeting`() {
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
        val innerCmd = plan.innerLoopCommand
        assert(innerCmd.contains("--tests"))
        assert(innerCmd.contains("*FooTest"))
        assert(innerCmd.contains("*BarTest"))
        assertEquals("./gradlew :vps-runner:test", plan.finalGateCommand)
        assertEquals("isolated source/test changes", plan.skippedFullSuiteReason)
        assertEquals(50, plan.estimatedSavingsPct)
    }
}
