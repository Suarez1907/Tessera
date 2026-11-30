package com.suarez.coder.cost

import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ModelPresetRegistry

/**
 * Frontier Model Harness Optimizer.
 *
 * 1. Anthropic / Gemini için matematiksel başa-baş (`5m` 1.25x vs `1h` 2.0x yazma, `0.1x` okuma) TTL seçimi.
 * 2. Önbellek bozma maliyeti vs ekstra kuyruk tokenı kâr-zarar kıyaslı budama kararı.
 * 3. Tur karmaşıklığı ve sağlayıcı ölçeğine göre dinamik efor (`low`/`medium`/`high`/`max`) haritalaması
 *    (kullanıcının manuel düşünme kilidine asla dokunmaz).
 */
object FrontierHarnessOptimizer {

    /**
     * Anthropic: `5m` yazma=1.25x, `1h` yazma=2.0x, okuma=0.1x -> aradaki +0.75x yazma maliyeti,
     * en az `expectedHits` içinde 5dk önbelleğin soğuyup tekrar `1.25x` yazmaya düşmesini engellediğinde kârlıdır.
     */
    fun chooseAnthropicCacheTtl(
        prefixTokens: Long,
        expectedMinutesIdleBetweenTurns: Double,
        expectedRemainingHits: Int,
    ): String {
        if (prefixTokens < 1_024L || expectedRemainingHits < 2) return "5m"
        // 5 dakikadan uzun bekleme olacaksa 5m önbellek düşer ve yeniden yazma (1.25x) gerektirir.
        val missesAvoided = if (expectedMinutesIdleBetweenTurns > 4.5) (expectedRemainingHits - 1).coerceAtLeast(0) else 0
        val extraWriteMultiplier = 2.0 - 1.25 // +0.75x
        val savedWriteMultiplier = missesAvoided * (1.25 - 0.10) // her kurtarılan miss 1.15x kazandırır
        return if (savedWriteMultiplier > extraWriteMultiplier) "1h" else "5m"
    }

    /**
     * Geçmişi budamanın prefix önbelleğini sıfırlama cezasını, ekstra bağlam tutma maliyetiyle kıyaslar.
     * Net tasarruf yoksa ve bağlam sert tavanı aşılmadıysa budamayı erteler.
     */
    data class PruneEconomics(
        val shouldPrune: Boolean,
        val pruneBreakCostUsd: Double,
        val keepTailCostUsd: Double,
        val reason: String,
    )

    fun evaluatePruneEconomics(
        prefixTokens: Long,
        evictableTokens: Long,
        remainingTurns: Int,
        inputPricePerMillionUsd: Double,
        hardCapReached: Boolean,
    ): PruneEconomics {
        if (hardCapReached) {
            return PruneEconomics(true, 0.0, 0.0, "Sert bağlam sınırı aşıldığı için sıkıştırma zorunlu")
        }
        if (evictableTokens <= 0L || remainingTurns <= 0) {
            return PruneEconomics(false, 0.0, 0.0, "Tasarruf edecek kuyruk tokenı yok")
        }
        val perTok = inputPricePerMillionUsd.coerceAtLeast(0.0) / 1_000_000.0
        // Önbelleği bozup yeniden yazma (~1.15x ceza * kalan prefix) vs o tokenları önbellekli/normal tutma
        val breakPenalty = prefixTokens * perTok * 1.15
        val keepExtraCost = evictableTokens * perTok * 0.15 * remainingTurns
        val profitable = keepExtraCost > breakPenalty
        return PruneEconomics(
            shouldPrune = profitable,
            pruneBreakCostUsd = breakPenalty,
            keepTailCostUsd = keepExtraCost,
            reason = if (profitable) "Net önbellek tasarrufu mevcut" else "Prefix bozma maliyeti tutma maliyetinden yüksek; budama ertelendi",
        )
    }

    /**
     * Sağlayıcı/model ailesine uygun tur başı efor seviyesi seçer; kullanıcı kilidi varsa asla ezmez.
     */
    fun selectPerTurnEffort(
        provider: Provider,
        modelId: String,
        userConfiguredThinking: String,
        isEscalation: Boolean,
        complexityScore: Double?,
        readOnlyStep: Boolean,
    ): String {
        val manual = userConfiguredThinking.trim().lowercase()
        // Kullanıcı açıkça manuel high/minimal sabitlediyse (eskalasyon hariç) saygı duy.
        if (!isEscalation && manual in setOf("minimal", "high")) return manual

        val desiredTier = when {
            isEscalation -> "high"
            readOnlyStep -> "low"
            complexityScore != null && complexityScore >= 2.0 -> "high"
            else -> "medium"
        }

        val preset = ModelPresetRegistry.resolve(modelId)
        return when (provider) {
            Provider.ANTHROPIC, Provider.OPENROUTER -> when (desiredTier) {
                "high" -> "high"
                "low" -> "low"
                else -> preset.defaultEditorThinking ?: "medium"
            }
            Provider.QWEN -> when (desiredTier) {
                "high" -> "high"
                "low" -> "low"
                else -> "medium"
            }
            else -> when (desiredTier) {
                "high" -> "high"
                "low" -> "low"
                else -> "medium"
            }
        }
    }
}
