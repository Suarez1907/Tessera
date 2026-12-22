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
        val refused = listOf("Failed to connect to 127.0.0.1 port 9 after 0 ms", "Failed to connect to github.com port 443 via 127.0.0.1 after 0 ms")
        for (line in refused) assertEquals("$line\n${VpsLocalTools.NO_NETWORK_NOTE}", tools.runRawShell("printf '$line'").output)
        val open = tools.runRawShell("printf \"\$no_proxy\"").output.split(',')
        assertTrue("a project can still get its packages: $open", open.containsAll(listOf("registry.npmjs.org", "pypi.org", "crates.io")))
        assertTrue("$open", open.none { "git" in it || "golang" in it })
        assertEquals("other output stays as it is", "Connection refused: localhost:8080", tools.runRawShell("printf 'Connection refused: localhost:8080'").output)
    }
}
