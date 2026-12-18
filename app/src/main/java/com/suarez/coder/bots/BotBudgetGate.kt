package com.suarez.coder.bots

/**
 * Autonomous bots are not paused by the low session-budget prompt.
 * [maxBudgetUsd] is enforced only for paid endpoints. FREE_ONLY and zero-marginal-cost
 * hosts (Alibaba DashScope / Qwen) keep running.
 */
object BotBudgetGate {
    fun isZeroMarginalCost(baseUrl: String, providerName: String = ""): Boolean {
        val host = baseUrl.lowercase()
        val provider = providerName.trim().lowercase()
        return host.contains("aliyuncs.com") ||
            host.contains("integrate.api.nvidia.com") ||
            host.contains("tokenlab.amd.com") ||
            provider == "qwen" ||
            provider == "nvidia_nim" ||
            provider == "amd_tokenlab" ||
            provider == "amd-tokenlab"
    }

    fun enforceMaxBudgetUsd(
        policy: WorkerModelPolicy,
        baseUrl: String,
        providerName: String,
        modelId: String,
        explicitPaidLock: Boolean,
    ): Boolean {
        if (isZeroMarginalCost(baseUrl, providerName)) return false
        if (modelId.trim().endsWith(":free", ignoreCase = true)) return false
        if (policy == WorkerModelPolicy.FREE_ONLY && !explicitPaidLock) return false
        return true
    }
}
