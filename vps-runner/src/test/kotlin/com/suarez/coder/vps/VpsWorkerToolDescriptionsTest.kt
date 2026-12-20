package com.suarez.coder.vps

import com.suarez.coder.vps.codegraph.CodeGraphCli
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** E7: worker tool descriptions stay short while keeping the cwd, patch_file, run_shell and rg_search guidance. */
class VpsWorkerToolDescriptionsTest {
    private val tools: Map<String, String> =
        VpsWheelJobRunner
            .workerToolDefinitions(readOnly = false) { null }
            .let { arr: JSONArray ->
                (0 until arr.length()).associate { i ->
                    val fn = arr.getJSONObject(i).getJSONObject("function")
                    fn.getString("name") to fn.getString("description")
                }
            }

    @Test
    fun schemaStaysUnderTheTokenBudget() {
        // An invalid explicit binary path resolves to no codegraph, so this measures the schema without it.
        val noCodeGraph: (String) -> String? = { if (it == CodeGraphCli.ENV_BIN) "/nonexistent/codegraph" else null }
        val chars = VpsWheelJobRunner.workerToolDefinitions(readOnly = false, envProvider = noCodeGraph).toString().length
        // 5,299 characters before E7, 5,081 after. find_definition adds about 240 and find_references about 330, so the
        // schema is 5,813 characters without CodeGraph. The three codegraph_* tools are listed only when the codegraph
        // binary is installed and add about 775 more.
        assertTrue("worker tool schema is $chars chars", chars <= 6_100) // A4 adds the finish tool (~240 chars)
    }

    @Test
    fun codeGraphToolsAreListedOnlyWithTheBinary() {
        assertEquals(emptyList<Any>(), VpsWheelJobRunner.codeGraphSchemas({ null }, onPath = { false }))
        val names =
            VpsWheelJobRunner.codeGraphSchemas({ null }, onPath = { it == "codegraph" })
                .map { it.getJSONObject("function").getString("name") }
        assertEquals(listOf("codegraph_explore", "codegraph_callers", "codegraph_impact"), names)
    }

    @Test
    fun cwdGuidanceIsKeptForPathTools() {
        assertTrue(tools.getValue("read_file"), tools.getValue("read_file").contains("worktree köküne göreli"))
        assertTrue(tools.getValue("patch_file"), tools.getValue("patch_file").contains("worktree köküne göreli"))
        assertTrue(tools.getValue("run_shell"), tools.getValue("run_shell").contains("cd gerekmez"))
    }

    @Test
    fun patchFileKeepsUniqueMatchRule() {
        assertTrue(tools.getValue("patch_file"), tools.getValue("patch_file").contains("tam 1 kez"))
    }

    @Test
    fun runShellKeepsForbiddenCommandList() {
        val desc = tools.getValue("run_shell")
        assertTrue(desc, desc.contains("rm -rf /"))
        assertTrue(desc, desc.contains("sudo"))
        assertTrue(desc, desc.contains("main/master push"))
    }

    @Test
    fun rgSearchKeepsOutputFormatAndHitCap() {
        val desc = tools.getValue("rg_search")
        assertTrue(desc, desc.contains("dosya:satır"))
        assertTrue(desc, desc.contains("200"))
    }
}
