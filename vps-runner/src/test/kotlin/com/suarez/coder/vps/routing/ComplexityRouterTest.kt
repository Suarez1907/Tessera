package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ComplexityRouterTest {
    private val worker =
        VpsModelBinding(
            role = "worker",
            provider = "azure",
            model = "worker-model",
            baseUrl = "https://worker.example/v1",
            apiKey = "sk-worker",
        )
    private val economy =
        VpsModelBinding(
            role = "economy",
            provider = "amd_tokenlab",
            model = "economy-model",
            baseUrl = "https://api.tokenlab.amd.com/v1",
            apiKey = "sk-economy",
        )
    private val planner =
        VpsModelBinding(
            role = "planner",
            provider = "azure",
            model = "planner-model",
            baseUrl = "https://planner.example/v1",
            apiKey = "sk-planner",
        )
    private val escalation =
        VpsModelBinding(
            role = "escalation",
            provider = "azure",
            model = "strong-model",
            baseUrl = "https://strong.example/v1",
            apiKey = "sk-strong",
        )

    private val trivialSignals = ComplexitySignals(taskPrompt = "Rename the Greeting constant to HELLO")
    private val standardSignals = ComplexitySignals(taskPrompt = "Add a settings screen that lists saved profiles")

    // ---- classification

    @Test
    fun mechanicalPromptWithSmallScopeIsTrivial() {
        val c = ComplexityClassifier.classify(trivialSignals.copy(changedFileCount = 1))
        assertEquals(TaskComplexity.TRIVIAL_MECHANICAL, c.tier)
        assertTrue(c.reasons.contains("keyword=rename"))
    }

    @Test
    fun keywordMatchIsCaseInsensitive() {
        assertEquals(TaskComplexity.TRIVIAL_MECHANICAL, ComplexityClassifier.classify(ComplexitySignals("RENAME the field")).tier)
    }

    @Test
    fun promptWithoutSignalsIsStandard() {
        val c = ComplexityClassifier.classify(standardSignals)
        assertEquals(TaskComplexity.STANDARD_FEATURE, c.tier)
        assertEquals(listOf("default"), c.reasons)
    }

    @Test
    fun designAndDebuggingKeywordsAreComplex() {
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, ComplexityClassifier.classify(ComplexitySignals("Migrate the sync schema")).tier)
        assertEquals(
            TaskComplexity.COMPLEX_ARCHITECTURAL,
            ComplexityClassifier.classify(ComplexitySignals("Find the root cause of the crash")).tier,
        )
        assertEquals(
            TaskComplexity.COMPLEX_ARCHITECTURAL,
            ComplexityClassifier.classify(ComplexitySignals("Fix a race condition in the queue")).tier,
        )
    }

    @Test
    fun complexSignalOutranksMechanicalKeyword() {
        val c = ComplexityClassifier.classify(ComplexitySignals("Rename the helper and refactor the security layer"))
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, c.tier)
        assertTrue(c.reasons.contains("keyword=refactor"))
        assertTrue(c.reasons.contains("keyword=security"))
    }

    @Test
    fun repeatedFailuresMakeTheStepComplex() {
        val c = ComplexityClassifier.classify(trivialSignals.copy(changedFileCount = 1, failureStreak = 2))
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, c.tier)
        assertEquals(listOf("failure_streak=2"), c.reasons)
    }

    @Test
    fun firstFailureDemotesAMechanicalStepToStandard() {
        val c = ComplexityClassifier.classify(trivialSignals.copy(changedFileCount = 1, failureStreak = 1))
        assertEquals(TaskComplexity.STANDARD_FEATURE, c.tier)
    }

    @Test
    fun verifierBackpressureMakesTheStepComplex() {
        val c = ComplexityClassifier.classify(trivialSignals.copy(verifierBackpressure = true))
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, c.tier)
        assertTrue(c.reasons.contains("verifier_backpressure"))
    }

    @Test
    fun wideDiffMakesTheStepComplexEvenForMechanicalPrompt() {
        assertEquals(
            TaskComplexity.COMPLEX_ARCHITECTURAL,
            ComplexityClassifier.classify(trivialSignals.copy(changedFileCount = ComplexityClassifier.COMPLEX_MIN_CHANGED_FILES)).tier,
        )
    }

    @Test
    fun mechanicalPromptTouchingMoreFilesIsStandard() {
        val c = ComplexityClassifier.classify(trivialSignals.copy(changedFileCount = ComplexityClassifier.TRIVIAL_MAX_CHANGED_FILES + 1))
        assertEquals(TaskComplexity.STANDARD_FEATURE, c.tier)
    }

    @Test
    fun overlongPromptIsNotTrivialEvenWithMechanicalKeyword() {
        val long = "rename " + "x".repeat(ComplexityClassifier.TRIVIAL_MAX_PROMPT_CHARS)
        assertEquals(TaskComplexity.STANDARD_FEATURE, ComplexityClassifier.classify(ComplexitySignals(long)).tier)
    }

    @Test
    fun classificationIsDeterministic() {
        val signals = ComplexitySignals("Fix typo and reformat the imports", changedFileCount = 1)
        assertEquals(ComplexityClassifier.classify(signals), ComplexityClassifier.classify(signals))
    }

    @Test
    fun tierNamesParseLeniently() {
        assertEquals(TaskComplexity.TRIVIAL_MECHANICAL, TaskComplexity.parse(" trivial_mechanical "))
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, TaskComplexity.parse("COMPLEX_ARCHITECTURAL"))
        assertNull(TaskComplexity.parse("bogus"))
        assertNull(TaskComplexity.parse(""))
        assertNull(TaskComplexity.parse(null))
    }

    // ---- routing

    @Test
    fun routingIsOffByDefault() {
        val d = ComplexityRouter.decide(enabled = false, worker = worker, economy = economy, signals = trivialSignals)
        assertFalse(d.routed)
        assertEquals("disabled", d.skipReason)
        assertSame(worker, d.selected)
    }

    @Test
    fun trivialStepUsesTheEconomyBindingUnderTheWorkerRole() {
        val d = ComplexityRouter.decide(enabled = true, worker = worker, economy = economy, signals = trivialSignals)
        assertTrue(d.routed)
        assertNull(d.skipReason)
        assertEquals("economy-model", d.selected.model)
        assertEquals("https://api.tokenlab.amd.com/v1", d.selected.baseUrl)
        assertEquals("worker", d.selected.role)
    }

    @Test
    fun explicitlyLockedWorkerIsNeverReplaced() {
        val locked = worker.copy(locked = true)
        val d = ComplexityRouter.decide(enabled = true, worker = locked, economy = economy, signals = trivialSignals)
        assertFalse(d.routed)
        assertEquals("pinned_worker", d.skipReason)
        assertSame(locked, d.selected)
    }

    @Test
    fun standardAndComplexStepsKeepTheWorker() {
        val standard = ComplexityRouter.decide(enabled = true, worker = worker, economy = economy, signals = standardSignals)
        assertEquals("not_trivial", standard.skipReason)
        assertEquals("worker-model", standard.selected.model)

        val complex =
            ComplexityRouter.decide(
                enabled = true,
                worker = worker,
                economy = economy,
                signals = trivialSignals.copy(failureStreak = 2),
            )
        assertFalse(complex.routed)
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, complex.tier)
        assertEquals("worker-model", complex.selected.model)
    }

    @Test
    fun escalatedWorkerStaysOnTheEscalationTier() {
        val d = ComplexityRouter.decide(enabled = true, worker = escalation, economy = economy, signals = trivialSignals, escalated = true)
        assertFalse(d.routed)
        assertEquals("escalated", d.skipReason)
        assertEquals("strong-model", d.selected.model)
    }

    @Test
    fun freeTierJobsAreLeftToTheFreeTierPool() {
        val d = ComplexityRouter.decide(enabled = true, worker = worker, economy = economy, signals = trivialSignals, freeTierActive = true)
        assertEquals("free_tier", d.skipReason)
        assertFalse(d.routed)
    }

    @Test
    fun missingOrKeylessEconomyBindingFallsBackToWorker() {
        assertEquals("no_economy_binding", ComplexityRouter.decide(true, worker, null, trivialSignals).skipReason)
        val keyless = economy.copy(apiKey = "")
        assertEquals("no_economy_binding", ComplexityRouter.decide(true, worker, keyless, trivialSignals).skipReason)
        val noModel = economy.copy(model = " ")
        assertEquals("no_economy_binding", ComplexityRouter.decide(true, worker, noModel, trivialSignals).skipReason)
    }

    @Test
    fun economyBindingThatIsTheWorkerIsNotARoute() {
        val same = worker.copy(role = "economy", baseUrl = worker.baseUrl + "/")
        val d = ComplexityRouter.decide(true, worker, same, trivialSignals)
        assertFalse(d.routed)
        assertEquals("economy_is_worker", d.skipReason)
    }

    @Test
    fun highReasoningBindingsAreNeverSelected() {
        // Even when a planner or escalation binding is present, a routed trivial step only ever calls the economy binding.
        val d = ComplexityRouter.decide(true, worker, economy, trivialSignals)
        assertTrue(d.selected.model != planner.model && d.selected.model != escalation.model)
    }

    @Test
    fun tierOverrideForcesTheTierAndKeepsClassifierReasons() {
        val forcedComplex =
            ComplexityRouter.decide(
                true,
                worker,
                economy,
                trivialSignals,
                tierOverride = TaskComplexity.COMPLEX_ARCHITECTURAL,
            )
        assertFalse(forcedComplex.routed)
        assertEquals(TaskComplexity.COMPLEX_ARCHITECTURAL, forcedComplex.tier)
        assertEquals("override=COMPLEX_ARCHITECTURAL", forcedComplex.reasons.first())

        val forcedTrivial =
            ComplexityRouter.decide(
                true,
                worker,
                economy,
                standardSignals,
                tierOverride = TaskComplexity.TRIVIAL_MECHANICAL,
            )
        assertTrue(forcedTrivial.routed)
        assertEquals("override=TRIVIAL_MECHANICAL", forcedTrivial.reasons.first())
    }

    @Test
    fun overrideCannotBypassLockedWorkerOrDisabledSwitch() {
        val locked =
            ComplexityRouter.decide(
                true,
                worker.copy(locked = true),
                economy,
                standardSignals,
                tierOverride = TaskComplexity.TRIVIAL_MECHANICAL,
            )
        assertEquals("pinned_worker", locked.skipReason)
        val off = ComplexityRouter.decide(false, worker, economy, trivialSignals, tierOverride = TaskComplexity.TRIVIAL_MECHANICAL)
        assertEquals("disabled", off.skipReason)
    }

    // ---- telemetry

    @Test
    fun routedDecisionEmitsTelemetryWithBothModels() {
        val d = ComplexityRouter.decide(true, worker, economy, trivialSignals.copy(changedFileCount = 1))
        val json = d.toTelemetryJson(turn = 3, escalated = false)
        assertEquals(3, json.getInt("turn"))
        assertEquals("TRIVIAL_MECHANICAL", json.getString("tier"))
        assertTrue(json.getBoolean("routed"))
        assertTrue(json.isNull("skipReason"))
        assertFalse(json.getBoolean("escalated"))
        assertEquals("worker-model", json.getString("workerModel"))
        assertEquals("economy-model", json.getString("selectedModel"))
        assertEquals("amd_tokenlab", json.getString("selectedProvider"))
        assertEquals(listOf("keyword=rename", "changed_files=1"), json.getJSONArray("reasons").toList())
        assertTrue(json.getString("message").contains("economy-model"))
    }

    @Test
    fun skippedDecisionEmitsSkipReasonAndEscalationFlag() {
        val d = ComplexityRouter.decide(true, worker, economy, standardSignals)
        val json = d.toTelemetryJson(turn = 1, escalated = true)
        assertFalse(json.getBoolean("routed"))
        assertEquals("not_trivial", json.getString("skipReason"))
        assertTrue(json.getBoolean("escalated"))
        assertEquals("worker-model", json.getString("selectedModel"))
    }
}
