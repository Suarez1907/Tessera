package com.suarez.coder.vps

import com.suarez.coder.agent.ExecutionWatchdog
import com.suarez.coder.agent.StopException
import com.suarez.coder.agent.WatchdogStagnationException
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.GeminiClient
import com.suarez.coder.llm.Http
import com.suarez.coder.orchestrator.SecretScanner
import com.suarez.coder.proof.InvariantMiner
import com.suarez.coder.proof.ProofCarryingPatchGate
import com.suarez.coder.repair.AutoRecoveryPolicy
import com.suarez.coder.wheel.NpuVirtualMemoryMmu
import com.suarez.coder.wheel.SemanticWheelBus
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelGearAndThinkingController
import com.suarez.coder.wheel.WheelNode
import com.suarez.coder.wheel.WheelRing
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Python `persistent_runner.py` servisinin yerini alan, `:core` üzerindeki TEK kod tabanlı
 * Kotlin/JVM Wheel v2 orkestrasyon motoru.
 *
 * Görev döngüsünde doğrudan `:core` bileşenleri koşar:
 *  - [WheelGearAndThinkingController]: 3 Vites + tur bazlı thinking (Gemini 4 `carbon` clamp / temperature temizliği).
 *  - [NpuVirtualMemoryMmu] + [JvmCoreEmbeddingBackend]: L1 deterministik defter/kilitler + L2 768-dim sayfa havuzu.
 *  - [SemanticWheelBus]: çember devri, FailureChord (ardışık 2 Gradle hatasında İç Halkaya cerrahi devir),
 *    [SemanticWheelBus.WheelContextSnapshot] önek yayını.
 *  - [ExecutionWatchdog] + [AutoRecoveryPolicy]: 3 seviyeli ilerleme denetimi ve otonom kurtarma defteri.
 *  - Commit öncesi [SecretScanner] + [ProofCarryingPatchGate]; push sonrası yalnızca **Draft** PR.
 *
 * Kırmızı çizgiler: `main` asla hedeflenmez, `allowAutoMerge=false` sabittir, token'lar `finally`de silinir.
 */
