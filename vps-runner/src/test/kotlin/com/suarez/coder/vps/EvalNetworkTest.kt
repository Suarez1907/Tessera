package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** In two measured jobs the model found the fix of its task on GitHub and copied it, hidden test included. */
class EvalNetworkTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun theAgentOfAnEvaluationJobCannotLookUpTheAnswer() {
        val tools = VpsLocalTools(root = tmp.root)
        tools.networkClosed = true
        for (command in listOf("git ls-remote https://github.com/Suarez1907/Tessera.git", "git ls-remote git@github.com:Suarez1907/Tessera.git")) {
            for (answer in listOf(tools.runRawShell(command), tools.runShell(command))) {
                assertNotEquals(answer.output, 0, answer.exitCode)
                assertTrue(answer.output, answer.output.trimEnd().endsWith(VpsLocalTools.NO_NETWORK_NOTE))
            }
        }
        assertEquals("other output stays as it is", "done", tools.runRawShell("echo done").output.trim())
    }
}
