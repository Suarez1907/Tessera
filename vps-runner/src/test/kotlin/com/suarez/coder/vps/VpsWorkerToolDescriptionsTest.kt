package com.suarez.coder.vps

import org.json.JSONArray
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
        val chars = VpsWheelJobRunner.workerToolDefinitions(readOnly = false) { null }.toString().length
        // 5,299 characters before E7, 5,081 after. find_definition adds about 240; find_references adds about 330 more,
        // so the schema is 5,813 characters. The budget went from 5,500 to 5,820 for that one tool.
        assertTrue("worker tool schema is $chars chars", chars <= 5_820)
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
