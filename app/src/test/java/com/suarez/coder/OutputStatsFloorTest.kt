package com.suarez.coder

import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.agent.Agent
import com.suarez.coder.cost.OutputStats
import com.suarez.coder.data.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OutputStatsFloorTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun codingRolesNeverDropBelow8192Or12288WithThinking() {
        val file = File(tmp.root, "outstats.json")
        val stats = OutputStats(file)
        repeat(OutputStats.MIN_SAMPLES + 5) {
            stats.add("agent", 400L)
            stats.add("editor", 350L)
        }

        // Direct OutputStats default floor for coding roles is 8192.
        assertEquals(OutputStats.CODING_FLOOR, stats.cap("agent", 32_768))
        assertEquals(OutputStats.CODING_FLOOR, stats.cap("editor", 32_768))

        // Thinking enabled floor is 12288.
        assertEquals(
            OutputStats.CODING_THINKING_FLOOR,
            stats.cap("agent", 32_768, OutputStats.floorFor("agent", thinkingEnabled = true)),
        )
        assertEquals(
            OutputStats.CODING_THINKING_FLOOR,
            stats.cap("editor", 32_768, OutputStats.floorFor("editor", thinkingEnabled = true)),
        )
    }

    @Test
    fun agentLearnedMaxOutRespectsFloorsAndDoublesOnTruncation() {
        val dir = tmp.newFolder("agent-files")
        val stats = OutputStats(File(dir, "outstats.json"))
        repeat(OutputStats.MIN_SAMPLES + 5) {
            stats.add("agent", 500L)
            stats.add("editor", 500L)
        }

        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val settings = Settings(ctx).apply { adaptiveBudget = true }
        val agent = Agent(settings, filesDir = dir)

        // Without thinking -> 8192 floor.
        assertEquals(8_192, agent.learnedMaxOut("agent", 32_768, thinking = "minimal"))
        assertEquals(8_192, agent.learnedMaxOut("editor", 32_768, thinking = null))

        // With thinking -> 12288 floor.
        assertEquals(12_288, agent.learnedMaxOut("agent", 32_768, thinking = "high"))
        assertEquals(12_288, agent.learnedMaxOut("editor", 32_768, thinking = "medium"))

        // After truncation, in-session floor doubles immediately (8192 -> 16384 or configured).
        val retryCap = agent.noteTruncatedOutput("editor", currentCap = 8_192, configured = 16_384, modelId = "anthropic/claude-sonnet-4.6")
        assertEquals(16_384, retryCap)

        // Subsequent call in the same session uses the elevated floor.
        val nextCap = agent.learnedMaxOut("editor", 32_768, thinking = "minimal")
        assertNotNull(nextCap)
        assertTrue("Expected in-session floor >= 16384, got $nextCap", nextCap!! >= 16_384)
    }

    @Test
    fun truncatedRetryCapRespectsModelCeilingAndDefault65536() {
        // Default ceiling when modelMaxOutput is null is 65536.
        assertEquals(65_536, OutputStats.truncatedRetryCap(currentCap = 40_000, configured = 32_768, modelMaxOutput = null))
        // Model-specific ceiling (e.g., 32768) is respected.
        assertEquals(32_768, OutputStats.truncatedRetryCap(currentCap = 24_000, configured = 32_768, modelMaxOutput = 32_768))
        // Normal doubling below ceiling.
        assertEquals(16_384, OutputStats.truncatedRetryCap(currentCap = 8_192, configured = 8_192, modelMaxOutput = 64_000))
    }
}
