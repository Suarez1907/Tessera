package com.suarez.coder.bot

/**
 * Birleşik yürütme planı: [RoutingDecision] → sıralı/DAG adımlar + Critic/Security kapıları.
 *
 * Sert garantiler:
 * - [allowAutoMerge] her zaman false; merge adımı hiçbir planda üretilmez (yalnızca merge TALEBİ + onay).
 * - [PlanStep.hardStop] = true olan adımlar kullanıcı onayı olmadan geçilemez.
 * - ReadOnly kararlarda yazma adımı üretilmez.
 */
data class PlanStep(
    val id: String,
    val title: String,
    val capability: BotCapability,
    val tool: String?,
    val dependsOn: List<String> = emptyList(),
    /** Kullanıcı onayı gerektiren geri döndürülemez adım. */
    val hardStop: Boolean = false,
)

data class ExecutionPlan(
    val steps: List<PlanStep>,
    val criticGate: Boolean,
    val securityGate: Boolean,
    val readOnly: Boolean,
) {
    /** allowAutoMerge değişmezi: plan katmanında asla true olamaz. */
    val allowAutoMerge: Boolean get() = false
}

/** [RoutingDecision] + [CapabilityDispatcher] → deterministik [ExecutionPlan] üreticisi. */
object ExecutionPlanner {
    fun planFor(decision: RoutingDecision): ExecutionPlan {
        val grant = CapabilityDispatcher.dispatch(decision)
        val cap = decision.capability
        val steps = mutableListOf<PlanStep>()

        when (val mode = decision.mode) {
            is ExecutionMode.ReadOnly -> {
                steps +=
                    PlanStep(
                        id = "s1",
                        title =
                            if (cap ==
                                BotCapability.SecurityAudit
                            ) {
                                "Güvenlik taraması (salt-okunur)"
                            } else {
                                "Salt-okunur analiz/araştırma"
                            },
                        capability = cap,
                        tool =
                            if (cap ==
                                BotCapability.SecurityAudit
                            ) {
                                CapabilityDispatcher.TOOL_SECURITY_SCAN
                            } else {
                                CapabilityDispatcher.TOOL_READ_FILE
                            },
                    )
                steps += PlanStep("s2", "Bulgu raporu üret", cap, tool = null, dependsOn = listOf("s1"))
            }

            is ExecutionMode.SinglePass -> {
                if (cap == BotCapability.PrMergeRelease) {
                    steps += PlanStep("s1", "Değişiklikleri doğrula (test + diff)", cap, CapabilityDispatcher.TOOL_RUN_GRADLE)
                    steps +=
                        PlanStep(
                            "s2",
                            "Güvenlik kapısı: sır sızıntısı taraması",
                            cap,
                            CapabilityDispatcher.TOOL_SECURITY_SCAN,
                            dependsOn = listOf("s1"),
                            hardStop = true,
                        )
                    steps +=
                        PlanStep(
                            "s3",
                            "PR aç / release hazırla (kullanıcı onayı zorunlu)",
                            cap,
                            CapabilityDispatcher.TOOL_GITHUB_PR,
                            dependsOn = listOf("s2"),
                            hardStop = true,
                        )
                    // Bilinçli: merge adımı YOK — allowAutoMerge=false.
                } else {
                    steps += PlanStep("s1", "Tek geçişli yanıt/düzenleme", cap, tool = null)
                }
            }

            is ExecutionMode.Gear -> {
                steps += PlanStep("s1", "Bağlamı topla", cap, CapabilityDispatcher.TOOL_READ_FILE)
                steps +=
                    PlanStep(
                        "s2",
                        "Uygula (vites ${mode.safeLevel})",
                        cap,
                        CapabilityDispatcher.TOOL_PATCH_FILE,
                        dependsOn = listOf("s1"),
                    )
                steps += PlanStep("s3", "Derle/test et", cap, CapabilityDispatcher.TOOL_RUN_GRADLE, dependsOn = listOf("s2"))
            }

            is ExecutionMode.ParallelSwarm -> {
                val workerIds = (1..mode.safeNodeCount).map { "w$it" }
                workerIds.forEachIndexed { idx, id ->
                    steps += PlanStep(id, "Swarm işçisi ${idx + 1}", cap, CapabilityDispatcher.TOOL_PATCH_FILE)
                }
                steps +=
                    PlanStep(
                        "join",
                        "DAG birleştirme + çakışma çözümü",
                        cap,
                        CapabilityDispatcher.TOOL_GIT_INSPECT,
                        dependsOn = workerIds,
                    )
                steps +=
                    PlanStep(
                        "verify",
                        "Birleşik doğrulama",
                        cap,
                        CapabilityDispatcher.TOOL_RUN_GRADLE,
                        dependsOn = listOf("join"),
                    )
            }

            is ExecutionMode.CriticReview -> {
                steps += PlanStep("s1", "Uygula", cap, CapabilityDispatcher.TOOL_PATCH_FILE)
                steps += PlanStep("s2", "Bağımsız Critic incelemesi", cap, tool = null, dependsOn = listOf("s1"))
                steps +=
                    PlanStep(
                        "s3",
                        "Critic bulgularını gider",
                        cap,
                        CapabilityDispatcher.TOOL_PATCH_FILE,
                        dependsOn = listOf("s2"),
                    )
            }

            is ExecutionMode.GardenerRun -> {
                steps += PlanStep("s1", "Repo taraması (Gardener)", cap, CapabilityDispatcher.TOOL_GARDENER_SCAN)
                steps += PlanStep("s2", "Bulgu öncelik sıralaması + rapor", cap, tool = null, dependsOn = listOf("s1"))
            }

            is ExecutionMode.AutopilotRun -> {
                steps += PlanStep("s1", "Görev planı çıkar", cap, tool = null)
                steps += PlanStep("s2", "Planı yürüt", cap, CapabilityDispatcher.TOOL_RUN_SHELL, dependsOn = listOf("s1"))
                steps +=
                    PlanStep(
                        "s3",
                        "Doğrula (test + güvenlik)",
                        cap,
                        CapabilityDispatcher.TOOL_RUN_GRADLE,
                        dependsOn = listOf("s2"),
                    )
                steps +=
                    PlanStep(
                        "s4",
                        "Push/PR öncesi kullanıcı onayı",
                        cap,
                        CapabilityDispatcher.TOOL_GITHUB_PR,
                        dependsOn = listOf("s3"),
                        hardStop = true,
                    )
            }
        }

        // Salt-okunur kararlarda yazma adımı sızmasın (savunma katmanı).
        val safeSteps =
            if (decision.readOnly || grant.readOnly) {
                steps.filter { step ->
                    step.tool == null || step.tool in CapabilityDispatcher.filterReadOnly(setOf(step.tool))
                }
            } else {
                steps
            }

        return ExecutionPlan(
            steps = safeSteps,
            criticGate = decision.criticRequired,
            securityGate = decision.securityGate,
            readOnly = decision.readOnly,
        )
    }
}
