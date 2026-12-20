package com.suarez.coder.vps

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VpsLocalToolsProcessCancelTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun interrupting_a_long_running_command_kills_it_without_waiting_for_the_timeout() {
        assumeTrue("needs a POSIX sleep", File("/bin/sleep").exists() || File("/usr/bin/sleep").exists())
        val runner = VpsLocalTools.createCommandRunner(timeoutMs = 300_000L)
        var error: Throwable? = null
        var finishedNormally = false
        val started = System.nanoTime()
        val worker =
            Thread {
                try {
                    runner.run(listOf("sleep", "120"), tmp.root)
                    finishedNormally = true
                } catch (t: Throwable) {
                    error = t
                }
            }
        worker.start()
        Thread.sleep(300)
        // A cancelled job interrupts its worker thread. The wait must stop right away, not run to the 300s timeout.
        worker.interrupt()
        worker.join(15_000)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L

        assertFalse("worker still blocked after interrupt", worker.isAlive)
        assertFalse("command should not complete normally", finishedNormally)
        assertTrue("expected InterruptedException, got $error", error is InterruptedException)
        assertTrue("took ${elapsedMs}ms to honor the cancel", elapsedMs < 10_000L)
    }

    @Test
    fun command_completing_normally_is_unaffected() {
        val runner = VpsLocalTools.createCommandRunner(timeoutMs = 30_000L)
        val result = runner.run(listOf("sh", "-c", "echo hello"), tmp.root)
        assertTrue(result.output.contains("hello"))
        assertTrue(result.exitCode == 0)
    }
}
