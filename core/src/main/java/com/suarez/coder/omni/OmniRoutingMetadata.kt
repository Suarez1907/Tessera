package com.suarez.coder.omni

import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.prompt.AppendOnlyTail
import com.suarez.coder.prompt.CanonicalJson
import org.json.JSONObject

/**
 * Append-only metadata adapter for [OmniRoutingDecision].
 *
 * All routing metadata is emitted into turn/tail entries ([ChatMessage.RouteInfo] or
 * [AppendOnlyTail]) and NEVER placed into immutable KV-cache system/job prefixes (PR #126).
 */
object OmniRoutingMetadata {

    const val ROUTE_PREFIX = "OMNI:"

    fun toRouteInfo(decision: OmniRoutingDecision): ChatMessage.RouteInfo = ChatMessage.RouteInfo(
        text = decision.chipSummary(),
        detail = decision.chipDetail(),
        route = "$ROUTE_PREFIX${decision.primaryCapability.name}",
        canOverride = !decision.readOnlyEnforced && decision.primaryCapability != OmniCapability.COUNCIL_DEBATE,
        omniCapability = decision.primaryCapability.name,
        omniConfidence = decision.confidence,
        omniBotId = decision.suggestedBotId,
        omniReason = decision.reason,
        omniReadOnly = decision.readOnlyEnforced,
        omniOverrideTag = decision.explicitOverrideTag,
        omniFallback = decision.fallbackCapability.name,
    )

    fun fromRouteInfo(info: ChatMessage.RouteInfo): OmniRoutingDecision? {
        val rawCap = info.omniCapability
            ?: info.route.takeIf { it.startsWith(ROUTE_PREFIX) }?.removePrefix(ROUTE_PREFIX)
            ?: return null
        val cap = OmniCapability.fromNameOrNull(rawCap) ?: return null
        val fallback = OmniCapability.fromNameOrNull(info.omniFallback) ?: OmniCapability.DIRECT_CHAT
        val conf = info.omniConfidence?.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.75
        val readOnly = if (cap == OmniCapability.RESEARCH_READ_ONLY) true else info.omniReadOnly
        return OmniRoutingDecision(
            primaryCapability = cap,
            confidence = conf,
            reason = info.omniReason?.ifBlank { null } ?: info.text,
            suggestedBotId = info.omniBotId?.ifBlank { null },
            readOnlyEnforced = readOnly,
            fallbackCapability = fallback,
            explicitOverrideTag = info.omniOverrideTag?.ifBlank { null },
            allowAutoMerge = false,
        )
    }

    /** Deterministic canonical JSON payload for turn-level audit/telemetry (never in KV prefix). */
    fun toCanonicalTurnMetadataJson(
        decision: OmniRoutingDecision,
        turnIndex: Int,
    ): String {
        val payload = JSONObject()
            .put("turnIndex", turnIndex.coerceAtLeast(0))
            .put("routing", decision.toJson())
        return CanonicalJson.write(payload)
    }

    /**
     * Appends an Omni-routed user turn + metadata to [tail] strictly at the end,
     * keeping [AppendOnlyTail.prefixBytes] and [AppendOnlyTail.prefixSha256] untouched.
     */
    fun appendDecisionTurnToTail(
        tail: AppendOnlyTail,
        decision: OmniRoutingDecision,
        turnIndex: Int,
        userPrompt: String,
    ): JSONObject {
        val metadataLine = "[omni-route turn=$turnIndex cap=${decision.primaryCapability.name} " +
            "conf=${decision.confidencePercent()}% readOnly=${decision.readOnlyEnforced} " +
            "allowAutoMerge=false]"
        val msg = JSONObject()
            .put("role", "user")
            .put("content", "$metadataLine\n${userPrompt.trim()}")
        return tail.appendTurnTail(msg)
    }
}
