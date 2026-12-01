package com.suarez.coder.qa

import com.suarez.coder.memory.MultimodalSemanticMemory
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * 5. NPU Multimodal Görsel Regresyon Kapısı (`VisualRegressionMemory`).
 *
 * `VisualQaGate` içine `EmbeddingGemma 2 Vision (170M)` NPU kapısını doğrudan bağlar:
 *  - Her başarılı UI PR'ının onaylı ekran görüntüsünü ilgili ekran/dosya etiketiyle birlikte
 *    ortak 256-dim vektör uzayında **Altın Kare (Golden Frame)** olarak saklar.
 *  - Yeni UI değişikliklerinde önce telefonda NPU ile (`0 API maliyeti`) altın kareye göre
 *    anlamsal görsel mesafeyi ölçer (`distance = 1.0 - cosine`).
 *  - Yalnızca belirgin beklenmedik kayma (`distance > threshold`) tespit edilirse bulut
 *    Vision LLM eleştirmenini tetikler; aksi halde `$0` maliyetle onaylar.
 *  - Vision modeli yoksa temiz deterministik piksel/byte özet + `VisualQaGate.heuristic` yedeği çalışır.
 */
class VisualRegressionMemory(
    private val storeFile: File?,
    private val multimodalMemory: MultimodalSemanticMemory? = null,
    private val embeddingManager: OnDeviceEmbeddingManager? = null,
    val defaultDriftThreshold: Double = DEFAULT_DRIFT_THRESHOLD,
) {
    data class GoldenFrame(
        val id: String,
        val repoKey: String,
        val screenTag: String,
        val relatedFiles: List<String> = emptyList(),
        val vector: FloatArray? = null,
        val byteFingerprint: FloatArray = FloatArray(FINGERPRINT_BINS),
        val approvedPrNumber: Int? = null,
        val createdAt: Long = System.currentTimeMillis(),
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("repoKey", repoKey)
            .put("screenTag", screenTag)
            .put("relatedFiles", JSONArray(relatedFiles))
            .put("vec", vector?.let(MultimodalSemanticMemory::packVector) ?: JSONObject.NULL)
            .put("fp", MultimodalSemanticMemory.packVector(byteFingerprint))
            .put("approvedPrNumber", approvedPrNumber ?: JSONObject.NULL)
            .put("createdAt", createdAt)

        companion object {
            fun fromJson(o: JSONObject): GoldenFrame? {
                val id = o.optString("id").trim()
                val tag = o.optString("screenTag").trim()
                if (id.isBlank() || tag.isBlank()) return null
                val relArr = o.optJSONArray("relatedFiles")
                val files = if (relArr == null) emptyList() else (0 until relArr.length()).mapNotNull {
                    relArr.optString(it).takeIf { s -> s.isNotBlank() }
                }
                val vecRaw = o.optString("vec", "").takeIf { it.isNotBlank() && it != "null" }
                val fpRaw = o.optString("fp", "").takeIf { it.isNotBlank() && it != "null" }
                return GoldenFrame(
                    id = id,
                    repoKey = o.optString("repoKey"),
                    screenTag = tag,
                    relatedFiles = files,
                    vector = vecRaw?.let(MultimodalSemanticMemory::unpackVector),
                    byteFingerprint = fpRaw?.let(MultimodalSemanticMemory::unpackVector) ?: FloatArray(FINGERPRINT_BINS),
                    approvedPrNumber = if (o.has("approvedPrNumber") && !o.isNull("approvedPrNumber")) o.optInt("approvedPrNumber") else null,
                    createdAt = o.optLong("createdAt", 0L),
                )
            }
        }
    }

    data class GateOutcome(
        val result: VisualQaGate.Result,
        val distance: Double,
        val threshold: Double,
        val triggeredCloudCritic: Boolean,
        val goldenFrameId: String?,
        val backendUsed: String,
    )

    private val lock = Any()
    private val frames = LinkedHashMap<String, GoldenFrame>()
    private var loaded = false

    fun allFrames(repoKey: String? = null): List<GoldenFrame> = synchronized(lock) {
        load()
        frames.values
            .filter { repoKey.isNullOrBlank() || it.repoKey.equals(repoKey, ignoreCase = true) }
            .sortedByDescending { it.createdAt }
    }

    /**
     * Başarılı bir UI PR / QA onaylı ekran görüntüsünü ortak 256-dim uzayda Altın Kare olarak saklar.
     */
    suspend fun saveGoldenFrame(
        repoKey: String,
        screenTag: String,
        imageBytes: ByteArray,
        relatedFiles: List<String> = emptyList(),
        approvedPrNumber: Int? = null,
    ): GoldenFrame = withContext(Dispatchers.IO) {
        val normTag = normalizeTag(screenTag)
        val emb = runCatching { embeddingManager?.embedImage(imageBytes)?.vector }.getOrNull()
        val fp = byteFingerprint(imageBytes)
        val id = "gf-${repoKey.hashCode().toUInt()}-${normTag.hashCode().toUInt()}"
        val frame = GoldenFrame(
            id = id,
            repoKey = repoKey.trim(),
            screenTag = normTag,
            relatedFiles = relatedFiles.map { it.trim().removePrefix("./") }.filter { it.isNotBlank() }.distinct(),
            vector = emb,
            byteFingerprint = fp,
            approvedPrNumber = approvedPrNumber,
        )
        synchronized(lock) {
            load()
            frames[frame.id] = frame
            enforceCap()
            save()
        }
        runCatching {
            multimodalMemory?.upsertVisual(
                id = frame.id,
                repoKey = repoKey,
                modality = MultimodalSemanticMemory.Modality.VISUAL_QA,
                title = "Altın Kare: $normTag",
                summary = "Onaylı UI referans karesi ($normTag${approvedPrNumber?.let { ", PR #$it" } ?: ""})",
                imageBytes = imageBytes,
                relatedFiles = frame.relatedFiles,
                tags = listOf("golden-frame", normTag),
            )
        }
        frame
    }

    /**
     * Yeni UI değişikliği geldiğinde önce cihaz-içi NPU ile (`0 API maliyeti`) altın kareye göre
     * anlamsal görsel mesafeyi ölçer; yalnızca `distance > threshold` ise bulut Vision LLM eleştirmenini tetikler.
     */
    suspend fun evaluateUiChange(
        repoKey: String,
        probe: VisualQaGate.Probe,
        relatedFiles: List<String> = emptyList(),
        threshold: Double = defaultDriftThreshold,
        cloudCritic: (suspend (probe: VisualQaGate.Probe, golden: GoldenFrame?, distance: Double) -> VisualQaGate.Result)? = null,
    ): GateOutcome = withContext(Dispatchers.IO) {
        val bytes = probe.bytes
        val heuristicRes = VisualQaGate.heuristic(listOf(probe))
        if (!heuristicRes.passed || bytes == null || bytes.isEmpty()) {
            // Boş/siyah render erken deterministik yakalama; istenirse bulut eleştirmen doğrulayabilir
            val finalRes = if (cloudCritic != null) {
                runCatching { cloudCritic(probe, null, 1.0) }.getOrElse { heuristicRes }
            } else heuristicRes
            return@withContext GateOutcome(
                result = finalRes,
                distance = 1.0,
                threshold = threshold,
                triggeredCloudCritic = cloudCritic != null,
                goldenFrameId = null,
                backendUsed = "HEURISTIC",
            )
        }

        val golden = findMatchingGolden(repoKey, probe.name, relatedFiles)
        if (golden == null) {
            // Altın kare henüz yok -> deterministik heuristik geçtiyse $0 PASS, veya ilk referans olarak eleştirmen opsiyonel
            return@withContext GateOutcome(
                result = heuristicRes,
                distance = 0.0,
                threshold = threshold,
                triggeredCloudCritic = false,
                goldenFrameId = null,
                backendUsed = "NO_GOLDEN_FRAME",
            )
        }

        val embRes = runCatching { embeddingManager?.embedImage(bytes) }.getOrNull()
        val distance: Double
        val backendUsed: String

        if (embRes != null && golden.vector != null) {
            val sim = OnDeviceEmbeddingManager.cosine(embRes.vector, golden.vector)
            distance = (1.0 - sim).coerceIn(0.0, 2.0)
            backendUsed = "NPU_VISION_${embRes.accelerator.shortLabel}"
        } else {
            // Vision modeli yoksa temiz deterministik parmak izi mesafesi ($0 fallback)
            val probeFp = byteFingerprint(bytes)
            distance = l1Distance(probeFp, golden.byteFingerprint)
            backendUsed = "FINGERPRINT_FALLBACK"
        }

        if (distance <= threshold) {
            return@withContext GateOutcome(
                result = VisualQaGate.Result(VisualQaGate.PASS, emptyList()),
                distance = distance,
                threshold = threshold,
                triggeredCloudCritic = false,
                goldenFrameId = golden.id,
                backendUsed = backendUsed,
            )
        }

        // Belirgin görsel kayma (`distance > threshold`) -> bulut Vision LLM eleştirmenini tetikle
        val criticResult = if (cloudCritic != null) {
            runCatching { cloudCritic(probe, golden, distance) }.getOrElse {
                VisualQaGate.Result(
                    VisualQaGate.VISUAL_DEFECT,
                    listOf("Altın kare (${golden.screenTag}) görsel kayması: mesafe=${"%.3f".format(Locale.US, distance)} > eşik=${"%.2f".format(Locale.US, threshold)}"),
                )
            }
        } else {
            VisualQaGate.Result(
                VisualQaGate.VISUAL_DEFECT,
                listOf("Altın kare (${golden.screenTag}) görsel kayması: mesafe=${"%.3f".format(Locale.US, distance)} > eşik=${"%.2f".format(Locale.US, threshold)}"),
            )
        }

        GateOutcome(
            result = criticResult,
            distance = distance,
            threshold = threshold,
            triggeredCloudCritic = cloudCritic != null,
            goldenFrameId = golden.id,
            backendUsed = backendUsed,
        )
    }

    private fun findMatchingGolden(
        repoKey: String,
        probeName: String,
        relatedFiles: List<String>,
    ): GoldenFrame? {
        val pool = allFrames(repoKey.ifBlank { null })
        if (pool.isEmpty()) return null
        val normProbe = normalizeTag(probeName)
        pool.firstOrNull { it.screenTag == normProbe }?.let { return it }
        val fileSet = relatedFiles.map { it.trim().removePrefix("./") }.filter { it.isNotBlank() }.toSet()
        if (fileSet.isNotEmpty()) {
            pool.firstOrNull { gf -> gf.relatedFiles.any { it in fileSet } }?.let { return it }
        }
        return pool.firstOrNull { gf ->
            gf.screenTag.contains(normProbe, ignoreCase = true) || normProbe.contains(gf.screenTag, ignoreCase = true)
        } ?: pool.firstOrNull()
    }

    private fun normalizeTag(raw: String): String =
        raw.substringAfterLast('/').substringAfterLast('\\')
            .substringBeforeLast('.')
            .trim()
            .lowercase(Locale.ROOT)
            .ifBlank { "screen" }

    private fun byteFingerprint(bytes: ByteArray): FloatArray {
        val bins = FloatArray(FINGERPRINT_BINS)
        if (bytes.isEmpty()) return bins
        val step = (bytes.size / 256).coerceAtLeast(1)
        var count = 0
        var idx = 0
        while (idx < bytes.size) {
            val b = bytes[idx].toInt() and 0xFF
            bins[(b * FINGERPRINT_BINS) / 256] += 1f
            count++
            idx += step
        }
        if (count > 0) {
            for (i in bins.indices) bins[i] /= count.toFloat()
        }
        return bins
    }

    private fun l1Distance(a: FloatArray, b: FloatArray): Double {
        val n = minOf(a.size, b.size)
        if (n == 0) return 1.0
        var sum = 0.0
        for (i in 0 until n) sum += abs(a[i] - b[i])
        return (sum / 2.0).coerceIn(0.0, 1.0)
    }

    private fun enforceCap() {
        if (frames.size <= MAX_GOLDEN_FRAMES) return
        val drop = frames.values.sortedBy { it.createdAt }.take(frames.size - MAX_GOLDEN_FRAMES)
        drop.forEach { frames.remove(it.id) }
    }

    private fun load() {
        if (loaded) return
        loaded = true
        val f = storeFile ?: return
        val raw = runCatching { if (f.isFile) f.readText() else "" }.getOrDefault("")
        if (raw.isBlank()) return
        val arr = runCatching { JSONObject(raw).optJSONArray("frames") }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val gf = arr.optJSONObject(i)?.let { GoldenFrame.fromJson(it) } ?: continue
            frames[gf.id] = gf
        }
    }

    private fun save() {
        val f = storeFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val arr = JSONArray()
            frames.values.forEach { arr.put(it.toJson()) }
            val body = JSONObject().put("v", 1).put("frames", arr).toString()
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(f)) {
                f.writeText(body)
                tmp.delete()
            }
        }
    }

    companion object {
        const val DEFAULT_DRIFT_THRESHOLD = 0.18
        const val FINGERPRINT_BINS = 16
        const val MAX_GOLDEN_FRAMES = 120
        const val FILE_NAME = "visual_golden_frames.json"

        fun defaultFile(filesDir: File): File = File(File(filesDir, "qa"), FILE_NAME)
    }
}
