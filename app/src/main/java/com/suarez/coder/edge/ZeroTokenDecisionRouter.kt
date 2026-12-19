package com.suarez.coder.edge

import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Structured routing decision produced by [ZeroTokenDecisionRouter].
 *
 * [route] is the recommended execution lane, [confidence] is in `[0,1]`, [toolSubset] lists the tool
 * names the lane is allowed to use, and [estimatedCloudTokensSaved] is a deterministic estimate of the
 * cloud tokens this on-device decision avoids spending.
 */
data class RoutingDecision(
    val route: Route,
    val confidence: Double,
    val toolSubset: List<String>,
    val estimatedCloudTokensSaved: Int,
    val matchedSignals: List<String>,
)

/** Execution lanes understood by the router. */
enum class Route {
    CHAT_SIMPLE,
    CODE_SMALL,
    CODE_COMPLEX,
    VPS_OPS,
    AMBIGUOUS,
}

/** Feature flag + tuning knobs for [ZeroTokenDecisionRouter]. */
data class ZeroTokenRouterConfig(
    val enabled: Boolean = true,
    val minConfidence: Double = 0.35,
    val tokensPerChar: Double = 0.25,
)

/**
 * Deterministic, zero-token, on-device structured decision router.
 *
 * The router classifies a user prompt into one of [Route] using pure keyword/shape heuristics — no
 * network, no model, no randomness. It is **fail-open**: when disabled, when the prompt is blank, or
 * when any internal step throws, it returns [Route.AMBIGUOUS] with zero confidence and zero savings so
 * the caller can fall back to the normal cloud path.
 */
class ZeroTokenDecisionRouter(
    private val config: ZeroTokenRouterConfig = ZeroTokenRouterConfig(),
) {
    /**
     * Classify [prompt]. Never throws; on any failure returns a fail-open [Route.AMBIGUOUS] decision.
     */
    fun route(prompt: String?): RoutingDecision =
        runCatching {
            if (!config.enabled) return@runCatching failOpen("disabled")
            val text = prompt.orEmpty().trim()
            if (text.isEmpty()) return@runCatching failOpen("empty")
            classify(text)
        }.getOrElse { failOpen("error:${it::class.simpleName}") }

    private fun classify(text: String): RoutingDecision {
        val lower = text.lowercase(Locale.ROOT)
        val vpsSignals = VPS_SIGNALS.filter { lower.contains(it) }
        val complexSignals = COMPLEX_SIGNALS.filter { lower.contains(it) }
        val smallSignals = SMALL_SIGNALS.filter { lower.contains(it) }
        val chatSignals = CHAT_SIGNALS.filter { lower.contains(it) }

        val vpsScore = vpsSignals.size * 2
        val complexScore = complexSignals.size * 2 + shapeBonus(text)
        val smallScore = smallSignals.size + shapeBonus(text) / 2
        val chatScore = chatSignals.size

        val best =
            maxOf(vpsScore, complexScore, smallScore, chatScore)
        if (best == 0) {
            return decision(Route.AMBIGUOUS, 0.2, emptyList(), text)
        }

        val route =
            when (best) {
                vpsScore -> Route.VPS_OPS
                complexScore -> Route.CODE_COMPLEX
                smallScore -> Route.CODE_SMALL
                else -> Route.CHAT_SIMPLE
            }
        val total = vpsScore + complexScore + smallScore + chatScore
        val confidence = min(1.0, best.toDouble() / max(1, total) + 0.3)
        val signals = vpsSignals + complexSignals + smallSignals + chatSignals
        return decision(route, confidence, signals, text)
    }

    private fun shapeBonus(text: String): Int {
        var bonus = 0
        if (text.contains('\n')) bonus += 1
        if (CODE_SHAPE.containsMatchIn(text)) bonus += 1
        if (text.length > 400) bonus += 1
        return bonus
    }

    private fun decision(
        route: Route,
        confidence: Double,
        signals: List<String>,
        text: String,
    ): RoutingDecision {
        val clamped = confidence.coerceIn(0.0, 1.0)
        val effective = if (clamped >= config.minConfidence) clamped else config.minConfidence
        val saved = estimateTokensSaved(text, effective)
        return RoutingDecision(
            route = route,
            confidence = effective,
            toolSubset = TOOLS_BY_ROUTE.getValue(route),
            estimatedCloudTokensSaved = saved,
            matchedSignals = signals,
        )
    }

    private fun estimateTokensSaved(
        text: String,
        confidence: Double,
    ): Int {
        val raw = text.length * config.tokensPerChar * confidence
        return max(0, raw.toInt())
    }

    private fun failOpen(reason: String): RoutingDecision =
        RoutingDecision(
            route = Route.AMBIGUOUS,
            confidence = 0.0,
            toolSubset = TOOLS_BY_ROUTE.getValue(Route.AMBIGUOUS),
            estimatedCloudTokensSaved = 0,
            matchedSignals = listOf("fail-open:$reason"),
        )

    companion object {
        private val VPS_SIGNALS =
            listOf(
                "vps",
                "deploy",
                "vm",
                "server",
                "ssh",
                "systemctl",
                "docker",
                "nginx",
                "cloud run",
                "wake",
                "sleep",
                "ci",
                "pipeline",
            )
        private val COMPLEX_SIGNALS =
            listOf(
                "refactor",
                "architecture",
                "migrate",
                "redesign",
                "multi-file",
                "multiple files",
                "across the repo",
                "whole project",
                "rewrite",
                "orchestrat",
            )
        private val SMALL_SIGNALS =
            listOf(
                "fix",
                "typo",
                "rename",
                "small change",
                "one line",
                "bug",
                "error",
                "exception",
                "null",
                "crash",
            )
        private val CHAT_SIGNALS =
            listOf(
                "hello",
                "hi ",
                "thanks",
                "thank you",
                "what is",
                "who are you",
                "explain",
                "tell me",
                "?",
            )
        private val CODE_SHAPE =
            Regex("""[{}();=<>]|\bfun\b|\bclass\b|\bval\b|\bvar\b|```""")

        private val TOOLS_BY_ROUTE: Map<Route, List<String>> =
            mapOf(
                Route.CHAT_SIMPLE to listOf("chat"),
                Route.CODE_SMALL to listOf("read_file", "patch_file", "run_gradle"),
                Route.CODE_COMPLEX to listOf("read_file", "apply_patch", "rg_search", "run_gradle", "git_inspect"),
                Route.VPS_OPS to listOf("vps_job", "run_shell", "git_inspect"),
                Route.AMBIGUOUS to listOf("chat", "read_file"),
            )
    }
}
