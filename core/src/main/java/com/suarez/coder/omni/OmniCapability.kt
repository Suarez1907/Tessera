package com.suarez.coder.omni

import com.suarez.coder.data.AgentRole

/**
 * Capability targets available to the Unified Omni-Bot (`@tessera`) deterministic router.
 *
 * Each capability maps cleanly to an existing specialist bot or execution mode without
 * altering or removing any specialist bot or `locked = true` role binding.
 */
enum class OmniCapability(
    val displayLabel: String,
    val badgeTarget: String,
    val defaultBotId: String?,
    val defaultBotHandle: String,
    val enforcesReadOnly: Boolean,
    val associatedRole: AgentRole,
) {
    RESEARCH_READ_ONLY(
        displayLabel = "Salt-Okunur Araştırma",
        badgeTarget = "Araştırmacı",
        defaultBotId = "template-researcher-bot",
        defaultBotHandle = "@arastirmaci",
        enforcesReadOnly = true,
        associatedRole = AgentRole.AGENT,
    ),
    CODE_BUILD_VPS(
        displayLabel = "Kod & VPS Derleme",
        badgeTarget = "Kodcu",
        defaultBotId = "template-feature-builder",
        defaultBotHandle = "@kodcu",
        enforcesReadOnly = false,
        associatedRole = AgentRole.IMPLEMENTER,
    ),
    UI_VERIFY_WEB(
        displayLabel = "UI / Playwright Doğrulama",
        badgeTarget = "UI Doğrulama",
        defaultBotId = "template-test-qa",
        defaultBotHandle = "@testci",
        enforcesReadOnly = false,
        associatedRole = AgentRole.VERIFIER,
    ),
    ADVERSARIAL_REVIEW(
        displayLabel = "Eleştirel İnceleme",
        badgeTarget = "İnceleme",
        defaultBotId = "template-test-qa",
        defaultBotHandle = "@testci",
        enforcesReadOnly = true,
        associatedRole = AgentRole.VERIFIER,
    ),
    COUNCIL_DEBATE(
        displayLabel = "Çoklu Model Konsey",
        badgeTarget = "Konsey",
        defaultBotId = "pinned-konsey",
        defaultBotHandle = "@konsey",
        enforcesReadOnly = true,
        associatedRole = AgentRole.ARCHITECT,
    ),
    DIRECT_CHAT(
        displayLabel = "Doğrudan Sohbet",
        badgeTarget = "Sohbet",
        defaultBotId = null,
        defaultBotHandle = "@tessera",
        enforcesReadOnly = false,
        associatedRole = AgentRole.AGENT,
    );

    companion object {
        fun fromNameOrNull(raw: String?): OmniCapability? {
            val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return entries.firstOrNull { it.name.equals(clean, ignoreCase = true) }
        }
    }
}
