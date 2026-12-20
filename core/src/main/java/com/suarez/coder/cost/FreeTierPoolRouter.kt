package com.suarez.coder.cost

import java.util.ArrayDeque
import java.util.Locale

/**
 * Free Tier Modu (`Free Tier Modu`) için tek bir ücretsiz / sıfır-marjinal-maliyet uç noktası.
 *
 * [apiKey] yalnızca bellekte tutulur; iş sonunda [wipeSecret] ile temizlenir ve diske asla yazılmaz.
 * Normal Mode bu veri modelini hiç görmez; yalnızca `freeTierModeEnabled == true` iken devreye girer.
 */
data class FreePoolEndpoint(
    val id: String,
    val label: String,
    val provider: String,
    val model: String,
    val baseUrl: String,
    var apiKey: String = "",
    val rpmLimit: Int = 15,
    val tpmLimit: Int = 60_000,
    val priority: Int = 0,
    val enabled: Boolean = true,
    /**
     * P2-5: the user confirmed this endpoint's key is on a free tier. Providers whose name alone is not proof of a free
     * key (Gemini, Qwen/DashScope) are used only when this is true. Default false: such an endpoint is not used in
     * free mode until verified, so a paid key cannot be billed by accident.
     */
    val verifiedFreeTier: Boolean = false,
) {
    /** API anahtarını bellekten siler (diske hiç yazılmadı). */
    fun wipeSecret() {
        apiKey = ""
    }
}

/**
 * Sağlayıcının yanıt başlıklarından / gövdesinden çıkarılan hız-limit anlık görüntüsü.
 * Tüm alanlar isteğe bağlıdır; bilinmeyen değer `null` kalır.
 */
data class RateLimitSnapshot(
    val remainingRequests: Int? = null,
    val limitRequests: Int? = null,
    val remainingTokens: Int? = null,
    val limitTokens: Int? = null,
    val retryAfterSeconds: Long? = null,
)

/**
 * [FreeTierPoolRouter.select] sonucu.
 * [switchedFromId] null ise yapışkan (sticky) kalındı; dolu ise o uçtan bu uca geçildi.
 * [switchReason]: `initial`, `cooldown`, `rate_limit`, `proactive_rpm`, `unavailable` gibi kısa bir neden.
 */
data class PoolSelection(
    val endpoint: FreePoolEndpoint,
    val switchedFromId: String?,
    val switchReason: String?,
)

/** Havuzdaki bir uç noktanın anlık durumu. */
enum class EndpointState { ACTIVE, READY, COOLDOWN }

/**
 * Havuzun anlık durumu: aktif uç nokta, uç başına durumlar ve rotasyon sayacı.
 */
data class PoolStatusSnapshot(
    val activeEndpointId: String?,
    val activeEndpointLabel: String?,
    val rotationCount: Int,
    val endpoints: List<EndpointStatus>,
) {
    data class EndpointStatus(
        val id: String,
        val label: String,
        val provider: String,
        val model: String,
        val state: EndpointState,
        val cooldownRemainingSec: Long,
        val remainingRequests: Int?,
        val remainingTokens: Int?,
    ) {
        fun describe(): String =
            when (state) {
                EndpointState.COOLDOWN -> "$label · COOLDOWN(${cooldownRemainingSec}sn)"
                EndpointState.ACTIVE -> "$label · ACTIVE"
                EndpointState.READY -> "$label · READY"
            }
    }

    fun renderSummary(): String =
        buildString {
            append("Free Tier Havuzu · aktif=")
            append(activeEndpointLabel ?: "yok")
            append(" · rotasyon=").append(rotationCount)
            for (e in endpoints) {
                append("\n- ").append(e.describe())
            }
        }
}

/** Free Tier Modu sert ihlali: ücretli sağlayıcı veya geçerli ücretsiz uç yok. */
class FreeTierPoolException(
    message: String,
) : IllegalStateException(message)

/**
 * Proaktif ücretsiz sağlayıcı havuz yönlendiricisi (`1 → 2 → 3 → 1`).
 *
 * - **Yapışkan (sticky)** seçim: aktif uç nokta sağlıklı olduğu sürece değişmez.
 * - **Proaktif rotasyon**: 60 sn kayan RPM/TPM penceresi dolmaya yaklaşınca ya da `429/5xx`
 *   cooldown'u başlayınca bir sonraki uygun uca geçilir; son uçtan sonra başa (1) dönülür.
 * - **Sert ücretsiz guard**: yalnızca [isAllowedInFreeTier] izin verdiği sağlayıcılar adaydır;
 *   ücretli sağlayıcılar havuza konsa bile hard-exclude edilir.
 *
 * Saf JVM: Android bağımlılığı yoktur. Saat enjekte edilebilir, testler deterministiktir.
 */
