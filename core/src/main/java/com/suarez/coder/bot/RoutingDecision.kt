package com.suarez.coder.bot

/** Kararın kaynağı: deterministik kural tablosu, LLM destekli sınıflandırma veya açık kullanıcı override. */
enum class RoutingSource { DETERMINISTIC, LLM_ASSIST, USER_OVERRIDE }

/**
 * Bir kullanıcı mesajı için birleşik yönlendirme kararı.
 *
 * Güvenlik değişmezi: [allowAutoMerge] HER ZAMAN false'tur; merge yalnızca kullanıcı onayıyla
 * ve uygulama katmanındaki mevcut kapılar üzerinden yürür. Rationale alanları yalnızca
 * capability/mode/kod taşır — asla prompt, anahtar veya sır taşımaz.
 */
data class RoutingDecision(
    val capability: BotCapability,
    val mode: ExecutionMode,
    /** Seçilen vites seviyesi (1..5); [mode] Gear olmasa da planlama/telemetri için taşınır. */
    val gear: Int = ExecutionMode.Gear.DEFAULT_GEAR,
    /** Alt model rolü (ör. "critic", "swarm-worker"); null ise yalnızca ana model kullanılır. */
    val subModelRole: String? = null,
    val criticRequired: Boolean = false,
    val securityGate: Boolean = false,
    val readOnly: Boolean = false,
    /** 0.0..1.0; eşik altı kararlar LLM assist'e düşebilir. */
    val confidence: Double = 1.0,
    val source: RoutingSource = RoutingSource.DETERMINISTIC,
    /** Makine-okunur gerekçe kodu (serbest metin değil). */
    val rationaleCode: String = "det",
) {
    /** allowAutoMerge değişmezi: bu katmanda asla true olamaz. */
    val allowAutoMerge: Boolean get() = false

    val safeConfidence: Double get() = if (confidence.isFinite()) confidence.coerceIn(0.0, 1.0) else 0.0

    init {
        require(gear in ExecutionMode.Gear.MIN_GEAR..ExecutionMode.Gear.MAX_GEAR) {
            "gear must be in ${ExecutionMode.Gear.MIN_GEAR}..${ExecutionMode.Gear.MAX_GEAR}"
        }
    }
}
