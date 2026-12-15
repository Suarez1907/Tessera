package com.suarez.coder.bot

/**
 * Birleşik niyet yönlendirici: deterministik [IntentClassifier] + opsiyonel [LlmIntentAssist]
 * + kullanıcı override birleşimi. Tek giriş noktası [route].
 *
 * Karar önceliği:
 * 1. [RoutingOverrides.forcedCapability] → USER_OVERRIDE (confidence = 1.0).
 * 2. Deterministik sınıflandırma → DETERMINISTIC.
 * 3. Güven < [confidenceThreshold] veya ilk iki yetenek çakışıyorsa → LLM assist denenir;
 *    geçerli ve daha güvenli bir öneri gelirse LLM_ASSIST, aksi halde deterministik karar korunur.
 *
 * Sert garantiler: allowAutoMerge her zaman false; readOnly modlarda yazma yeteneği verilmez;
 * rationale alanları yalnızca kod taşır (prompt/sır taşınmaz).
 */
class IntentRouter(
    private val classifier: IntentClassifier = IntentClassifier,
    private val llmAssist: LlmIntentAssist = NoopLlmIntentAssist,
    private val confidenceThreshold: Double = IntentClassifier.LOW_CONFIDENCE,
) {
    /** [userText] için birleşik yönlendirme kararı. Saf: ağ yalnızca llmAssist üzerinden ve opsiyoneldir. */
    suspend fun route(
        userText: String,
        bot: UnifiedBot,
        history: List<String> = emptyList(),
    ): RoutingDecision {
        // Öncelik 1: açık kullanıcı override.
        bot.overrides.forcedCapability?.let { forced ->
            return decisionFor(
                forced,
                bot,
                confidence = 1.0,
                source = RoutingSource.USER_OVERRIDE,
                rationaleCode = "override:forced_capability",
                hints = emptySet(),
                readOnlyGuard = false,
            )
        }

        val classification = classifier.classify(userText)
        val deterministic = deterministicDecision(classification, bot)

        val ambiguous =
            classification.runnerUp != null &&
                classification.scores.getValue(classification.runnerUp) >= classification.scores.getValue(classification.best) * 0.85
        val needsAssist = deterministic.confidence < confidenceThreshold || ambiguous
        if (!needsAssist) return deterministic

        // Öncelik 3: LLM assist — yalnızca düşük güven/çakışma halinde; geçersiz çıktı deterministiğe düşer.
        val suggestion = runCatching { llmAssist.suggest(userText, deterministic) }.getOrNull() ?: return deterministic
        val suggestedCapability = suggestion.capability ?: return deterministic
        if (suggestion.confidence <= deterministic.confidence) return deterministic

        return decisionFor(
            capability = suggestedCapability,
            bot = bot,
            confidence = suggestion.confidence.coerceIn(0.0, 1.0),
            source = RoutingSource.LLM_ASSIST,
            rationaleCode = "llm:${suggestion.rationaleCode}",
            hints = classification.modeHints,
            readOnlyGuard = classification.readOnlyGuard,
            modeOverride = suggestion.modeHint,
        )
    }

    /** Senkron bağlamlar (test/araçlar) için LLM assist'siz deterministik kısayol. */
    fun routeDeterministic(
        userText: String,
        bot: UnifiedBot,
    ): RoutingDecision {
        bot.overrides.forcedCapability?.let { forced ->
            return decisionFor(
                forced,
                bot,
                1.0,
                RoutingSource.USER_OVERRIDE,
                "override:forced_capability",
                emptySet(),
                false,
            )
        }
        return deterministicDecision(classifier.classify(userText), bot)
    }

    private fun deterministicDecision(
        classification: IntentClassifier.Classification,
        bot: UnifiedBot,
    ): RoutingDecision =
        decisionFor(
            capability = classification.best,
            bot = bot,
            confidence = classification.confidence,
            source = RoutingSource.DETERMINISTIC,
            rationaleCode =
                "det:${classification.best.name.lowercase()}:" +
                    modeFor(classification.best, classification.modeHints, bot.defaultReadOnly || classification.readOnlyGuard).code,
            hints = classification.modeHints,
            readOnlyGuard = classification.readOnlyGuard,
        )

    private fun decisionFor(
        capability: BotCapability,
        bot: UnifiedBot,
        confidence: Double,
        source: RoutingSource,
        rationaleCode: String,
        hints: Set<IntentClassifier.ModeHint>,
        readOnlyGuard: Boolean,
        modeOverride: ExecutionMode? = null,
    ): RoutingDecision {
        val forcedReadOnly = bot.defaultReadOnly || readOnlyGuard
        val mode = modeOverride ?: modeFor(capability, hints, forcedReadOnly)
        val gear =
            bot.overrides.forcedGear?.coerceIn(ExecutionMode.Gear.MIN_GEAR, ExecutionMode.Gear.MAX_GEAR)
                ?: gearFor(capability, mode, hints)
        val readOnly =
            forcedReadOnly || mode is ExecutionMode.ReadOnly ||
                mode is ExecutionMode.GardenerRun || capability == BotCapability.Research ||
                capability == BotCapability.SecurityAudit
        val criticRequired =
            bot.overrides.criticAlways || mode is ExecutionMode.CriticReview ||
                capability == BotCapability.PrMergeRelease
        val securityGate = capability == BotCapability.SecurityAudit || capability == BotCapability.PrMergeRelease
        val subModelRole = subModelRoleFor(capability, mode)
        return RoutingDecision(
            capability = capability,
            mode = mode,
            gear = gear,
            subModelRole = if (bot.overrides.allowSubModels) subModelRole else null,
            criticRequired = criticRequired,
            securityGate = securityGate,
            readOnly = readOnly,
            confidence = confidence,
            source = source,
            rationaleCode = rationaleCode,
        )
    }

    private fun modeFor(
        capability: BotCapability,
        hints: Set<IntentClassifier.ModeHint>,
        forcedReadOnly: Boolean,
    ): ExecutionMode {
        if (forcedReadOnly) return ExecutionMode.ReadOnly
        return when (capability) {
            BotCapability.Research -> {
                ExecutionMode.ReadOnly
            }

            BotCapability.SecurityAudit -> {
                ExecutionMode.ReadOnly
            }

            BotCapability.Gardener -> {
                ExecutionMode.GardenerRun
            }

            BotCapability.Autopilot -> {
                ExecutionMode.AutopilotRun
            }

            BotCapability.PrMergeRelease -> {
                ExecutionMode.SinglePass
            }

            BotCapability.Coding -> {
                when {
                    IntentClassifier.ModeHint.SWARM in hints -> {
                        ExecutionMode.ParallelSwarm(ExecutionMode.ParallelSwarm.DEFAULT_NODES)
                    }

                    IntentClassifier.ModeHint.CRITIC in hints -> {
                        ExecutionMode.CriticReview
                    }

                    else -> {
                        ExecutionMode.Gear(
                            when {
                                IntentClassifier.ModeHint.GEAR_HIGH in hints -> 4
                                IntentClassifier.ModeHint.GEAR_LOW in hints -> 2
                                else -> ExecutionMode.Gear.DEFAULT_GEAR
                            },
                        )
                    }
                }
            }
        }
    }

    private fun gearFor(
        capability: BotCapability,
        mode: ExecutionMode,
        hints: Set<IntentClassifier.ModeHint>,
    ): Int =
        when (mode) {
            is ExecutionMode.Gear -> {
                mode.safeLevel
            }

            is ExecutionMode.ParallelSwarm -> {
                4
            }

            ExecutionMode.AutopilotRun -> {
                4
            }

            ExecutionMode.CriticReview -> {
                4
            }

            else -> {
                when (capability) {
                    BotCapability.Research -> 1
                    BotCapability.SecurityAudit -> 2
                    BotCapability.Gardener -> 2
                    BotCapability.PrMergeRelease -> 3
                    BotCapability.Autopilot -> 4
                    BotCapability.Coding -> if (IntentClassifier.ModeHint.GEAR_HIGH in hints) 4 else 3
                }
            }
        }

    private fun subModelRoleFor(
        capability: BotCapability,
        mode: ExecutionMode,
    ): String? =
        when {
            mode is ExecutionMode.ParallelSwarm -> {
                ModelRouter.ROLE_SWARM_WORKER
            }

            mode is ExecutionMode.CriticReview -> {
                ModelRouter.ROLE_CRITIC
            }

            capability == BotCapability.SecurityAudit -> {
                ModelRouter.ROLE_SECURITY_AUDITOR
            }

            capability == BotCapability.Research -> {
                ModelRouter.ROLE_RESEARCH_FAST
            }

            capability == BotCapability.Gardener -> {
                ModelRouter.ROLE_GARDENER_CHEAP
            }

            capability == BotCapability.Autopilot -> {
                ModelRouter.ROLE_PLANNER
            }

            capability == BotCapability.Coding && mode is ExecutionMode.Gear && mode.safeLevel >= 4 -> {
                ModelRouter.ROLE_DEEP_THINKER
            }

            else -> {
                null
            }
        }
}
