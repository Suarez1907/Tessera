package com.suarez.coder.decision

import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.max

/**
 * Güvenli ₺0 Cihaz-İçi Anlamsal Yönlendirici (`OnDeviceSemanticRouter`).
 *
 * Kullanıcı mesajı buluta gitmeden önce cihaz üzerinde 5 niyet sınıfına göre kosinüs benzerliği hesaplar:
 *  - `CHAT_ONLY`
 *  - `CONTINUATION_DEVAM_ET`
 *  - `SMALL_FIX`
 *  - `DEEP_ARCHITECTURE`
 *  - `UI_DESIGN`
 *
 * Kalite Sigortası:
 *  - Yalnızca en yüksek kosinüs skoru `>= 0.85` VE ikinci sınıfla fark (`margin`) `>= 0.12`
 *    koşullarının İKİSİ BİRDEN sağlanırsa kısa yol uygulanır.
 *  - Gri bölgede (`< 0.85` veya düşük fark) karar her zaman güvenli tarafa (Kilitli Mimar) bırakılır.
 *  - `CONTINUATION_DEVAM_ET` yakalandığında netlik sorusu (`Başlamadan önce netleştirelim`)
 *    tetiklenmeden önceki aktif göreve devam ettirilir.
 */
class OnDeviceSemanticRouter(
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    private val embedderOverride: (suspend (String) -> FloatArray?)? = null,
    private val signatureOverride: (() -> OnDeviceEmbeddingManager.IndexSignature)? = null,
) {

    enum class IntentClass(val label: String) {
        CHAT_ONLY("Yalnızca Sohbet / Açıklama"),
        CONTINUATION_DEVAM_ET("Önceki Göreve Devam"),
        SMALL_FIX("Küçük Hata / Düzenleme"),
        DEEP_ARCHITECTURE("Derin Mimari / Çoklu Dosya"),
        UI_DESIGN("Arayüz / Compose Tasarımı"),
    }

    data class SemanticRouteDecision(
        val intent: IntentClass?,
        val topScore: Double,
        val secondScore: Double,
        val margin: Double,
        val shortcutAllowed: Boolean,
        val inGrayZone: Boolean,
        val recommendedRoute: Route,
        val skipClarification: Boolean,
        val continuePreviousTask: Boolean,
        val reason: String,
        val latencyMs: Long,
        val scoresByClass: Map<IntentClass, Double> = emptyMap(),
    )

    private val protoMutex = Mutex()
    private var cachedSignature: OnDeviceEmbeddingManager.IndexSignature? = null
    private var cachedPrototypes: Map<IntentClass, List<FloatArray>> = emptyMap()

    fun currentSignature(): OnDeviceEmbeddingManager.IndexSignature {
        signatureOverride?.let { return it() }
        embeddingManager?.let { return it.currentIndexSignature() }
        return OnDeviceEmbeddingManager.IndexSignature("offline", OnDeviceEmbeddingManager.DEFAULT_TARGET_DIMS)
    }

    fun invalidatePrototypes() {
        cachedSignature = null
        cachedPrototypes = emptyMap()
    }

    suspend fun route(
        message: String,
        hasPreviousActiveTask: Boolean = false,
        previousRoute: Route? = null,
    ): SemanticRouteDecision = withContext(Dispatchers.IO) {
        val t0 = System.nanoTime()
        val clean = message.trim()
        if (clean.isEmpty()) {
            return@withContext grayZoneDecision(
                intent = null,
                topScore = 0.0,
                secondScore = 0.0,
                skipClarification = false,
                continuePreviousTask = false,
                reason = "Boş mesaj — güvenli varsayılan Kilitli Mimar",
                latencyMs = 1L,
            )
        }

        val lexicalContinue = hasPreviousActiveTask && isExplicitContinuationPhrase(clean)
        val sig = currentSignature()
        val queryVec = embedQueryInternal(clean)
        if (queryVec == null || queryVec.isEmpty()) {
            val latency = max(1L, (System.nanoTime() - t0) / 1_000_000L)
            return@withContext SemanticRouteDecision(
                intent = if (lexicalContinue) IntentClass.CONTINUATION_DEVAM_ET else null,
                topScore = 0.0,
                secondScore = 0.0,
                margin = 0.0,
                shortcutAllowed = false,
                inGrayZone = true,
                recommendedRoute = if (lexicalContinue) (previousRoute ?: Route.SIMPLE_EDIT) else Route.COMPLEX_ARCHITECT,
                skipClarification = lexicalContinue,
                continuePreviousTask = lexicalContinue,
                reason = if (lexicalContinue) {
                    "Devam et niyeti (netlik sorusu atlandı; aktif görev sürdürülüyor)"
                } else {
                    "Cihaz-içi NPU vektörü hazır değil — güvenli tarafa (Kilitli Mimar) bırakıldı"
                },
                latencyMs = latency,
            )
        }

        val prototypes = ensurePrototypes(sig)
        if (prototypes.isEmpty()) {
            val latency = max(1L, (System.nanoTime() - t0) / 1_000_000L)
            return@withContext grayZoneDecision(
                intent = if (lexicalContinue) IntentClass.CONTINUATION_DEVAM_ET else null,
                topScore = 0.0,
                secondScore = 0.0,
                skipClarification = lexicalContinue,
                continuePreviousTask = lexicalContinue,
                reason = "Niyet prototipleri oluşturulamadı — güvenli varsayılan",
                latencyMs = latency,
                previousRoute = previousRoute,
            )
        }

        val scores = LinkedHashMap<IntentClass, Double>(IntentClass.entries.size)
        for (cls in IntentClass.entries) {
            val anchors = prototypes[cls].orEmpty()
            val best = anchors.maxOfOrNull { anchor -> OnDeviceEmbeddingManager.cosine(queryVec, anchor) } ?: 0.0
            scores[cls] = best
        }

        val sorted = scores.entries.sortedByDescending { it.value }
        val top = sorted.getOrNull(0)
        val second = sorted.getOrNull(1)
        val topClass = top?.key
        val topScore = top?.value ?: 0.0
        val secondScore = second?.value ?: 0.0
        val margin = (topScore - secondScore).coerceAtLeast(0.0)
        val latency = max(1L, (System.nanoTime() - t0) / 1_000_000L)

        if (topClass != null &&
            topScore >= MIN_CONFIDENCE_SCORE &&
            margin >= MIN_CLASS_MARGIN
        ) {
            val isContinue = topClass == IntentClass.CONTINUATION_DEVAM_ET
            val mappedRoute = when (topClass) {
                IntentClass.CHAT_ONLY -> Route.QUESTION_ONLY
                IntentClass.CONTINUATION_DEVAM_ET -> previousRoute ?: Route.SIMPLE_EDIT
                IntentClass.SMALL_FIX -> Route.SIMPLE_EDIT
                IntentClass.DEEP_ARCHITECTURE -> Route.COMPLEX_ARCHITECT
                IntentClass.UI_DESIGN -> Route.COMPLEX_ARCHITECT
            }
            return@withContext SemanticRouteDecision(
                intent = topClass,
                topScore = topScore,
                secondScore = secondScore,
                margin = margin,
                shortcutAllowed = true,
                inGrayZone = false,
                recommendedRoute = mappedRoute,
                skipClarification = isContinue,
                continuePreviousTask = isContinue,
                reason = String.format(
                    Locale.US,
                    "%s (cos=%.3f ≥ %.2f, fark=%.3f ≥ %.2f)",
                    topClass.label,
                    topScore,
                    MIN_CONFIDENCE_SCORE,
                    margin,
                    MIN_CLASS_MARGIN,
                ),
                latencyMs = latency,
                scoresByClass = scores,
            )
        }

        val reason = String.format(
            Locale.US,
            "Gri bölge (%s cos=%.3f, fark=%.3f; eşik ≥%.2f / +%.2f) → Kilitli Mimar güvencesi",
            topClass?.label ?: "-",
            topScore,
            margin,
            MIN_CONFIDENCE_SCORE,
            MIN_CLASS_MARGIN,
        )
        grayZoneDecision(
            intent = if (lexicalContinue) IntentClass.CONTINUATION_DEVAM_ET else topClass,
            topScore = topScore,
            secondScore = secondScore,
            skipClarification = lexicalContinue,
            continuePreviousTask = lexicalContinue,
            reason = reason,
            latencyMs = latency,
            scoresByClass = scores,
            previousRoute = previousRoute,
        )
    }

    private fun grayZoneDecision(
        intent: IntentClass?,
        topScore: Double,
        secondScore: Double,
        skipClarification: Boolean,
        continuePreviousTask: Boolean,
        reason: String,
        latencyMs: Long,
        scoresByClass: Map<IntentClass, Double> = emptyMap(),
        previousRoute: Route? = null,
    ): SemanticRouteDecision {
        val margin = (topScore - secondScore).coerceAtLeast(0.0)
        return SemanticRouteDecision(
            intent = intent,
            topScore = topScore,
            secondScore = secondScore,
            margin = margin,
            shortcutAllowed = false,
            inGrayZone = true,
            recommendedRoute = if (continuePreviousTask && previousRoute != null) previousRoute else Route.COMPLEX_ARCHITECT,
            skipClarification = skipClarification,
            continuePreviousTask = continuePreviousTask,
            reason = reason,
            latencyMs = latencyMs,
            scoresByClass = scoresByClass,
        )
    }

    private suspend fun ensurePrototypes(
        sig: OnDeviceEmbeddingManager.IndexSignature,
    ): Map<IntentClass, List<FloatArray>> = protoMutex.withLock {
        if (cachedSignature == sig && cachedPrototypes.isNotEmpty()) {
            return@withLock cachedPrototypes
        }
        val built = LinkedHashMap<IntentClass, List<FloatArray>>(IntentClass.entries.size)
        for ((cls, phrases) in INTENT_ANCHORS) {
            val vecs = phrases.mapNotNull { phrase -> embedQueryInternal(phrase) }
            if (vecs.isNotEmpty()) built[cls] = vecs
        }
        if (built.isNotEmpty()) {
            cachedSignature = sig
            cachedPrototypes = built
        }
        built
    }

    private suspend fun embedQueryInternal(text: String): FloatArray? {
        val overrideFn = embedderOverride
        if (overrideFn != null) {
            return runCatching { overrideFn(text) }.getOrNull()
        }
        return runCatching {
            embeddingManager?.embedQuery(text)?.vector
        }.getOrNull()
    }

    companion object {
        const val MIN_CONFIDENCE_SCORE = 0.85
        const val MIN_CLASS_MARGIN = 0.12

        private val CONTINUATION_EXACT = setOf(
            "devam",
            "devam et",
            "devam edelim",
            "evet devam",
            "evet devam et",
            "tamam devam",
            "tamam devam et",
            "devam lütfen",
            "kaldığın yerden devam",
            "kaldığın yerden devam et",
            "varsayılanlarla devam",
            "varsayılanlarla devam et",
            "varsayılanlarla doğrudan uygula",
            "onaylıyorum devam",
            "continue",
            "proceed",
            "resume",
            "go ahead",
            "carry on",
            "yes continue",
        )

        fun isExplicitContinuationPhrase(message: String): Boolean {
            val norm = message.trim()
                .lowercase(Locale.ROOT)
                .replace(Regex("[.!,?…:;]+$"), "")
                .replace(Regex("\\s+"), " ")
            if (norm in CONTINUATION_EXACT) return true
            return norm.length <= 48 &&
                (norm.startsWith("devam et") || norm.startsWith("kaldığın yerden devam") || norm.startsWith("varsayılanlarla devam"))
        }

        val INTENT_ANCHORS: Map<IntentClass, List<String>> = mapOf(
            IntentClass.CHAT_ONLY to listOf(
                "bu sınıf ve fonksiyon ne işe yarıyor açıklar mısın",
                "kod yazmadan sadece mimariyi ve akışı anlat",
                "explain how this module works without editing any file",
                "what does this method return and why is it structured this way",
            ),
            IntentClass.CONTINUATION_DEVAM_ET to listOf(
                "devam et kaldığın yerden sürdür",
                "varsayılanlarla doğrudan devam et uygula",
                "evet onaylıyorum önceki göreve devam edelim",
                "continue from where you stopped and finish the previous task",
            ),
            IntentClass.SMALL_FIX to listOf(
                "tek dosyadaki küçük null pointer veya yazım hatasını düzelt",
                "buton metnini rengini veya padding değerini güncelle",
                "fix this minor bug typo or import error in one file",
                "rename this local helper method and update its call site",
            ),
            IntentClass.DEEP_ARCHITECTURE to listOf(
                "çok dosyalı yeni modül mimarisi ve veri katmanı tasarla",
                "veritabanı şeması yönlendirme ve API sözleşmelerini baştan kur",
                "design complex multi module architecture with full orchestration",
                "refactor core pipeline across multiple packages and tests",
            ),
            IntentClass.UI_DESIGN to listOf(
                "ekran görüntüsündeki Jetpack Compose arayüzünü yeniden tasarla",
                "kart düzeni animasyon renk paleti ve cam efektini güncelle",
                "redesign compose screen layout typography and visual theme",
                "match this screenshot design to Compose UI components",
            ),
        )
    }
}
