package com.suarez.coder.swarm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParallelSwarmDagPlanTest {
    private fun subtask(
        id: String,
        paths: List<String>,
        dependsOn: List<String> = emptyList(),
    ) = SwarmSubtask(
        id = id,
        title = "Görev $id",
        ownedPaths = paths,
        moduleScope = "core",
        instructions = "Yap: $id",
        verifyCommand = "./gradlew :core:test",
        dependsOn = dependsOn,
    )

    private fun plan(vararg subtasks: SwarmSubtask) =
        SwarmDagPlan(
            sharedInterfaceContract = "Ortak sözleşme",
            subtasks = subtasks.toList(),
            integrationVerifyCommand = "./gradlew testDebugUnitTest",
        )

    @Test
    fun validDisjointPlanPassesWithTopologicalOrder() {
        val result =
            plan(
                subtask("b", listOf("vps-runner/src/main/kotlin/B.kt"), dependsOn = listOf("a")),
                subtask("a", listOf("core/src/main/java/A.kt")),
            ).validate()
        assertTrue(result.ok)
        assertFalse(result.fallbackToSingleBranch)
        assertEquals(listOf("a", "b"), result.topologicalOrderIds)
        assertEquals(listOf("a", "b"), result.normalizedSubtasks.map { it.id }.sorted())
    }

    @Test
    fun singleSubtaskFallsBackToSingleBranch() {
        val result = plan(subtask("only", listOf("core/A.kt"))).validate()
        assertFalse(result.ok)
        assertTrue(result.fallbackToSingleBranch)
        assertTrue(result.fallbackReason!!.contains("fallback", ignoreCase = true))
    }

    @Test
    fun emptyPlanFallsBackToSingleBranch() {
        val result = plan().validate()
        assertTrue(result.fallbackToSingleBranch)
    }

    @Test
    fun overlappingFileOwnershipRejected() {
        val result =
            plan(
                subtask("a", listOf("core/src/A.kt")),
                subtask("b", listOf("./core/src/A.kt")),
            ).validate()
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("çakış") })
    }

    @Test
    fun parentChildDirectoryOverlapRejected() {
        val result =
            plan(
                subtask("a", listOf("core/")),
                subtask("b", listOf("core/src/main/java/A.kt")),
            ).validate()
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("çakış") })
    }

    @Test
    fun backslashAndDuplicateSlashNormalizationDetectsOverlap() {
        val result =
            plan(
                subtask("a", listOf("core\\src\\A.kt")),
                subtask("b", listOf("core//src/A.kt")),
            ).validate()
        assertFalse(result.ok)
    }

    @Test
    fun cycleDetectedWithRemainingIds() {
        val result =
            plan(
                subtask("a", listOf("core/A.kt"), dependsOn = listOf("b")),
                subtask("b", listOf("core/B.kt"), dependsOn = listOf("a")),
            ).validate()
        assertFalse(result.ok)
        assertTrue(result.errors.any { it.contains("döngü") && it.contains("a") && it.contains("b") })
    }

    @Test
    fun unknownAndSelfDependencyRejected() {
        val unknown =
            plan(
                subtask("a", listOf("core/A.kt"), dependsOn = listOf("ghost")),
                subtask("b", listOf("core/B.kt")),
            ).validate()
        assertFalse(unknown.ok)
        assertTrue(unknown.errors.any { it.contains("bilinmeyen") })

        val self =
            plan(
                subtask("a", listOf("core/A.kt"), dependsOn = listOf("a")),
                subtask("b", listOf("core/B.kt")),
            ).validate()
        assertFalse(self.ok)
        assertTrue(self.errors.any { it.contains("self-loop") || it.contains("kendisine") })
    }

    @Test
    fun redLinePathsRejected() {
        for (banned in listOf("app/coder.keystore", ".github/workflows/ci.yml", "docs/screenshots/a.png", "app", ".github/workflows")) {
            val result =
                plan(
                    subtask("a", listOf(banned)),
                    subtask("b", listOf("core/B.kt")),
                ).validate()
            assertFalse("red-line reddedilmeli: $banned", result.ok)
            assertTrue(result.errors.any { it.contains("kırmızı çizgi") })
        }
    }

    @Test
    fun tooManySubtasksRejectedAndMaxClamped() {
        val four =
            plan(
                subtask("a", listOf("core/A.kt")),
                subtask("b", listOf("core/B.kt")),
                subtask("c", listOf("core/C.kt")),
                subtask("d", listOf("core/D.kt")),
            ).validate(maxBranches = 99)
        assertFalse(four.ok)

        val three =
            plan(
                subtask("a", listOf("core/A.kt")),
                subtask("b", listOf("core/B.kt")),
                subtask("c", listOf("core/C.kt")),
            ).validate(maxBranches = 99)
        assertTrue(three.ok)
    }

    @Test
    fun fromJsonToleratesFencedMarkdown() {
        val raw =
            """
            Ön açıklama
            ```json
            {"sharedInterfaceContract":"sözleşme","integrationVerifyCommand":"./gradlew test",
             "subtasks":[
               {"id":"a","title":"A","ownedPaths":["core/A.kt"],"moduleScope":"core","instructions":"yap a","verifyCommand":"./gradlew :core:test"},
               {"id":"b","title":"B","ownedPaths":["core/B.kt"],"moduleScope":"core","instructions":"yap b","verifyCommand":"./gradlew :core:test","dependsOn":["a"]}
             ]}
            ```
            Son açıklama
            """.trimIndent()
        val parsed = SwarmDagPlan.fromJson(raw)
        assertEquals(2, parsed.subtasks.size)
        assertEquals(listOf("a"), parsed.subtasks[1].dependsOn)
        assertTrue(parsed.validate().ok)
    }

    @Test
    fun fromJsonThrowsOnGarbage() {
        val thrown =
            runCatching { SwarmDagPlan.fromJson("json yok") }.exceptionOrNull()
        assertTrue(thrown is IllegalArgumentException)
    }

    @Test
    fun topologicalOrderIsDeterministicAlphabeticalTiebreak() {
        val p =
            plan(
                subtask("c", listOf("core/C.kt")),
                subtask("a", listOf("core/A.kt")),
                subtask("b", listOf("core/B.kt"), dependsOn = listOf("a")),
            )
        assertEquals(listOf("a", "b", "c"), p.topologicalOrder().map { it.id })
        assertEquals(listOf("a", "b", "c"), p.topologicalOrderIds())
    }

    @Test
    fun ownedPathViolationsFlagsOutOfScopeWrites() {
        val s = subtask("a", listOf("core/src/A.kt", "core/src/B.kt"))
        assertTrue(SwarmDagPlan.ownedPathViolations(listOf("core/src/A.kt"), s).isEmpty())
        assertEquals(
            listOf("app/Main.kt"),
            SwarmDagPlan.ownedPathViolations(listOf("core/src/A.kt", "app/Main.kt"), s),
        )
    }

    @Test
    fun topologicalWavesParallelRootsThenDependent() {
        val p =
            plan(
                subtask("b", listOf("core/B.kt"), dependsOn = listOf("a")),
                subtask("a", listOf("core/A.kt")),
                subtask("c", listOf("core/C.kt")),
            )
        assertEquals(
            listOf(listOf("a", "c"), listOf("b")),
            p.topologicalWaves().map { w -> w.map { it.id } },
        )
        val validated = p.validate()
        assertTrue(validated.ok)
        assertEquals(
            listOf(listOf("a", "c"), listOf("b")),
            validated.topologicalWaves.map { w -> w.map { it.id } },
        )
    }

    @Test
    fun topologicalWavesMultiHopChain() {
        val p =
            plan(
                subtask("c", listOf("core/C.kt"), dependsOn = listOf("b")),
                subtask("b", listOf("core/B.kt"), dependsOn = listOf("a")),
                subtask("a", listOf("core/A.kt")),
            )
        assertEquals(
            listOf(listOf("a"), listOf("b"), listOf("c")),
            p.topologicalWaves().map { w -> w.map { it.id } },
        )
    }

    @Test
    fun topologicalWavesDeterministicTieBreaking() {
        val p =
            plan(
                subtask("z", listOf("core/Z.kt")),
                subtask("m", listOf("core/M.kt")),
                subtask("a", listOf("core/A.kt")),
            )
        assertEquals(listOf(listOf("a", "m", "z")), p.topologicalWaves().map { w -> w.map { it.id } })
        assertEquals(p.topologicalWaves(), p.topologicalWaves())
    }

    @Test
    fun topologicalWavesNeverThrowsOnCycleOrUnknownDep() {
        val cyclic =
            plan(
                subtask("a", listOf("core/A.kt"), dependsOn = listOf("b")),
                subtask("b", listOf("core/B.kt"), dependsOn = listOf("a")),
                subtask("c", listOf("core/C.kt")),
            )
        assertEquals(listOf(listOf("c")), cyclic.topologicalWaves().map { w -> w.map { it.id } })

        val unknown =
            plan(
                subtask("a", listOf("core/A.kt"), dependsOn = listOf("ghost")),
                subtask("b", listOf("core/B.kt")),
            )
        assertEquals(listOf(listOf("b")), unknown.topologicalWaves().map { w -> w.map { it.id } })
        assertTrue(plan().topologicalWaves().isEmpty())
    }

    @Test
    fun normalizePathHandlesVariants() {
        assertEquals("core/src/A.kt", SwarmDagPlan.normalizePath("./core\\src//A.kt"))
        assertEquals("core", SwarmDagPlan.normalizePath("core/"))
    }

    @Test
    fun pathlessSubtaskIsDroppedInsteadOfFailingTheSwarm() {
        val plan = SwarmDagPlan(
            sharedInterfaceContract = "",
            subtasks = listOf(
                SwarmSubtask("a", "Sürüm", listOf("app/build.gradle.kts"), "app", "sürümü artır", ""),
                SwarmSubtask("b", "Release workflow'u çalıştır", emptyList(), "", "workflow'u tetikle", "", listOf("a")),
                SwarmSubtask("c", "Changelog", listOf("CHANGELOG.md"), "docs", "girdi ekle", "", listOf("b")),
            ),
            integrationVerifyCommand = "",
        )
        val (clean, dropped) = plan.withoutPathlessSubtasks()
        assertEquals(listOf("b"), dropped)
        assertEquals(listOf("a", "c"), clean.subtasks.map { it.id })
        assertEquals(emptyList<String>(), clean.subtasks.single { it.id == "c" }.dependsOn)
        assertTrue(clean.validate(3).errors.none { it.contains("ownedPaths") })
    }

    @Test
    fun moduleOrderSeparatesCoreVpsRunnerAndAppWaves() {
        val p =
            plan(
                subtask("vps-ledger", listOf("vps-runner/src/main/kotlin/L.kt")),
                subtask("core-handoff", listOf("core/src/main/java/H.kt")),
                subtask("app-ui", listOf("app/src/main/java/U.kt")),
            )
        val expected = listOf(listOf("core-handoff"), listOf("vps-ledger"), listOf("app-ui"))
        assertEquals(expected, p.topologicalWaves().map { w -> w.map { it.id } })
        val validated = p.validate()
        assertTrue(validated.ok)
        assertEquals(expected, validated.topologicalWaves.map { w -> w.map { it.id } })
        assertEquals(listOf("core-handoff", "vps-ledger", "app-ui"), validated.topologicalOrderIds)
    }

    @Test
    fun sameModuleSubtasksStillShareAWave() {
        val p =
            plan(
                subtask("a", listOf("core/src/A.kt")),
                subtask("b", listOf("core/src/B.kt")),
                subtask("c", listOf("vps-runner/src/C.kt")),
            )
        assertEquals(listOf(listOf("a", "b"), listOf("c")), p.topologicalWaves().map { w -> w.map { it.id } })
    }

    @Test
    fun explicitReverseDependencyIsNotOverriddenByModuleOrder() {
        val p =
            plan(
                subtask("c", listOf("core/src/C.kt"), dependsOn = listOf("v")),
                subtask("v", listOf("vps-runner/src/V.kt")),
            )
        assertEquals(listOf(listOf("v"), listOf("c")), p.topologicalWaves().map { w -> w.map { it.id } })
    }

    @Test
    fun effectiveDependenciesMatchModuleOrderedWaves() {
        val p =
            plan(
                subtask("core-gh", listOf("core/src/GH.kt")),
                subtask("app-tools", listOf("app/src/Tools.kt")),
                subtask("ui-radar", listOf("app/src/Radar.kt")),
            )
        assertEquals(listOf(listOf("core-gh"), listOf("app-tools", "ui-radar")), p.topologicalWaves().map { w -> w.map { it.id } })
        val deps = p.effectiveDependencies()
        assertEquals(emptyList<String>(), deps["core-gh"])
        assertEquals(listOf("core-gh"), deps["app-tools"])
        assertEquals(listOf("core-gh"), deps["ui-radar"])
    }
}
