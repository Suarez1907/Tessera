package com.suarez.coder.vps

import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap

/**
 * Aynı (baseUrl, model) çiftine giden eşzamanlı LLM isteklerini süreç genelinde sınırlar.
 * Farklı anahtarlar birbirini beklemez. Permit beklemek watchdog kapsamı dışındadır:
 * çağıran taraf permit'i watchdog/heartbeat bloğundan ÖNCE almalıdır.
 */
class LlmConcurrencyLimiter(
    private val maxPerModel: Int = DEFAULT_MAX_CONCURRENT_PER_MODEL,
    private val semaphores: ConcurrentHashMap<Pair<String, String>, Semaphore> = ConcurrentHashMap(),
) {
    val limit: Int get() = maxPerModel.coerceAtLeast(1)

    fun semaphoreFor(
        baseUrl: String,
        model: String,
    ): Semaphore {
        val key = baseUrl.trim().trimEnd('/') to model.trim()
        // NOT: Semaphore(permits, acquiredPermits) — ikinci parametre başlangıçta edinilmiş
        // permit sayısıdır; limit verilirse semafor kilitli başlar. O yüzden yalnızca permits.
        return semaphores.computeIfAbsent(key) { Semaphore(limit) }
    }

    suspend fun <T> withPermit(
        baseUrl: String,
        model: String,
        block: suspend () -> T,
    ): T = semaphoreFor(baseUrl, model).withPermit { block() }

    companion object {
        const val ENV_MAX_CONCURRENT_PER_MODEL = "TESSERA_MAX_CONCURRENT_PER_MODEL"
        const val DEFAULT_MAX_CONCURRENT_PER_MODEL = 4

        /** Süreç geneli tekil örnek. */
        @Volatile
        var shared: LlmConcurrencyLimiter =
            LlmConcurrencyLimiter(
                maxPerModel = resolveMaxConcurrentPerModel(System::getenv),
            )
            private set

        fun resolveMaxConcurrentPerModel(envProvider: (String) -> String?): Int =
            VpsJobScheduler.parsePositiveInt(envProvider(ENV_MAX_CONCURRENT_PER_MODEL), DEFAULT_MAX_CONCURRENT_PER_MODEL)

        /** Testler için paylaşılan örneği değiştirir. */
        fun installSharedForTest(limiter: LlmConcurrencyLimiter) {
            shared = limiter
        }
    }
}
