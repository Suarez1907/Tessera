package com.suarez.coder.wheel

import com.suarez.coder.orchestrator.OrchestratorMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Saf JVM sözleşme smoke testleri: 3 Vites, L1 defter kilitleri ve FailureChord (Android SDK yok). */
class WheelCoreContractTest {

    @Test
    fun gearSelectionAndStepDownStayDeterministic() {
        val c = WheelGearAndThinkingController()
        assertEquals(
            WheelGear.GEAR_3_ARCHITECT,
            c.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 8)),
        )
        assertEquals(WheelGear.GEAR_2_BALANCED, c.stepDownGear("smoke"))
        assertEquals(WheelGear.GEAR_1_FAST, c.stepDownGear())
        assertEquals(WheelGear.GEAR_1_FAST, c.stepDownGear())
        assertEquals(
            WheelGear.GEAR_2_BALANCED,
            c.selectGear(WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 4)),
        )
        assertEquals(
            WheelGear.GEAR_3_ARCHITECT,
            c.selectGear(
                WheelGearAndThinkingController.GearSelectionInput(
                    estimatedFileCount = 4,
                    orchestratorMode = OrchestratorMode.CONTRACT_DAG,
                ),
            ),
        )
    }

    @Test
    fun carbonXhighIsClampedToHighAndTemperatureForbidden() {
        val c = WheelGearAndThinkingController()
        val d = c.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(modelId = "gemini-4-carbon", repeatedErrorCount = 2),
        )
        assertEquals("high", d.wireValue)
        assertTrue(d.clampedForCarbon)
        assertFalse(d.allowTemperature)
    }

    @Test
    fun l1LedgerFileLocksAreAtomicAndConflictAware() {
        val ledger = NpuVirtualMemoryMmu.WheelStateLedger()
        assertTrue(ledger.tryAcquireFileLocks("w1", listOf("a.kt", "b.kt")).acquired)
        val conflict = ledger.tryAcquireFileLocks("w2", listOf("b.kt"))
        assertFalse(conflict.acquired)
        assertEquals(listOf("b.kt"), conflict.conflictingFiles)
        assertEquals("w1", conflict.holderByFile["b.kt"])
        assertEquals(1, ledger.lockConflictCount)
        ledger.releaseFileLocks("w1")
        assertTrue(ledger.tryAcquireFileLocks("w2", listOf("b.kt")).acquired)
        assertEquals("app/src/A.kt", NpuVirtualMemoryMmu.normalizeLedgerPath("./app/src/A.kt"))
        assertEquals(listOf("com.X > t1"), NpuVirtualMemoryMmu.parseFailedTests("com.X > t1 FAILED"))
    }

    @Test
    fun architecturalDefectRoutesFailureChordDirectlyToPlanner() = runBlocking {
        val bus = SemanticWheelBus()
        val res = bus.routeVerifierFailure(
            findings = listOf("SymbolContractGuard imza ihlali"),
            affectedFiles = listOf("a/A.kt", "b/B.kt"),
            brokenContract = "fun save(score: Int)",
        )
        assertTrue(res is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord)
        val chord = res as SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord
        assertTrue(chord.bypassedRouter)
        assertEquals(WheelNode.PLANNER, chord.packet.toNode)
        assertEquals(WheelNode.VERIFIER, chord.packet.fromNode)
        assertTrue(chord.packet.rootCauseDigest.isNotBlank())
    }

    @Test
    fun gearThresholdsAreTunableAndDefaultsKeepTheShippedGears() {
        val c = WheelGearAndThinkingController()
        fun gear(files: Int, min: Int = 3, max: Int = 6) =
            c.selectGear(
                WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = files, gear2MinFiles = min, gear2MaxFiles = max),
            )
        assertEquals(WheelGear.GEAR_1_FAST, gear(2))
        assertEquals(WheelGear.GEAR_2_BALANCED, gear(3))
        assertEquals(WheelGear.GEAR_2_BALANCED, gear(6))
        assertEquals(WheelGear.GEAR_3_ARCHITECT, gear(7))
        assertEquals(WheelGear.GEAR_2_BALANCED, gear(9, max = 10))
        assertEquals(WheelGear.GEAR_1_FAST, gear(3, min = 4))
    }
}
