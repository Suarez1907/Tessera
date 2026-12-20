package com.suarez.coder.vps

import com.suarez.coder.vps.codegraph.CodeGraphCli
import com.suarez.coder.vps.tools.DifftasticTool
import com.suarez.coder.vps.tools.MarkItDownTool
import com.suarez.coder.vps.tools.OptInWorkerTools
import com.suarez.coder.vps.tools.OsvScannerTool
import com.suarez.coder.vps.tools.PromptCompressorTool
import com.suarez.coder.vps.tools.RepomixContextTool
import com.suarez.coder.vps.tools.StructuredJsonQueryTool
import com.suarez.coder.vps.tools.TokeiStatsTool
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsWheelOptInToolSchemaTest {
    private val allFlags =
        setOf(
            RepomixContextTool.FLAG,
            MarkItDownTool.FLAG,
            DifftasticTool.FLAG,
            OsvScannerTool.FLAG,
            PromptCompressorTool.FLAG,
            TokeiStatsTool.FLAG,
            StructuredJsonQueryTool.FLAG,
        )
    // An invalid explicit codegraph path keeps the codegraph tools out, whether or not codegraph is installed here.
    private val noCodeGraph = "/nonexistent/codegraph"
    private val allOn: (String) -> String? = {
        when (it) {
            in allFlags -> "1"
            CodeGraphCli.ENV_BIN -> noCodeGraph
            else -> null
        }
    }
    private val allOff: (String) -> String? = { if (it == CodeGraphCli.ENV_BIN) noCodeGraph else null }
    private val allZero: (String) -> String? = { if (it == CodeGraphCli.ENV_BIN) noCodeGraph else "0" }

    private fun names(arr: JSONArray): List<String> =
        (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("function").getString("name") }

    @Test
    fun `flags off leave the worker tool schema unchanged`() {
        val off = names(VpsWheelJobRunner.workerToolDefinitions(readOnly = false, envProvider = allOff))
        assertFalse(off.any { it in OptInWorkerTools.TOOL_NAMES })
        assertEquals(off, names(VpsWheelJobRunner.workerToolDefinitions(readOnly = false, envProvider = allZero)))
    }

    @Test
    fun `flags on add exactly the opt-in tools and keep the schema sorted`() {
        val off = names(VpsWheelJobRunner.workerToolDefinitions(readOnly = false, envProvider = allOff))
        val on = names(VpsWheelJobRunner.workerToolDefinitions(readOnly = false, envProvider = allOn))

        assertEquals(off.toSet() + OptInWorkerTools.TOOL_NAMES, on.toSet())
        assertEquals(off.size + OptInWorkerTools.TOOL_NAMES.size, on.size)
        assertEquals(on.sorted(), on)
    }

    @Test
    fun `read-only jobs never receive the opt-in tools`() {
        val readOnlyOn = names(VpsWheelJobRunner.workerToolDefinitions(readOnly = true, envProvider = allOn))
        assertTrue(readOnlyOn.none { it in OptInWorkerTools.TOOL_NAMES })
    }
}
