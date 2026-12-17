package com.suarez.coder.vps.verify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifierRepairLoopPolicyTest {
    @Test
    fun classifiesClippyAndExtractsSourceLocation() {
        val output =
            """
            warning: this assertion has a constant value
              --> src/odds.rs:148:9
               = help: for further information visit https://rust-lang.github.io/rust-clippy/master/index.html#assertions_on_constants
               = note: `#[warn(clippy::assertions_on_constants)]` on by default
            """.trimIndent()

        val digest = VerifierRepairLoopPolicy.classifyAndExtract("cargo clippy -- -D warnings", 101, output)

        assertEquals(VerifierFailureCategory.LINT_CLIPPY, digest.category)
        assertTrue(digest.diagnostics.any { it.contains("odds.rs:148") })
        assertTrue(digest.diagnostics.any { it.contains("assertions_on_constants") })
        assertTrue(digest.summary.contains("LINT_CLIPPY"))
    }

    @Test
    fun classifiesKotlinCompileErrors() {
        val output =
            """
            e: file:///repo/app/src/main/java/Foo.kt:12:9 Unresolved reference: missingName
            Compilation error. See log for more details
            """.trimIndent()

        val digest = VerifierRepairLoopPolicy.classifyAndExtract("./gradlew :app:compileDebugKotlin", 1, output)

        assertEquals(VerifierFailureCategory.COMPILE_ERROR, digest.category)
        assertTrue(digest.diagnostics.any { it.contains("Unresolved reference: missingName") })
    }

    @Test
    fun classifiesJunitFailureAndLimitsDiagnostics() {
        val output =
            """
            com.example.FirstTest > fails FAILED
            java.lang.AssertionError: expected:<1> but was:<2>
            com.example.SecondTest > alsoFails FAILED
            """.trimIndent()

        val digest = VerifierRepairLoopPolicy.classifyAndExtract("./gradlew test", 1, output, maxDiagnostics = 2)

        assertEquals(VerifierFailureCategory.TEST_FAILURE, digest.category)
        assertEquals(2, digest.diagnostics.size)
        assertTrue(digest.diagnostics.any { it.contains("AssertionError") })
    }

    @Test
    fun microRepairHonorsExitCodeAndAttemptCeiling() {
        val failed = VerifierRepairLoopPolicy.classifyAndExtract("./gradlew test", 1, "FAILED")
        val passed = failed.copy(exitCode = 0)

        assertTrue(VerifierRepairLoopPolicy.shouldAttemptMicroRepair(failed, attemptsUsed = 0))
        assertTrue(VerifierRepairLoopPolicy.shouldAttemptMicroRepair(failed, attemptsUsed = 1))
        assertFalse(VerifierRepairLoopPolicy.shouldAttemptMicroRepair(failed, attemptsUsed = 2))
        assertFalse(VerifierRepairLoopPolicy.shouldAttemptMicroRepair(passed, attemptsUsed = 0))
    }

    @Test
    fun repairPromptContainsCommandCategoryDiagnosticsAndScope() {
        val digest =
            VerifierFailureDigest(
                command = "cargo clippy -- -D warnings",
                exitCode = 101,
                category = VerifierFailureCategory.LINT_CLIPPY,
                diagnostics = listOf("src/odds.rs:148: assertions_on_constants"),
                summary = "clippy failed",
            )

        val prompt = VerifierRepairLoopPolicy.buildRepairPrompt(digest, attemptNumber = 1)

        assertTrue(prompt.contains("cargo clippy -- -D warnings"))
        assertTrue(prompt.contains("LINT_CLIPPY"))
        assertTrue(prompt.contains("src/odds.rs:148"))
        assertTrue(prompt.contains("1/2"))
        assertTrue(prompt.contains("ONLY"))
        assertTrue(prompt.contains("re-verify", ignoreCase = true))
    }
}
