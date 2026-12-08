package com.suarez.coder.bots

import com.suarez.coder.omni.OmniCapabilityRouter

/**
 * Unified Omni-Bot (`@tessera`) profile definition.
 *
 * Acts as an opt-in unified entry point in the Botlar registry that routes incoming requests
 * deterministically via [OmniCapabilityRouter] to the appropriate capability/specialist bot
 * while keeping all existing specialist bots intact and enforcing `allowAutoMerge = false`.
 */
object OmniBotProfile {
    const val BOT_ID = OmniCapabilityRouter.OMNI_BOT_ID
    const val HANDLE = OmniCapabilityRouter.OMNI_HANDLE
    const val DISPLAY_NAME = "Tessera Omni-Bot"
    const val ROLE = "Birleşik Yetenek Yönlendiricisi"
    const val CHAT_SESSION_ID = "bot-profile-$BOT_ID"

    fun isOmni(profile: BotProfile?): Boolean {
        if (profile == null) return false
        if (profile.id == BOT_ID) return true
        val normHandle = BotIdentityProfile.normalizeHandle(profile.handle.ifBlank { profile.name })
        return normHandle == HANDLE || normHandle == "@omni" || normHandle == "@omnibot"
    }

    fun create(defaultRepo: String = ""): BotProfile = BotProfile(
        id = BOT_ID,
        name = DISPLAY_NAME,
        handle = HANDLE,
        role = ROLE,
        roleInstruction = "Gelen her isteği deterministic OmniCapabilityRouter ile analiz edip en uygun yeteneğe " +
            "(salt-okunur araştırma, VPS kod/PR, UI/Playwright doğrulama, eleştirel inceleme, çoklu model Konsey " +
            "veya doğrudan sohbet) yönlendir. @kodcu, @arastirmaci, @konsey gibi açık kullanıcı etiketlerine her zaman " +
            "öncelik ver. Salt-okunur araştırmada yazma/run_shell kapalıdır, kilitli roller değiştirilmez ve allowAutoMerge=false korunur.",
        defaultRepo = defaultRepo,
        branchPrefix = "feat/",
        supervisorModelId = "",
        workerModelPolicy = WorkerModelPolicy.BALANCED,
        autonomyLevel = AutonomyLevel.AUTONOMOUS,
        maxBudgetUsd = 2.00,
        maxSupervisorTurns = 20,
        autoAskArchitect = true,
        architectEscalationFailures = 2,
        maxCiRetries = 3,
        preferredSkillCategories = setOf(
            SkillCategory.ARCHITECTURE,
            SkillCategory.ANDROID_COMPOSE,
            SkillCategory.TESTING,
        ),
        notifyOnlyOnFinalOrPause = true,
        allowAutoMerge = false,
        readOnly = false,
        preferVpsPersistent = true,
        enableShellTool = true,
        maxWorkerTurns = BotProfile.DEFAULT_WORKER_TURNS,
    ).sanitized()
}