class FreeTierPoolRouter(
    private val endpoints: List<FreePoolEndpoint>,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val rpmProactiveHeadroom: Int = 1,
    private val tpmProactiveHeadroom: Long = 0L,
) {
    private val cooldownUntilMs = HashMap<String, Long>()
    private val rpmWindow = HashMap<String, ArrayDeque<Long>>()
    private val tpmWindow = HashMap<String, ArrayDeque<Pair<Long, Long>>>()
    private val remainingRequests = HashMap<String, Int>()
    private val remainingTokens = HashMap<String, Int>()
    private val remainingRecordedAtMs = HashMap<String, Long>()

    private var activeEndpointId: String? = null
    private var rotationCount: Int = 0

    init {
        // Girdi listesinin kimlikleri tekil olmalı; aksi halde durum karışır.
        val seen = HashSet<String>()
        for (ep in endpoints) {
            val id = ep.id.trim()
            require(id.isNotEmpty()) { "FreePoolEndpoint.id boş olamaz" }
            require(seen.add(id)) { "FreePoolEndpoint.id tekrar ediyor: $id" }
        }
    }

    /** Ücretsiz (sıfır-marjinal) rotasyon adayları: etkin + izinli, önceliğe göre kararlı sıralı. */
    @Synchronized
    fun rotationOrder(): List<FreePoolEndpoint> =
        endpoints
            .filter { it.enabled && isAllowedInFreeTier(it) }
            .sortedBy { it.priority }

    /** Ücretli sağlayıcıların havuza sızıp sızmadığını denetler (sert guard için). */
    @Synchronized
    fun rejectedEndpoints(): List<FreePoolEndpoint> = endpoints.filter { !isAllowedInFreeTier(it) }

    /** En az bir geçerli ücretsiz uç yapılandırıldı mı? */
    @Synchronized
    fun hasCandidate(): Boolean = rotationOrder().isNotEmpty()

    /**
     * Yapışkan + proaktif dönen seçim. Uygun uç yoksa null döner (çağıran fail-fast yapmalı).
     *
     * @param now enjekte edilebilir saat (deterministik test).
     */
    @Synchronized
    fun select(now: Long = clock()): PoolSelection? {
        val order = rotationOrder()
        if (order.isEmpty()) return null
        for (ep in order) prune(ep.id, now)

        val active = activeEndpointId?.let { id -> order.firstOrNull { it.id == id } }
        if (active != null) {
            if (isAvailable(active, now)) {
                if (!shouldProactivelyRotate(active, now)) {
                    return PoolSelection(active, null, null)
                }
                val next = nextAvailableAfter(order, active, now)
                if (next == null) {
                    // Alternatif yok; tek uçta kal.
                    return PoolSelection(active, null, null)
                }
                return switchTo(active, next, "proactive_rpm")
            }
            val next = nextAvailableAfter(order, active, now)
            if (next != null) {
                return switchTo(active, next, cooldownReason(active, now))
            }
            return null
        }

        val first = order.firstOrNull { isAvailable(it, now) } ?: return null
        activeEndpointId = first.id
        rotationCount++
        return PoolSelection(first, null, "initial")
    }

    /** [select] gibi davranır, ancak uygun uç yoksa net bir [FreeTierPoolException] fırlatır. */
    @Synchronized
    fun selectOrThrow(now: Long = clock()): PoolSelection = select(now) ?: throw FreeTierPoolException(noEndpointMessage(now))

    /**
     * Bir LLM yanıtını kaydeder: istek penceresine ekler, sağlayıcı hız-limit başlıklarını uygular
     * ve `429`/`5xx` için cooldown başlatır.
     */
    @Synchronized
    fun recordResponse(
        endpointId: String,
        httpStatus: Int,
        snapshot: RateLimitSnapshot? = null,
        tokensUsed: Long = 0L,
        now: Long = clock(),
    ) {
        endpoints.firstOrNull { it.id == endpointId } ?: return
        rpmWindow.getOrPut(endpointId) { ArrayDeque() }.addLast(now)
        if (tokensUsed > 0L) {
            tpmWindow.getOrPut(endpointId) { ArrayDeque() }.addLast(now to tokensUsed)
        }
        snapshot?.let {
            it.remainingRequests?.let { r ->
                remainingRequests[endpointId] = r
                remainingRecordedAtMs[endpointId] = now
            }
            it.remainingTokens?.let { r ->
                remainingTokens[endpointId] = r
                remainingRecordedAtMs[endpointId] = now
            }
            it.retryAfterSeconds?.let { sec -> applyCooldown(endpointId, now, sec) }
        }
        val cooldownSec =
            when {
                // 402 is how several providers report an exhausted quota. Cooling the endpoint stops the router from
                // picking it again on every turn.
                httpStatus == HTTP_TOO_MANY_REQUESTS || httpStatus == HTTP_PAYMENT_REQUIRED ->
                    snapshot?.retryAfterSeconds ?: DEFAULT_COOLDOWN_SEC
                httpStatus in HTTP_SERVER_ERRORS -> snapshot?.retryAfterSeconds ?: SERVER_ERROR_COOLDOWN_SEC
                else -> null
            }
        if (cooldownSec != null) applyCooldown(endpointId, now, cooldownSec)
        prune(endpointId, now)
    }

    /** Bir ucu doğrudan cooldown'a alır (ör. ağ hatası / auth hatası sonrası). */
    @Synchronized
    fun markCooldown(
        endpointId: String,
        seconds: Long,
        now: Long = clock(),
    ) {
        endpoints.firstOrNull { it.id == endpointId } ?: return
        applyCooldown(endpointId, now, seconds)
    }

    /** Bir sonraki uygun uca ne kadar süre kaldığını (ms) döner. Uygun uç varsa 0. Aday yoksa null. */
    @Synchronized
    fun waitMsUntilNextAvailable(now: Long = clock()): Long? {
        val order = rotationOrder()
        if (order.isEmpty()) return null
        for (ep in order) prune(ep.id, now)
        if (order.any { isAvailable(it, now) }) return 0L
        var best: Long? = null
        for (ep in order) {
            val cdWait = ((cooldownUntilMs[ep.id] ?: 0L) - now).coerceAtLeast(0L)
            val rpmWait = rpmWaitMs(ep, now)
            val exhausted = (remainingRequests[ep.id] ?: 1) <= 0 || (remainingTokens[ep.id] ?: 1) <= 0
            val remWait = if (exhausted) ((remainingRecordedAtMs[ep.id] ?: now) + RATE_WINDOW_MS - now).coerceAtLeast(0L) else 0L
            val wait = maxOf(cdWait, rpmWait, remWait)
            if (best == null || wait < best) best = wait
        }
        return best
    }

    /** Tüm uçların anlık durumu (görünürlük ve UI için). */
    @Synchronized
    fun status(now: Long = clock()): PoolStatusSnapshot {
        val order = rotationOrder()
        val list =
            order.map { ep ->
                prune(ep.id, now)
                val inCooldown = (cooldownUntilMs[ep.id] ?: 0L) > now
                val state =
                    when {
                        ep.id == activeEndpointId && isAvailable(ep, now) -> EndpointState.ACTIVE
                        inCooldown -> EndpointState.COOLDOWN
                        isAvailable(ep, now) -> EndpointState.READY
                        else -> EndpointState.COOLDOWN
                    }
                val cooldownRemainingSec = ((cooldownUntilMs[ep.id] ?: 0L) - now).coerceAtLeast(0L) / 1_000L
                PoolStatusSnapshot.EndpointStatus(
                    id = ep.id,
                    label = ep.label,
                    provider = ep.provider,
                    model = ep.model,
                    state = state,
                    cooldownRemainingSec = if (state == EndpointState.COOLDOWN) cooldownRemainingSec else 0L,
                    remainingRequests = remainingRequests[ep.id],
                    remainingTokens = remainingTokens[ep.id],
                )
            }
        val activeLabel = activeEndpointId?.let { id -> order.firstOrNull { it.id == id }?.label }
        return PoolStatusSnapshot(
            activeEndpointId = activeEndpointId,
            activeEndpointLabel = activeLabel,
            rotationCount = rotationCount,
            endpoints = list,
        )
    }

    /** Tüm uç anahtarlarını bellekten siler (iş sonu). */
    @Synchronized
    fun wipeSecrets() {
        endpoints.forEach { it.wipeSecret() }
    }

    // ---------------------------------------------------------------- iç yardımcılar

    private fun switchTo(
        from: FreePoolEndpoint,
        to: FreePoolEndpoint,
        reason: String,
    ): PoolSelection {
        activeEndpointId = to.id
        rotationCount++
        return PoolSelection(to, from.id, reason)
    }

    private fun nextAvailableAfter(
        order: List<FreePoolEndpoint>,
        active: FreePoolEndpoint,
        now: Long,
    ): FreePoolEndpoint? {
        val startIdx = order.indexOfFirst { it.id == active.id }
        if (startIdx < 0) {
            return order.firstOrNull { isAvailable(it, now) }
        }
        for (i in 1..order.size) {
            val ep = order[(startIdx + i) % order.size]
            if (ep.id == active.id) continue
            if (isAvailable(ep, now)) return ep
        }
        return null
    }

    private fun isAvailable(
        ep: FreePoolEndpoint,
        now: Long,
    ): Boolean {
        if (!ep.enabled) return false
        if (!isAllowedInFreeTier(ep)) return false
        if ((cooldownUntilMs[ep.id] ?: 0L) > now) return false
        val rpm = ep.rpmLimit
        if (rpm > 0 && usedRpm(ep.id) >= rpm) return false
        val tpm = ep.tpmLimit
        if (tpm > 0 && usedTpm(ep.id) >= tpm) return false
        val rr = remainingRequests[ep.id]
        if (rr != null && rr <= 0) return false
        val rt = remainingTokens[ep.id]
        if (rt != null && rt <= 0) return false
        return true
    }

    private fun shouldProactivelyRotate(
        ep: FreePoolEndpoint,
        now: Long,
    ): Boolean {
        if (ep.rpmLimit > 0) {
            val threshold = (ep.rpmLimit - rpmProactiveHeadroom).coerceAtLeast(1)
            if (usedRpm(ep.id) >= threshold) return true
        }
        if (ep.tpmLimit > 0) {
            val threshold = (ep.tpmLimit - tpmProactiveHeadroom).coerceAtLeast(1L)
            if (usedTpm(ep.id) >= threshold) return true
        }
        val rr = remainingRequests[ep.id]
        if (rr != null && rr <= 0) return true
        val rt = remainingTokens[ep.id]
        if (rt != null && rt <= 0L) return true
        return false
    }

    private fun cooldownReason(
        ep: FreePoolEndpoint,
        now: Long,
    ): String =
        when {
            (cooldownUntilMs[ep.id] ?: 0L) > now -> "cooldown"
            ep.rpmLimit > 0 && usedRpm(ep.id) >= ep.rpmLimit -> "rate_limit"
            ep.tpmLimit > 0 && usedTpm(ep.id) >= ep.tpmLimit -> "rate_limit"
            else -> "unavailable"
        }

    private fun usedRpm(endpointId: String): Int = rpmWindow[endpointId]?.size ?: 0

    private fun usedTpm(endpointId: String): Long = tpmWindow[endpointId]?.let { q -> q.sumOf { it.second } } ?: 0L

    private fun rpmWaitMs(
        ep: FreePoolEndpoint,
        now: Long,
    ): Long {
        val rpm = ep.rpmLimit
        if (rpm <= 0) return 0L
        val q = rpmWindow[ep.id] ?: return 0L
        if (q.size < rpm) return 0L
        val need = q.size - rpm + 1
        val snapshot = q.toList()
        val expiryAnchor = snapshot.getOrNull(need - 1) ?: return 0L
        return (expiryAnchor + RATE_WINDOW_MS - now).coerceAtLeast(0L)
    }

    private fun applyCooldown(
        endpointId: String,
        now: Long,
        seconds: Long,
    ) {
        if (seconds <= 0L) return
        val until = now + seconds * 1_000L
        cooldownUntilMs[endpointId] = maxOf(cooldownUntilMs[endpointId] ?: 0L, until)
    }

    private fun prune(
        endpointId: String,
        now: Long,
    ) {
        val cutoff = now - RATE_WINDOW_MS
        rpmWindow[endpointId]?.let { q ->
            while (q.isNotEmpty() && q.peekFirst() <= cutoff) q.pollFirst()
        }
        tpmWindow[endpointId]?.let { q ->
            while (q.isNotEmpty() && q.peekFirst().first <= cutoff) q.pollFirst()
        }
        val cd = cooldownUntilMs[endpointId]
        // Başlıktan gelen "kalan" değerleri pencere (ve varsa cooldown) dolunca geçersizdir; aksi halde
        // 0 değeri uç noktayı kalıcı kilitler (select/recordResponse hiç çağrılmaz).
        val recordedAt = remainingRecordedAtMs[endpointId]
        if (recordedAt != null && now >= maxOf(recordedAt + RATE_WINDOW_MS, cd ?: 0L)) {
            remainingRequests.remove(endpointId)
            remainingTokens.remove(endpointId)
            remainingRecordedAtMs.remove(endpointId)
        }
        if (cd != null && cd <= now) cooldownUntilMs.remove(endpointId)
    }

    private fun noEndpointMessage(now: Long): String {
        val order = rotationOrder()
        if (order.isEmpty()) {
            val rejected = rejectedEndpoints()
            return if (rejected.isNotEmpty()) {
                "Free Tier Modu: havuzda yalnızca ücretli/izin verilmeyen sağlayıcılar var (" +
                    rejected.joinToString(", ") { "${it.provider}/${it.model}" } +
                    "); ücretsiz bir uç nokta yapılandırın."
            } else {
                "Free Tier Modu: geçerli ücretsiz uç nokta yapılandırılmadı; " +
                    "NVIDIA NIM, AMD Token Lab, Gemini Free, OpenRouter :free, Qwen veya CUSTOM_FREE ekleyin."
            }
        }
        val waitMs = waitMsUntilNextAvailable(now) ?: 0L
        return "Free Tier Modu: tüm ücretsiz uçlar şu anda cooldown/limit dolu; " +
            "yaklaşık ${((waitMs + 999L) / 1_000L)}sn sonra tekrar denenecek."
    }

    companion object {
        const val RATE_WINDOW_MS = 60_000L
        const val DEFAULT_COOLDOWN_SEC = 60L
        const val SERVER_ERROR_COOLDOWN_SEC = 30L

        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val HTTP_PAYMENT_REQUIRED = 402
        private val HTTP_SERVER_ERRORS = setOf(500, 502, 503, 504)

        /**
         * **Sert ücretsiz guard**: bir sağlayıcının Free Tier Modu'nda kullanılıp kullanılamayacağını döner.
         *
         * İzinli: `NVIDIA_NIM`, `AMD_TOKENLAB`, `GEMINI` (Google AI Studio OpenAI-uyumlu), `OPENROUTER` (yalnızca `:free`),
         * `QWEN` (yalnızca havuza açıkça eklenmişse — çağıran etkinlik denetler) ve `CUSTOM_FREE`
         * (AMD Developer Cloud, Groq, Cerebras gibi açıkça işaretli OpenAI-uyumlu uçlar).
         *
         * Reddedilen: `AZURE_AI`, `AWS_BEDROCK`, `ANTHROPIC`, `DEEPSEEK`, `:free` olmayan OpenRouter ve
         * tanınmayan tüm sağlayıcılar (fail-safe).
         */
        /**
         * P2-5: the endpoint-level guard. Providers that need proof (Gemini, Qwen/DashScope) are allowed only when
         * [FreePoolEndpoint.verifiedFreeTier] is true. The provider name alone is not enough.
         */
        @JvmStatic
        fun isAllowedInFreeTier(endpoint: FreePoolEndpoint): Boolean =
            isAllowedInFreeTier(endpoint.provider, endpoint.model, endpoint.verifiedFreeTier)

        /** [isAllowedInFreeTier] for a provider/model pair plus its per-endpoint [verified] flag (P2-5). */
        @JvmStatic
        fun isAllowedInFreeTier(
            provider: String,
            model: String,
            verified: Boolean,
        ): Boolean {
            if (!isAllowedInFreeTier(provider, model)) return false
            return !requiresPerEndpointVerification(provider) || verified
        }

        /** Providers whose free access depends on the key, so each endpoint must be verified individually. */
        @JvmStatic
        fun requiresPerEndpointVerification(provider: String): Boolean =
            when (provider.trim().uppercase(Locale.ROOT).replace('-', '_')) {
                "GEMINI", "GOOGLE", "QWEN", "ALIBABA_QWEN", "DASHSCOPE" -> true
                else -> false
            }

        @JvmStatic
        fun isAllowedInFreeTier(
            provider: String,
            model: String,
        ): Boolean {
            val p = provider.trim().uppercase(Locale.ROOT).replace('-', '_')
            return when (p) {
                "NVIDIA_NIM" -> true
                "AMD_TOKENLAB", "AMD", "TOKENLAB" -> true
                "GEMINI", "GOOGLE" -> true
                "QWEN", "ALIBABA_QWEN", "DASHSCOPE" -> true
                "CUSTOM_FREE" -> true
                "OPENROUTER" -> model.trim().endsWith(":free", ignoreCase = true)
                else -> false
            }
        }
    }
}
