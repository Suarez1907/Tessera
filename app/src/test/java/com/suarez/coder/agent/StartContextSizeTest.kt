package com.suarez.coder.agent

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.data.Provider
import com.suarez.coder.data.Settings
import com.suarez.coder.tools.ToolRegistry
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Measures what the first request carries before the task: system prompt and tool schemas. Tool schemas are the
 * largest fixed cost, so lazy loading must keep the starting set much smaller than the full one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StartContextSizeTest {
    private fun settings(lazy: Boolean) = Settings(ApplicationProvider.getApplicationContext<android.app.Application>()).apply {
        defaultRepo = "o/r"; defaultBranch = "main"; customInstructions = ""; architectMode = false
        provider = Provider.OPENROUTER; openrouterModel = "x/y"; sandboxUrl = ""; lazyToolSchemas = lazy
    }

    private fun schemaChars(reg: ToolRegistry, lazy: Boolean): Int =
        (if (lazy) reg.activeSpecs(true) else reg.specs).sumOf { s ->
            JSONObject().put("name", s.name).put("description", s.description).put("parameters", s.parameters).toString().length
        }

    @Test fun startingContextIsMeasuredAndLazySchemasShrinkIt() {
        val s = settings(lazy = true)
        val system = AgentPrompts(Agent(s)).agentSystem().length
        val reg = ToolRegistry(s)
        val lazyChars = schemaChars(reg, true)
        val fullChars = schemaChars(reg, false)
        println("START_CONTEXT system=$system chars, tools lazy=$lazyChars full=$fullChars chars, " +
            "≈ tokens lazy=${(system + lazyChars) / 4} full=${(system + fullChars) / 4}")
        assertTrue("lazy $lazyChars vs full $fullChars", lazyChars < fullChars * 0.6)
        // Regression guard: the fixed start stays well under 5k tokens (measured ≈3.4k; Claude Code starts ≈16.6k).
        assertTrue("start ≈${(system + lazyChars) / 4} tokens", (system + lazyChars) / 4 < 5_000)
    }
}
