package com.suarez.coder.vps

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpsAutopilotHealerTest {
    private val compileLog = "e: file:///x/Foo.kt:42:10 Unresolved reference: bar"

    @Test fun healableFailureStartsBoundedDraftJob() =
        runBlocking {
            val registry = VpsJobRegistry()
            val ledger = AutopilotLedger(cooldownMs = 60_000, clock = { 0L })
            var started: VpsJobRegistry.Job? = null
            val healer = VpsAutopilotHealer(registry, ledger, jobStarter = { started = it })
            val outcome = healer.heal(repo = "o/r", log = compileLog, maxHealAttempts = 99)
            assertTrue(outcome is VpsAutopilotHealer.HealOutcome.Started)
            val s = outcome as VpsAutopilotHealer.HealOutcome.Started
            assertTrue(s.branch.startsWith("fix/autopilot-"))
            assertEquals(8, s.branch.removePrefix("fix/autopilot-").length)
            val job = started!!
            assertFalse(job.spec.allowAutoMerge)
            assertTrue(job.spec.blockMain)
            assertFalse(job.spec.readOnly)
            assertTrue(job.spec.effectiveWaitForCi())
            assertEquals(VpsJobSpec.MAX_CI_REPAIR_CYCLES, job.spec.clampedCiRepairCycles())
            assertTrue(job.events.any { it.type == "autopilot_heal" })
            assertTrue(job.spec.prompt.contains("Draft PR"))
            assertTrue(job.spec.prompt.contains("allowAutoMerge=false"))
        }

    @Test fun flakyAndUnknownNeverStartJob() =
        runBlocking {
            val registry = VpsJobRegistry()
            val ledger = AutopilotLedger(clock = { 0L })
            var started = false
            val healer = VpsAutopilotHealer(registry, ledger, jobStarter = { started = true })
            val flaky = healer.heal(repo = "o/r", log = "HTTP 503 Connection reset socket timeout")
            assertTrue(flaky is VpsAutopilotHealer.HealOutcome.NotHealable)
            val unknown = healer.heal(repo = "o/r", log = "totally opaque failure")
            assertTrue(unknown is VpsAutopilotHealer.HealOutcome.NotHealable)
            assertFalse(started)
            assertTrue(registry.jobs.isEmpty())
        }

    @Test fun pausedAndCooldownBlockBeforeJobStart() =
        runBlocking {
            val registry = VpsJobRegistry()
            var now = 0L
            val ledger = AutopilotLedger(cooldownMs = 60_000, clock = { now })
            val healer = VpsAutopilotHealer(registry, ledger, jobStarter = {})
            ledger.pause("hold")
            assertTrue(healer.heal(repo = "o/r", log = compileLog) is VpsAutopilotHealer.HealOutcome.Paused)
            ledger.resume()
            assertTrue(healer.heal(repo = "o/r", log = compileLog) is VpsAutopilotHealer.HealOutcome.Started)
            now = 1_000L
            assertTrue(healer.heal(repo = "o/r", log = compileLog) is VpsAutopilotHealer.HealOutcome.Cooldown)
            assertEquals(1, registry.jobs.size)
        }

    @Test fun blankRepoInvalid() =
        runBlocking {
            val healer = VpsAutopilotHealer(VpsJobRegistry(), AutopilotLedger(clock = { 0L }))
            assertTrue(healer.heal(repo = " ", log = compileLog) is VpsAutopilotHealer.HealOutcome.Invalid)
        }

    @Test fun jobStarterHatasi_ledgeri_uretilen_jobId_ile_kapatir() =
        runBlocking {
            val registry = VpsJobRegistry()
            val ledger = AutopilotLedger(clock = { 0L })
            val healer =
                VpsAutopilotHealer(registry, ledger, jobStarter = { throw IllegalStateException("starter patladı") })
            // jobId parametresi verilmez: heal kendi effectiveJobId'sini üretir.
            val outcome = healer.heal(repo = "o/r", log = compileLog)
            assertTrue(outcome is VpsAutopilotHealer.HealOutcome.Failed)
            val failed = outcome as VpsAutopilotHealer.HealOutcome.Failed
            // Hata yolunda ledger admission'ı ÜRETİLEN kimlikle kapatılmalı; aksi halde
            // giriş "active" kalır ve cooldown/quota fiilen delinir.
            assertEquals(0, ledger.activeCount("o/r"))
            val row = ledger.snapshot().getJSONArray("entries").getJSONObject(0)
            assertEquals(failed.jobId, row.getString("jobId"))
            assertEquals("error", row.getString("status"))
            assertEquals("error", registry.jobs.getValue(failed.jobId).status)
            assertTrue(registry.jobs.getValue(failed.jobId).terminal)
        }
}
