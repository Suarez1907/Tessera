package com.suarez.coder.vps.routing

import com.suarez.coder.cost.Pricing
import com.suarez.coder.vps.DefaultOnFlag
import com.suarez.coder.vps.VpsModelBinding
import java.util.Locale

/**
 * P32a: opt-in cheap overflow routing for the Azure `DeepSeek-V4.1-Flash-1017` worker.
 *
 * Behind `TESSERA_BEDROCK_OVERFLOW` (default ON; `off`, `false` or `0` disables it). When the primary is rate limited or cooling down, the runner
 * tries these models first, in this strict order, and only when the endpoint is configured:
 * 1. Azure deployment `DeepSeek-V4.1-Flash`
 * 2. AWS Bedrock `deepseek.v3.2`, `qwen.qwen3-coder-next`, `openai.gpt-oss-120b-1:0`, each only when its list price is not
 *    above the primary's (X5), so today `deepseek.v3.2` is left out
 * The existing failover chain (for example `grok-4-1-fast-reasoning`) follows unchanged.
 *
 * Only models in [BEDROCK_ALLOWLIST] ever enter the pool. Expensive Bedrock models (Claude, Kimi, Mistral Large, ...)
 * are rejected because the allowlist is exact-match. Stateless and never throws.
 */
object BedrockOverflowPlanner {
    const val ENV_FLAG: String = "TESSERA_BEDROCK_OVERFLOW"

    /** OpenAI-compatible Bedrock runtime URL, for example `https://bedrock-runtime.us-east-1.amazonaws.com/openai/v1`. */
    const val ENV_BEDROCK_BASE_URL: String = "TESSERA_BEDROCK_BASE_URL"

    /** Bedrock bearer token. `AWS_BEARER_TOKEN_BEDROCK` is used when this one is unset. */
    const val ENV_BEDROCK_API_KEY: String = "TESSERA_BEDROCK_API_KEY"
    const val ENV_BEDROCK_API_KEY_FALLBACK: String = "AWS_BEARER_TOKEN_BEDROCK"

    const val PRIMARY_MODEL: String = "DeepSeek-V4.1-Flash-1017"
    const val AZURE_SECOND_MODEL: String = "DeepSeek-V4.1-Flash"
    const val BEDROCK_PROVIDER: String = "aws_bedrock"
    const val OVERFLOW_ROLE: String = "overflow"

    /**
     * Live-verified cheap Bedrock models, in routing order. Exact match only.
     *
     * `deepseek.v3.2` is first because it is the only one that gets implicit KV-cache hits on Bedrock's OpenAI
     * endpoint (live probe, us-east-1: 3520 of 3538 prompt tokens cached on call 2). `qwen.qwen3-coder-next` and
     * `openai.gpt-oss-120b-1:0` returned 0 cached tokens, so they pay full input price on every turn.
     */
    val BEDROCK_ALLOWLIST: List<String> =
        listOf("deepseek.v3.2", "qwen.qwen3-coder-next", "openai.gpt-oss-120b-1:0")

    /** Short cooldown applied to an overflow model after any error, so the next candidate is tried. */
    const val ERROR_COOLDOWN_SEC: Long = 60L

    /** Active unless the flag is explicitly `off`, `false` or `0` (see [DefaultOnFlag]). */
    fun isEnabled(flagValue: String?): Boolean = DefaultOnFlag.isActive(flagValue)

    fun isPrimary(binding: VpsModelBinding): Boolean = binding.model.trim().equals(PRIMARY_MODEL, ignoreCase = true)

    fun isAllowedBedrockModel(model: String): Boolean = BEDROCK_ALLOWLIST.any { it == model.trim().lowercase(Locale.ROOT) }

    /**
     * X5: true when [model]'s published input and output prices are both at or below [primaryModel]'s. A model with
     * no published price, or a primary with none, counts as pricier, so an unknown cost never slips in.
     */
    fun notPricierThanPrimary(
        primaryModel: String,
        model: String,
    ): Boolean {
        if (!Pricing.isKnown(primaryModel) || !Pricing.isKnown(model)) return false
        val p = Pricing.defaultFor(primaryModel)
        val m = Pricing.defaultFor(model)
        return m.input <= p.input && m.output <= p.output
    }

    /** True when [binding] was produced by this planner (so an error on it must fall through, never crash). */
    fun isOverflowBinding(binding: VpsModelBinding): Boolean =
        binding.role == OVERFLOW_ROLE &&
            (isAllowedBedrockModel(binding.model) || binding.model.trim().equals(AZURE_SECOND_MODEL, ignoreCase = true))

    /**
     * Ordered overflow candidates for [primary]. Empty unless [primary] is the cheap Azure worker.
     *
     * @param configured every binding of the job. The Azure second deployment is only used when one of these has it.
     * @param env runner environment lookup, used for the Bedrock endpoint and key.
     * @param budgetAllows per-model gate (P30a pre-call guard); a model it rejects is left out.
     */
    fun plan(
        primary: VpsModelBinding,
        configured: List<VpsModelBinding>,
        env: (String) -> String?,
        budgetAllows: (String) -> Boolean = { true },
    ): List<VpsModelBinding> {
        if (!isPrimary(primary)) return emptyList()
        val out = ArrayList<VpsModelBinding>(4)

        configured
            .firstOrNull {
                it.model.trim().equals(AZURE_SECOND_MODEL, ignoreCase = true) &&
                    it.baseUrl.isNotBlank() &&
                    it.apiKey.isNotBlank()
            }?.let { out += it.copy(role = OVERFLOW_ROLE) }

        val baseUrl = env(ENV_BEDROCK_BASE_URL)?.trim().orEmpty()
        val apiKey =
            env(ENV_BEDROCK_API_KEY)?.trim()?.takeIf { it.isNotEmpty() }
                ?: env(ENV_BEDROCK_API_KEY_FALLBACK)?.trim().orEmpty()
        val bedrockBindings = configured.filter { it.provider.trim().equals(BEDROCK_PROVIDER, ignoreCase = true) }
        for (model in BEDROCK_ALLOWLIST) {
            val fromJob =
                bedrockBindings.firstOrNull {
                    it.model.trim().equals(model, ignoreCase = true) && it.baseUrl.isNotBlank() && it.apiKey.isNotBlank()
                }
            val binding =
                when {
                    fromJob != null -> fromJob.copy(model = model, role = OVERFLOW_ROLE)
                    baseUrl.isNotEmpty() && apiKey.isNotEmpty() ->
                        VpsModelBinding(role = OVERFLOW_ROLE, provider = BEDROCK_PROVIDER, model = model, baseUrl = baseUrl, apiKey = apiKey)
                    else -> null
                }
            // X5: a Bedrock model joins only when its list price is not above the primary's (Akın: no needlessly
            // expensive models). deepseek.v3.2 costs about twice DeepSeek-V4.1-Flash, so it never enters the pool.
            if (binding != null && notPricierThanPrimary(primary.model, model)) out += binding
        }
        return out.filter { runCatching { budgetAllows(it.model) }.getOrDefault(true) }
    }
}
