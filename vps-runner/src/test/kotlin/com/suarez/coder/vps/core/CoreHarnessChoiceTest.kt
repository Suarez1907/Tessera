package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsJobSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class CoreHarnessChoiceTest {
    private val job = VpsJobSpec(repo = "Suarez1907/Tessera", baseBranch = "main", newBranch = "feat/x", prompt = "hi")

    private fun runsOnCore(
        spec: VpsJobSpec = job,
        byDefault: Boolean = true,
        vararg env: Pair<String, String>,
    ) = CoreHarness.isEnabled(spec, env.toMap()::get, byDefault)

    @Test
    fun theDefaultCountsOnlyWhenNobodyNamesALoop() {
        assertEquals(true, runsOnCore())
        assertEquals(false, runsOnCore(byDefault = false))

        assertEquals("the job names another loop", false, runsOnCore(job.copy(harness = "wheel")))
        assertEquals("the job names another loop", false, runsOnCore(job.copy(harness = "minimal")))
        assertEquals("the job's flag asks for another loop", false, runsOnCore(job.copy(harnessFlags = mapOf("TESSERA_MINIMAL_HARNESS" to true))))
        assertEquals("the job switches it off", false, runsOnCore(job.copy(harnessFlags = mapOf("TESSERA_CORE_HARNESS" to false))))

        assertEquals("the runner switches it off", false, runsOnCore(env = arrayOf("TESSERA_CORE_HARNESS" to "0")))
        for (loop in listOf("wheel", "minimal")) assertEquals("the runner names $loop", false, runsOnCore(env = arrayOf("TESSERA_HARNESS_MODE" to loop)))
    }

    @Test
    fun withoutTheDefaultItHasToBeAskedFor() {
        assertEquals(true, runsOnCore(job.copy(harness = "core"), byDefault = false))
        assertEquals(true, runsOnCore(job.copy(harnessFlags = mapOf("TESSERA_CORE_HARNESS" to true)), byDefault = false))
        assertEquals(true, runsOnCore(byDefault = false, env = arrayOf("TESSERA_CORE_HARNESS" to "1")))
        assertEquals(true, runsOnCore(byDefault = false, env = arrayOf("TESSERA_HARNESS_MODE" to "core")))
        assertEquals("the job's own choice counts first", false, runsOnCore(job.copy(harness = "wheel"), byDefault = false, "TESSERA_CORE_HARNESS" to "1"))
    }
}
