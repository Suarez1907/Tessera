package com.suarez.coder.llm

import com.suarez.coder.data.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * AWS Bedrock kontrol düzlemi kataloğu.
 *
 * `GET /foundation-models` ve `GET /inference-profiles` yanıtlarını metin modellerine indirger.
 * Uç noktalardan biri düşerse diğeri ve çağıranın Mantle listesi ayakta kalır.
 */
object BedrockModelCatalog {

    const val DEFAULT_REGION = "us-east-1"
    const val MAX_INFERENCE_PROFILE_PAGES = 5
    const val INFERENCE_PROFILE_PAGE_SIZE = 100

    private val REGION_PATTERN = Regex("""^[a-z]{2}(?:-gov)?-[a-z0-9-]+-\d+$""")

    data class Discovery(
        val foundationModelIds: List<String>,
        val inferenceProfileIds: List<String>,
    )

    data class InferenceProfilesPage(
        val ids: List<String>,
        val nextToken: String?,
    )

    /**
     * Mantle adresindeki `bedrock-mantle.<region>` / `bedrock-runtime.<region>` parçasından bölge okur.
     * Argüman zaten bir bölge koduysa (`eu-west-1`) onu kullanır; aksi halde [fallbackRegion] (varsayılan `us-east-1`).
     */
    fun resolveRegion(awsBedrockBaseUrl: String, fallbackRegion: String = DEFAULT_REGION): String {
        val fallback = sanitizeRegionOrNull(fallbackRegion) ?: DEFAULT_REGION
        sanitizeRegionOrNull(awsBedrockBaseUrl)?.let { return it }
        val extracted = RoleBindingResolver.extractBedrockRegion(awsBedrockBaseUrl, fallback)
        return sanitizeRegionOrNull(extracted) ?: fallback
    }

    fun controlPlaneRoot(region: String): String =
        "https://bedrock.${resolveRegion(region)}.amazonaws.com"

    fun foundationModelsUrl(controlPlaneBase: String): String =
        controlPlaneBase.trimEnd('/') + "/foundation-models"

    fun inferenceProfilesUrl(controlPlaneBase: String, nextToken: String?): String {
        val builder = (controlPlaneBase.trimEnd('/') + "/inference-profiles")
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("maxResults", INFERENCE_PROFILE_PAGE_SIZE.toString())
        if (!nextToken.isNullOrBlank()) builder.addQueryParameter("nextToken", nextToken)
        return builder.build().toString()
    }

    /**
     * `modelSummaries` içinden `modelLifecycle.status != LEGACY` ve `outputModalities` içinde `TEXT` olan `modelId` değerleri.
     */
    fun parseFoundationModels(body: String): List<String> {
        val arr = JSONObject(body).optJSONArray("modelSummaries") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val summary = arr.optJSONObject(i) ?: continue
                val status = summary.optJSONObject("modelLifecycle")?.optString("status").orEmpty()
                if (status.equals("LEGACY", ignoreCase = true)) continue
                if (!containsTextModality(summary.optJSONArray("outputModalities"))) continue
                val id = summary.optString("modelId").trim()
                if (id.isNotBlank()) add(id)
            }
        }.distinct()
    }

    /**
     * Tek sayfalık `inferenceProfileSummaries` içinden `status == ACTIVE` olan `inferenceProfileId` değerleri ve `nextToken`.
     */
    fun parseInferenceProfilesPage(body: String): InferenceProfilesPage {
        val root = JSONObject(body)
        val arr = root.optJSONArray("inferenceProfileSummaries")
        val ids = buildList {
            if (arr == null) return@buildList
            for (i in 0 until arr.length()) {
                val summary = arr.optJSONObject(i) ?: continue
                if (!summary.optString("status").equals("ACTIVE", ignoreCase = true)) continue
                val id = summary.optString("inferenceProfileId").trim()
                if (id.isNotBlank()) add(id)
            }
        }
        val next = root.optString("nextToken").trim().ifBlank { null }
        return InferenceProfilesPage(ids, next)
    }

    /**
     * Foundation-model ve inference-profile listelerini çeker. Anahtar boşsa veya bir uç nokta hata verirse
     * o kaynak boş döner; diğer kaynak korunur.
     */
    suspend fun fetch(
        region: String,
        apiKey: String,
        controlPlaneBase: String = controlPlaneRoot(region),
        get: suspend (url: String, apiKey: String) -> String = ::httpGet,
    ): Discovery = withContext(Dispatchers.IO) {
        val bearer = CredentialPoolManager.pickKey(Provider.AWS_BEDROCK, apiKey).ifBlank { apiKey.trim() }
        if (bearer.isBlank()) return@withContext Discovery(emptyList(), emptyList())
        val base = controlPlaneBase.trim().ifBlank { controlPlaneRoot(region) }
        val foundation = runCatching {
            parseFoundationModels(get(foundationModelsUrl(base), bearer))
        }.getOrElse { e ->
            if (e is CancellationException) throw e
            emptyList()
        }
        val profiles = collectInferenceProfiles(base, bearer, get)
        Discovery(foundation, profiles)
    }

    suspend fun collectInferenceProfiles(
        controlPlaneBase: String,
        apiKey: String,
        get: suspend (url: String, apiKey: String) -> String,
        maxPages: Int = MAX_INFERENCE_PROFILE_PAGES,
    ): List<String> {
        val ids = ArrayList<String>()
        var nextToken: String? = null
        val seenTokens = HashSet<String>()
        val pageLimit = maxPages.coerceIn(1, MAX_INFERENCE_PROFILE_PAGES)
        for (page in 0 until pageLimit) {
            val body = try {
                get(inferenceProfilesUrl(controlPlaneBase, nextToken), apiKey)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                break
            }
            val parsed = try {
                parseInferenceProfilesPage(body)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                break
            }
            ids += parsed.ids
            val token = parsed.nextToken?.trim().orEmpty()
            if (token.isEmpty() || !seenTokens.add(token)) break
            nextToken = token
        }
        return ids.map { it.trim() }.filter { it.isNotBlank() }.distinct()
    }

    /** Kırpar, boşları atar ve ilk görülen sırayı koruyarak tekilleştirir. */
    fun merge(vararg groups: List<String>): List<String> =
        groups.asSequence()
            .flatten()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .toList()

    private fun containsTextModality(modalities: JSONArray?): Boolean {
        if (modalities == null) return false
        for (i in 0 until modalities.length()) {
            if (modalities.optString(i).equals("TEXT", ignoreCase = true)) return true
        }
        return false
    }

    private fun sanitizeRegionOrNull(raw: String): String? {
        val cleaned = raw.trim().lowercase()
        return cleaned.takeIf { REGION_PATTERN.matches(it) }
    }

    private suspend fun httpGet(url: String, apiKey: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .get()
            .build()
        val response = Http.execute(request)
        if (response.code !in 200..299) {
            throw IOException("Bedrock catalog HTTP ${response.code}")
        }
        return response.body
    }
}