class VpsWheelJobRunner(
    private val workspacesRoot: File = File("/opt/workspaces/worktrees"),
    private val gradleTask: String = "testDebugUnitTest",
    private val maxWorkerTurns: Int = MAX_WORKER_TURNS,
    private val httpClient: OkHttpClient = Http.client,
    private val githubApiBase: String = "https://api.github.com",
    private val toolsFactory: ((VpsJobSpec, File) -> VpsLocalTools)? = null,
) : VpsJobEngine {

    /** İç Halka (planner/architect/verifier) ve Dış Halka (implementer/worker/agent) çözümlemesi. */
    data class ResolvedRoles(
        val inner: VpsModelBinding,
        val outer: VpsModelBinding,
        val architect: VpsModelBinding,
    )

    private data class WorkerReply(val actions: List<JSONObject>, val done: Boolean, val summary: String)

    override suspend fun run(ctx: VpsJobContext) {
        val spec = ctx.spec
        require(!spec.baseBranch.equals("main", ignoreCase = true) && !spec.newBranch.equals("main", ignoreCase = true)) {
            "KIRMIZI ÇİZGİ: main dalına iş koşulamaz"
        }
        val roles = resolveRoles(spec)
        val backend = JvmCoreEmbeddingBackend()
        val mmu = NpuVirtualMemoryMmu(embeddingManager = backend)
        val bus = SemanticWheelBus(embeddingManager = backend, memoryMmu = mmu)
        val gearCtl = WheelGearAndThinkingController()
        val watchdog = ExecutionWatchdog()
        val recovery = AutoRecoveryPolicy()
        val workdir = File(workspacesRoot, ctx.jobId)
        val tools = toolsFactory?.invoke(spec, workdir)
            ?: VpsLocalTools(workdir, githubApiBase = githubApiBase, httpClient = httpClient)
        val history = mutableListOf<ChatMessage>()
        try {
            ctx.checkpoint()
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "worktree")
            tools.prepareWorktree(spec.repo, spec.baseBranch, spec.githubToken)
            ctx.emit(
                "worktree",
                JSONObject()
                    .put("path", workdir.absolutePath)
                    .put("baseBranch", spec.baseBranch)
                    .put("message", "Worktree hazır · ${spec.baseBranch}"),
            )

            val gear = gearCtl.selectGear(
                WheelGearAndThinkingController.GearSelectionInput(estimatedFileCount = 0, requestText = spec.prompt),
            )
            ctx.emit(
                "gear",
                JSONObject()
                    .put("gear", gear.shortLabel)
                    .put("nodes", gear.activeNodes.joinToString(",") { it.name })
                    .put("message", "${gear.shortLabel} · Hazır"),
            )
            bus.publishToHub(WheelNode.ROUTER, SemanticWheelBus.HubArtifactKind.INTENT, "Görev niyeti", spec.prompt)

            // ---- İç Halka (Strateji): plan turu + hiperçark önek yayını ----
            gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
            val snapshot = bus.broadcastContextSnapshot(STATIC_PREFIX, mmu, query = spec.prompt)
            val planDecision = gearCtl.resolveTurnEffort(
                WheelGearAndThinkingController.TurnEffortContext(
                    modelId = roles.inner.model,
                    activeRing = WheelRing.INNER_STRATEGY,
                    wheelNode = WheelNode.PLANNER,
                    isPlanOrAuditTurn = true,
                ),
                recordTelemetry = true,
            )
            val planResult = bus.executeNodeWithBypass(WheelNode.PLANNER, currentGear = gear) {
                callLlm(watchdog, roles.inner, STATIC_PREFIX + PLAN_PROTOCOL, planUser(spec, snapshot), planDecision)
            }
            if (planResult.bypassed) {
                gearCtl.stepDownGear(planResult.reason)
                ctx.emit(
                    "bypass",
                    JSONObject()
                        .put("node", "PLANNER")
                        .put("reason", planResult.reason)
                        .put("message", "PLANNER kısa devre · ${planResult.reason.take(80)}"),
                )
            }
            val plan = planResult.value ?: "Planlayıcı kısa devreyle atlandı; görev doğrudan uygulanacak:\n${spec.prompt.take(800)}"
            bus.publishToHub(WheelNode.PLANNER, SemanticWheelBus.HubArtifactKind.PLAN, "Tur planı", plan)
            ctx.emit(
                "plan",
                JSONObject()
                    .put("summary", plan.take(1_500))
                    .put("prefixSha256", snapshot.prefixSha256)
                    .put("thinking", planDecision.wireValue)
                    .put("message", "Plan hazır (${planDecision.wireValue})"),
            )
            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "plan")

            // ---- Dış Halka: işçi turları + Kör Denetçi (Gradle) ----
            var feedback = ""
            var gradleStreak = 0
            var verified = false
            var turn = 0
            var toolStep = 0
            while (turn < maxWorkerTurns && !verified) {
                turn++
                ctx.checkpoint()
                when (val verdict = watchdog.evaluate()) {
                    is ExecutionWatchdog.Verdict.HandoffToLockedArchitect -> {
                        ctx.emit(
                            "watchdog",
                            JSONObject()
                                .put("level", 2)
                                .put("reason", verdict.reason)
                                .put("message", "Watchdog Seviye 2 · Mimara devredildi"),
                        )
                        feedback += "\n" + consultArchitect(watchdog, roles, gearCtl, verdict.reason, spec)
                        watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "architect_handoff")
                    }
                    is ExecutionWatchdog.Verdict.HardStopStagnation ->
                        throw WatchdogStagnationException(verdict.rootCause3Lines, verdict.stagnantMs)
                    ExecutionWatchdog.Verdict.Healthy -> Unit
                }

                val workerSnap = bus.broadcastContextSnapshot(
                    STATIC_PREFIX, mmu, query = spec.prompt + " " + feedback.take(400), explicitRoundId = turn,
                )
                bus.consumeBroadcastSnapshot("worker-$turn")
                val effort = gearCtl.resolveTurnEffort(
                    WheelGearAndThinkingController.TurnEffortContext(
                        modelId = roles.outer.model,
                        touchedFileCount = tools.changedPaths().size,
                        isFirstCompileOrTestFailure = gradleStreak == 1,
                        isVerifierBackpressure = feedback.isNotBlank(),
                        repeatedErrorCount = gradleStreak,
                        wheelNode = WheelNode.WORKER,
                        activeRing = gearCtl.currentRing,
                    ),
                    recordTelemetry = true,
                )
                bus.sendRingHandoff(
                    SemanticWheelBus.WheelHandoffPacket(
                        fromNode = WheelNode.PLANNER, toNode = WheelNode.WORKER,
                        taskSummary = "Tur #$turn: ${spec.prompt.take(300)}",
                        changedFiles = tools.changedPaths(), gear = gearCtl.currentGear,
                    ),
                )
                val raw = callOuterWithInnerFallback(
                    watchdog, roles, gearCtl,
                    workerSnap.renderedSharedPrefix + WORKER_PROTOCOL,
                    workerUser(spec, plan, feedback, mmu),
                    effort,
                )
                history += ChatMessage.User("tur #$turn")
                history += ChatMessage.Assistant(raw, model = roles.outer.model)
                val reply = parseWorkerReply(raw)

                val outputs = ArrayList<String>()
                val touched = ArrayList<String>()
                for (action in reply.actions) {
                    ctx.checkpoint()
                    val tool = action.optString("tool")
                    val path = action.optString("path").ifBlank { action.optString("query").take(40) }
                    val out = try {
                        if (tool in WRITE_TOOLS && path.isNotBlank()) {
                            mmu.ledger.withFileLocks(WORKER_ID, listOf(path)) { executeTool(tools, action) }
                        } else {
                            executeTool(tools, action)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        "ARAÇ HATASI ($tool): ${t.message?.take(300) ?: t.javaClass.simpleName}"
                    }
                    toolStep++
                    outputs += "[$tool] $out"
                    if (tool in WRITE_TOOLS && path.isNotBlank()) touched += path
                    history += ChatMessage.ToolResult("t$turn-${outputs.size}", tool, out)
                    ctx.emit(
                        "tool",
                        JSONObject()
                            .put("step", toolStep)
                            .put("tool", tool)
                            .put("path", path)
                            .put("message", formatToolMessage(toolStep, tool, path))
                            .put("result", out.take(500)),
                    )
                }
                if (touched.isNotEmpty()) {
                    mmu.ledger.recordModifiedFiles(touched)
                    bus.publishToHub(
                        WheelNode.WORKER, SemanticWheelBus.HubArtifactKind.PATCH,
                        "Tur #$turn yamaları", outputs.joinToString("\n").take(2_400), touched,
                    )
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.FILE_CHANGED, touched.first())
                }
                mmu.evictEligibleToL2Async(history)

                if (reply.actions.isEmpty() && !reply.done) {
                    feedback = "Yanıtında geçerli araç çağrısı yok. Yalnızca JSON protokolüyle yanıtla.\n${reply.summary.take(800)}"
                    continue
                }
                if (!reply.done) {
                    feedback = outputs.joinToString("\n").take(4_000)
                    continue
                }

                // ---- Kör Denetçi: Gradle doğrulaması ----
                ctx.emit(
                    "verify",
                    JSONObject()
                        .put("task", gradleTask)
                        .put("round", turn)
                        .put("message", "Doğrulama · $gradleTask (tur $turn)"),
                )
                val gradle = tools.runGradle(gradleTask)
                mmu.ledger.recordGradleOutcome(gradle.exitCode, rawOutput = gradle.output)
                ctx.emit(
                    "gradle",
                    JSONObject()
                        .put("exitCode", gradle.exitCode)
                        .put("output", gradle.output.take(1_200))
                        .put(
                            "message",
                            if (gradle.exitCode == 0) "Gradle geçti · $gradleTask" else "Gradle başarısız (exit=${gradle.exitCode})",
                        ),
                )
                if (gradle.exitCode == 0) {
                    verified = true
                    bus.markVerifierPassed()
                    bus.publishToHub(WheelNode.VERIFIER, SemanticWheelBus.HubArtifactKind.AUDIT, "Doğrulama geçti", gradle.output.take(1_500))
                    watchdog.recordProgress(ExecutionWatchdog.ProgressKind.TEST_PASSED, gradleTask)
                    if (gradleStreak > 0) recovery.onResolved("Gradle derleme hatası", "Cerrahi onarım turları", "Derleme yeşile döndü")
                } else {
                    gradleStreak++
                    watchdog.recordFailure(gradle.output.take(200))
                    val resolution = bus.routeVerifierFailure(
                        findings = firstErrorLines(gradle.output),
                        affectedFiles = tools.changedPaths().ifEmpty { listOf(gradleTask) },
                        fullErrorOrStacktrace = gradle.output.take(4_000),
                        consecutiveLocalFailures = gradleStreak,
                        round = turn,
                        queryForIntent = spec.prompt,
                    )
                    val rec = recovery.onBlocked("Gradle derleme hatası: ${gradle.output.take(1_500)}")
                    when (resolution) {
                        is SemanticWheelBus.VerifierFailureResolution.LocalBackEdge -> {
                            ctx.emit(
                                "backpressure",
                                JSONObject()
                                    .put("round", turn)
                                    .put("streak", gradleStreak)
                                    .put("message", "Geri basınç · tur $turn (seri $gradleStreak)"),
                            )
                            feedback = resolution.capsule.renderCompact() + "\n" + rec.feedback
                        }
                        is SemanticWheelBus.VerifierFailureResolution.ArchitecturalChord -> {
                            // Ardışık 2 Gradle hatası: ROUTER atlanır, VERIFIER ⇢ PLANNER Hata Kirişi.
                            ctx.emit(
                                "failure_chord",
                                JSONObject().put("round", turn)
                                    .put("packet", resolution.packet.renderCompact().take(2_000))
                                    .put("l2PageId", resolution.packet.l2MemoryPageId ?: -1)
                                    .put("message", "FailureChord · Mimara cerrahi devir (tur $turn)"),
                            )
                            gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
                            val advice = consultArchitect(
                                watchdog, roles, gearCtl, resolution.packet.renderCompact(), spec,
                            )
                            bus.publishToHub(WheelNode.PLANNER, SemanticWheelBus.HubArtifactKind.PLAN, "FailureChord cerrahi planı", advice)
                            feedback = advice + "\n" + rec.feedback
                            gradleStreak = 0
                            watchdog.recordProgress(ExecutionWatchdog.ProgressKind.STAGE_CHANGED, "failure_chord_handoff")
                        }
                    }
                    if (rec.action == AutoRecoveryPolicy.Action.STOP_WITH_REPORT) throw StopException(rec.feedback)
                }
            }
            if (!verified) throw StopException("Maksimum işçi turu ($maxWorkerTurns) aşıldı; Gradle doğrulaması yeşile dönmedi.")

            // ---- Commit kapısı: SecretScanner + ProofCarryingPatchGate ----
            val original = tools.stagedChanges()
            val realSecrets = original.flatMap { (p, _, after) -> after?.let { SecretScanner.blocking(it, p) } ?: emptyList() }
            for ((path, _, after) in original) {
                if (after == null) continue
                val masked = SecretScanner.mask(after)
                if (masked != after) tools.writeFile(path, masked)
            }
            if (realSecrets.isNotEmpty()) {
                ctx.emit(
                    "secret_scan",
                    JSONObject().put("masked", realSecrets.size)
                        .put("message", "Sır desenleri ***REDACTED*** ile maskelendi; anahtarları iptal edip yenileyin."),
                )
            }
            val invariants = loadInvariants(File(workdir, ".coder/invariants.json"))
            val proof = ProofCarryingPatchGate.verifyChanges(tools.stagedChanges(), invariants)
            if (proof.blocked) throw StopException(proof.blockMessage())

            val prUrl = tools.commitPushAndDraftPr(
                message = "feat(vps): ${spec.prompt.lineSequence().first().take(100)}",
                newBranch = spec.newBranch,
                baseBranch = spec.baseBranch,
                repo = spec.repo,
                githubToken = spec.githubToken,
                proofSummary = proof.prSummary(),
            )
            val stats = bus.stats()
            val efforts = gearCtl.effortCounts()
            ctx.complete(
                "completed",
                JSONObject()
                    .put("summary", "İş tamamlandı: ${tools.changedPaths().size} dosya, ${gearCtl.currentGear.shortLabel}.")
                    .put("branch", spec.newBranch)
                    .put("prUrl", prUrl ?: JSONObject.NULL)
                    .put("draft", true)
                    .put("allowAutoMerge", false)
                    .put("proof", proof.prSummary())
                    .put("failureChords", stats.failureChordCount)
                    .put("backpressure", stats.backpressureCount)
                    .put("effort", "LOW:${efforts.low} MED:${efforts.medium} HIGH:${efforts.high + efforts.xHigh}")
                    .put("recovery", recovery.report().take(1_500)),
            )
        } finally {
            mmu.ledger.releaseFileLocks(WORKER_ID)
            // Tüm API/GitHub token'ları bellekten temizlenir (diske zaten hiç yazılmadı).
            spec.wipeSecrets()
        }
    }

    // ---------------------------------------------------------------- rol çözümleme

    fun resolveRoles(spec: VpsJobSpec): ResolvedRoles {
        val byRole = LinkedHashMap<String, VpsModelBinding>()
        for (b in spec.bindings) if (b.model.isNotBlank()) byRole.putIfAbsent(b.role.trim().lowercase(), b)
        fun pick(vararg names: String): VpsModelBinding? = names.firstNotNullOfOrNull { byRole[it] }
        val fallback = VpsModelBinding("default", model = spec.model, baseUrl = spec.baseUrl, apiKey = spec.apiKey)
        val inner = pick("planner", "architect", "verifier") ?: fallback
        // Dış Halka hata verirse turlar İç Halkaya düşer; kilitli (locked=true) bağlamalar asla ezilmez.
        val outer = pick("implementer", "worker", "agent") ?: inner
        val architectRaw = pick("architect") ?: inner
        val architect = if (!architectRaw.locked && spec.lockedArchitectModel.isNotBlank()) {
            architectRaw.copy(model = spec.lockedArchitectModel)
        } else {
            architectRaw
        }
        return ResolvedRoles(inner = inner, outer = outer, architect = architect)
    }

    // ---------------------------------------------------------------- LLM çağrıları

    private suspend fun callOuterWithInnerFallback(
        watchdog: ExecutionWatchdog,
        roles: ResolvedRoles,
        gearCtl: WheelGearAndThinkingController,
        system: String,
        user: String,
        effort: WheelGearAndThinkingController.TurnEffortDecision,
    ): String = try {
        callLlm(watchdog, roles.outer, system, user, effort)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
        val innerEffort = gearCtl.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = roles.inner.model,
                isArchitectRecovery = true,
                wheelNode = WheelNode.PLANNER,
            ),
            recordTelemetry = true,
        )
        callLlm(watchdog, roles.inner, system, user, innerEffort)
    }

    private suspend fun consultArchitect(
        watchdog: ExecutionWatchdog,
        roles: ResolvedRoles,
        gearCtl: WheelGearAndThinkingController,
        errorContext: String,
        spec: VpsJobSpec,
    ): String {
        gearCtl.enterInnerStrategyRing(WheelNode.PLANNER)
        val decision = gearCtl.resolveTurnEffort(
            WheelGearAndThinkingController.TurnEffortContext(
                modelId = roles.architect.model,
                isArchitectRecovery = true,
                wheelNode = WheelNode.PLANNER,
                isPlanOrAuditTurn = true,
            ),
            recordTelemetry = true,
        )
        return try {
            callLlm(
                watchdog, roles.architect,
                STATIC_PREFIX + ARCHITECT_PROTOCOL,
                "Görev: ${spec.prompt.take(1_200)}\n\nKök neden / hata kirişi:\n${errorContext.take(4_000)}\n\nCerrahi düzeltme planı ver.",
                decision,
            ).take(4_000)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            "Mimar yanıtsız (${t.message?.take(120)}); en küçük cerrahi düzeltmeyi uygula ve tekrar dene."
        }
    }

    private suspend fun callLlm(
        watchdog: ExecutionWatchdog,
        binding: VpsModelBinding,
        system: String,
        user: String,
        decision: WheelGearAndThinkingController.TurnEffortDecision,
    ): String {
        if (binding.model.isBlank() || binding.baseUrl.isBlank()) {
            throw IOException("Rol '${binding.role}' için model/baseUrl eksik")
        }
        val url = resolveChatCompletionsUrl(binding.baseUrl)
        val body = JSONObject()
            .put("model", binding.model)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)),
            )
        // Gemini 4: temperature ASLA gönderilmez; thinking_level kullanılır (:core kararı).
        if (decision.allowTemperature) body.put("temperature", 0.2)
        if (GeminiClient.isGemini4(binding.model)) {
            body.put("thinking_level", GeminiClient.normalizeGemini4ThinkingLevel(binding.model, decision.wireValue))
        } else {
            body.put("reasoning_effort", decision.wireValue)
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${binding.apiKey}")
            .header("Accept", "application/json")
            .post(body.toString().toRequestBody(Http.JSON))
        if (isAzureEndpoint(binding.baseUrl, binding.provider)) {
            reqBuilder.header("api-key", binding.apiKey)
        }
        val request = reqBuilder.build()
        val idleMs = ExecutionWatchdog.STREAM_IDLE_TIMEOUT_MS
        val res = watchdog.runWithIdleBreaker("llm:${binding.role}", idleTimeoutMs = idleMs) { _, freshSocket, _ ->
            Http.execute(request, Http.streamClient(idleMs, freshSocket, httpClient))
        }
        if (res.code !in 200..299) throw IOException("LLM HTTP ${res.code} (${binding.role}): ${res.body.take(200)}")
        val json = JSONObject(res.body)
        val content = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.opt("content")
        val text = when (content) {
            is String -> content
            is JSONArray -> (0 until content.length()).mapNotNull { content.optJSONObject(it)?.optString("text") }.joinToString("\n")
            else -> ""
        }
        if (text.isBlank()) throw IOException("LLM boş yanıt (${binding.role})")
        return text
    }

    // ---------------------------------------------------------------- yardımcılar

    private fun executeTool(tools: VpsLocalTools, a: JSONObject): String = when (a.optString("tool")) {
        "rg_search" -> tools.rgSearch(a.optString("query"), a.optString("path").ifBlank { "." })
        "read_file" -> tools.readFile(
            a.optString("path"),
            a.optInt("start_line", -1).takeIf { it > 0 },
            a.optInt("end_line", -1).takeIf { it > 0 },
        )
        "patch_file" -> tools.patchFile(
            a.optString("path"),
            a.optString("old_block").ifBlank { a.optString("oldBlock") },
            a.optString("new_block").ifBlank { a.optString("newBlock") },
        )
        "write_file" -> tools.writeFile(a.optString("path"), a.optString("content"))
        "delete_file" -> tools.deleteFile(a.optString("path"))
        "run_gradle" -> {
            val g = tools.runGradle(a.optString("task").ifBlank { gradleTask })
            "exit=${g.exitCode}\n${g.output.take(2_000)}"
        }
        else -> "Bilinmeyen araç: ${a.optString("tool")}"
    }

    private fun parseWorkerReply(raw: String): WorkerReply {
        val cleaned = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start < 0 || end <= start) return WorkerReply(emptyList(), done = false, summary = raw.take(1_200))
        val obj = runCatching { JSONObject(cleaned.substring(start, end + 1)) }.getOrNull()
            ?: return WorkerReply(emptyList(), done = false, summary = raw.take(1_200))
        val actions = obj.optJSONArray("actions")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } ?: emptyList()
        return WorkerReply(actions, obj.optBoolean("done", false), obj.optString("summary"))
    }

    private fun firstErrorLines(output: String): List<String> {
        val errors = output.lineSequence()
            .filter { it.contains("error:", true) || it.contains("FAILED") || it.trimStart().startsWith("e: ") }
            .map { it.trim() }
            .take(6)
            .toList()
        return errors.ifEmpty { output.lineSequence().filter { it.isNotBlank() }.take(3).toList() }
    }

    private fun loadInvariants(file: File): List<InvariantMiner.Invariant> {
        if (!file.isFile) return emptyList()
        return runCatching {
            val text = file.readText().trim()
            val arr = if (text.startsWith("[")) JSONArray(text) else JSONObject(text).optJSONArray("invariants") ?: JSONArray()
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { InvariantMiner.Invariant.fromJson(it) }
        }.getOrDefault(emptyList())
    }

    private fun planUser(spec: VpsJobSpec, snapshot: SemanticWheelBus.WheelContextSnapshot): String = buildString {
        appendLine(snapshot.renderedSharedPrefix.take(6_000))
        appendLine("Repo: ${spec.repo} · taban: ${spec.baseBranch} · hedef: ${spec.newBranch}")
        appendLine("Görev:")
        append(spec.prompt.take(6_000))
    }

    private fun workerUser(spec: VpsJobSpec, plan: String, feedback: String, mmu: NpuVirtualMemoryMmu): String = buildString {
        appendLine("Görev: ${spec.prompt.take(3_000)}")
        appendLine("Plan:\n${plan.take(2_500)}")
        appendLine(mmu.ledger.renderDeterministicContractSummary(includeActiveLocks = true).take(1_500))
        if (feedback.isNotBlank()) appendLine("Önceki tur geri bildirimi:\n${feedback.take(4_000)}")
    }

    companion object {
        const val MAX_WORKER_TURNS = 65
        const val GEMINI_OPENAI_CHAT_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
        private const val WORKER_ID = "vps-worker-1"
        private val WRITE_TOOLS = setOf("write_file", "patch_file", "delete_file")

        /**
         * LLM sohbet tamamlama uç noktasını çözümler.
         * Gemini OpenAI-uyumlu uç nokta (`generativelanguage.googleapis.com`) için doğrudan
         * `/v1beta/openai/chat/completions` adresini döndürür (HTTP 404 düzeltmesi).
         */
        fun resolveChatCompletionsUrl(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            if (clean.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
                return GEMINI_OPENAI_CHAT_URL
            }
            return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
        }

        /** Azure AI Foundry / Azure OpenAI uç noktaları için `api-key` başlığını korur. */
        fun isAzureEndpoint(baseUrl: String, provider: String = ""): Boolean {
            val u = baseUrl.lowercase()
            val p = provider.trim().lowercase()
            return u.contains("azure.com") || u.contains("services.ai.azure.com") || p == "azure_ai" || p == "azure"
        }

        /** SSE `tool` olayları için kısa, insan-okunur başlık üretir. */
        fun formatToolMessage(step: Int, tool: String, path: String = ""): String {
            val name = tool.trim().ifBlank { "tool" }
            val target = path.trim().substringAfterLast('/').take(60)
            return if (target.isNotBlank()) "Adım $step · $name($target)" else "Adım $step · $name"
        }

        /** :vps-runner'ın kendi sabit öneki; :app AgentPrompts.kt'ye dokunmaz. */
        const val STATIC_PREFIX =
            "Sen Tessera VPS Wheel v3 koşucususun. İzole git worktree içinde çalışırsın; " +
                "main dalına asla dokunmazsın, allowAutoMerge=false sabittir. Sır/token üretmez veya loglamazsın.\n"

        private const val PLAN_PROTOCOL =
            "\n[GÖREV] Kısa, uygulanabilir bir mühendislik planı çıkar (dosya listesi + kabul ölçütleri). Düz metin yanıtla.\n"

        private const val ARCHITECT_PROTOCOL =
            "\n[GÖREV] Kilitli Mimar olarak kök nedeni analiz et ve işçiye tek turluk cerrahi düzeltme talimatı ver. Düz metin yanıtla.\n"

        private const val WORKER_PROTOCOL =
            "\n[PROTOKOL] Yalnızca tek JSON nesnesiyle yanıtla:\n" +
                "{\"summary\":\"...\",\"done\":false,\"actions\":[{\"tool\":\"write_file\",\"path\":\"...\",\"content\":\"...\"}," +
                "{\"tool\":\"patch_file\",\"path\":\"...\",\"old_block\":\"...\",\"new_block\":\"...\"}," +
                "{\"tool\":\"delete_file\",\"path\":\"...\"},{\"tool\":\"read_file\",\"path\":\"...\"}," +
                "{\"tool\":\"rg_search\",\"query\":\"...\"},{\"tool\":\"run_gradle\",\"task\":\"testDebugUnitTest\"}]}\n" +
                "Tüm değişiklikler bittiğinde done=true yap; Kör Denetçi Gradle doğrulamasını koşacak.\n"
    }
}
