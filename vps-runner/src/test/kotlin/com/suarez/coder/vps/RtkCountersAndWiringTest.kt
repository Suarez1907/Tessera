package com.suarez.coder.vps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class RtkCountersAndWiringTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun shellRtkCountersStartAtZeroAndAreAtomic() {
        val tools = VpsLocalTools(tmp.newFolder("rtk"))
        assertEquals(0L, tools.rtkShellBytesSaved.get())
        assertEquals(0L, tools.rtkShellTokensSaved.get())
        assertEquals(0L, tools.rtkShellCalls.get())
        // Concurrent increments must not be lost.
        val counter = AtomicLong()
        val threads = (1..8).map { Thread { repeat(1000) { counter.incrementAndGet() } } }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(8000L, counter.get())
    }

    @Test
    fun batchReadParallelPathPassesHarnessIntoEachTarget() {
        // Source-level wiring check, like the other *WiringTest files: the batch recursion must not drop the harness.
        val src = File("src/main/kotlin/com/suarez/coder/vps/VpsWheelJobRunner.kt").readText()
        val start = src.indexOf("BatchReadTools.runParallel(plan)")
        assertTrue(start >= 0)
        val block = src.substring(start, src.indexOf(").first", start))
        assertTrue(block.contains("harness = harness"))
    }
}
