package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerCompletionTest {
    @Test
    fun `narration after tool use cannot finish an empty diff`() {
        val decision = workerCompletionDecision(false, true, false, false)
        assertFalse(decision.done)
        assertFalse(decision.canVerify)
        assertFalse(workerCompletionDecision(false, true, false, true).done)
        assertFalse(workerCompletionDecision(false, false, true, false).done)
        assertTrue(workerCompletionDecision(false, true, true, false).done)
    }

    @Test
    fun `explicit finish still needs a diff or passing named tests`() {
        val empty = workerCompletionDecision(true, false, false, false)
        assertTrue(empty.done)
        assertFalse(empty.canVerify)
        assertTrue(workerCompletionDecision(true, false, true, false).canVerify)
        assertTrue(workerCompletionDecision(true, false, false, true).canVerify)
    }

    @Test
    fun `named tests must all pass on the current workspace`() {
        val evidence = NamedTestEvidence("Run FooTest and BarTest")
        evidence.record("test FooTest", 0, "BUILD SUCCESSFUL", "tree")
        assertFalse(evidence.passed("tree"))
        evidence.record("test BarTest", 0, "BUILD SUCCESSFUL", "tree")
        assertTrue(evidence.passed("tree"))
        assertFalse(evidence.passed("other-tree"))
        evidence.record("test FooTest", 1, "failed", "tree")
        assertFalse(evidence.passed("tree"))
    }

    @Test
    fun `unrelated skipped and filtered runs do not establish evidence`() {
        val evidence = NamedTestEvidence("Run :vps-runner:test")
        evidence.record(":vps-runner:test", 0, "NO-SOURCE", "tree")
        assertFalse(evidence.passed("tree"))
        evidence.record(":vps-runner:test FooTest", 0, "BUILD SUCCESSFUL", "tree", filtered = true)
        assertFalse(evidence.passed("tree"))
        evidence.record(":core:test", 0, "BUILD SUCCESSFUL", "tree")
        assertFalse(evidence.passed("tree"))
        evidence.record(":vps-runner:test", 0, "BUILD SUCCESSFUL", "tree")
        assertTrue(evidence.passed("tree"))
        assertFalse(NamedTestEvidence("No test named").passed("tree"))
        val android = NamedTestEvidence("Run :app:testDebugUnitTest")
        android.record(":app:testDebugUnitTest", 0, "BUILD SUCCESSFUL", "tree")
        assertTrue(android.passed("tree"))
    }

    @Test
    fun `finish tool is available to normal and read-only workers`() {
        for (readOnly in listOf(false, true)) {
            val tools = VpsWheelJobRunner.workerToolDefinitions(readOnly) { null }
            val finish =
                (0 until tools.length())
                    .map { tools.getJSONObject(it).getJSONObject("function") }
                    .single { it.getString("name") == "finish" }
            assertTrue(finish.getJSONObject("parameters").getJSONArray("required").toString().contains("summary"))
        }

        @Test
        fun `shell evidence requires the exact named test command and no extra flags`() {
            val command = "./gradlew :vps-runner:test --tests FooTest"
            val evidence = NamedTestEvidence("Run $command")
            evidence.recordShell("$command --dry-run", 0, "BUILD SUCCESSFUL", "tree")
            assertFalse(evidence.passed("tree"))
            evidence.recordShell(command, 0, "BUILD SUCCESSFUL", "tree")
            assertTrue(evidence.passed("tree"))
        }
    }
}
