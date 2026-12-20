package com.suarez.coder.vps

import com.suarez.coder.cost.FreeTierPoolRouter
import java.util.Locale

/**
 * Free Tier Modu havuzunu iş tanımından çözer (P22a).
 *
 * Kaynaklar: `freeTierPool` girdileri; AMD Token Lab olarak tanınan model bağlamaları (`modelBindings`);
 * AMD Token Lab model öneki taşıyan üst düzey `model`. AMD Token Lab uçları ücretsiz havuza girer.
 * Ücretli sağlayıcılar havuzdan çıkarılır ve hiçbir zaman kullanılmaz.
 *
 * Havuz boş kalırsa [Resolution.endpoints] boştur ve çağıran işi başlamadan durdurur (fail-closed).
 * Bu sınıf saf JVM'dir; ağ çağrısı ve diske yazma yoktur.
 */
object FreeTierEndpointResolver {
    const val AMD_PROVIDER = "AMD_TOKENLAB"
    const val AMD_DEFAULT_BASE_URL = VpsJobSpec.AMD_TOKENLAB_DEFAULT_BASE_URL

    private const val DERIVED_RPM_LIMIT = 40
    private const val DERIVED_TPM_LIMIT = 60_000

    private val MODEL_PREFIX = Regex("^(amd[-_]tokenlab|tokenlab)/", RegexOption.IGNORE_CASE)

    /**
     * [endpoints] yalnızca izinli, etkin ve anahtarı olan uçları içerir.
     * [droppedPaid] havuzdan çıkarılan ücretli/izinsiz sağlayıcıları, [skipped] atlanan uçların nedenlerini listeler.
     */
    data class Resolution(
        val endpoints: List<VpsFreePoolEndpoint>,
        val droppedPaid: List<String>,
        val skipped: List<String>,
    ) {
        /** Hiç ücretsiz uç kalmadığında gösterilen mesaj. Core yönlendiricinin ilk cümlesiyle aynı kalır. */
        fun noEndpointMessage(): String =
            buildString {
                append("Free Tier Modu: geçerli ücretsiz uç nokta yapılandırılmadı; ")
                append("NVIDIA NIM, AMD Token Lab, Gemini Free, OpenRouter :free, Qwen veya CUSTOM_FREE ekleyin.")
                if (droppedPaid.isNotEmpty()) {
                    append(" Reddedilen ücretli sağlayıcılar: ").append(droppedPaid.joinToString(", ")).append(".")
                }
                if (skipped.isNotEmpty()) {
                    append(" Atlanan uçlar: ").append(skipped.joinToString("; ")).append(".")
                }
            }
    }

    /** Sağlayıcı metninin AMD Token Lab olup olmadığını döner. Boş sağlayıcıda model önekine ve profil adına bakar. */
    fun isAmdTokenLab(
        provider: String,
        model: String,
        profileId: String = "",
    ): Boolean {
        val p = normalizeKey(provider)
        if (p.isNotEmpty()) return p == "amd" || p.startsWith("amd_") || p.startsWith("tokenlab")
        if (MODEL_PREFIX.containsMatchIn(model.trim())) return true
        val id = normalizeKey(profileId)
        return id == "amd" || id.startsWith("amd_") || id.startsWith("tokenlab")
    }

    /** `amd_tokenlab/…`, `amd-tokenlab/…`, `tokenlab/…` öneklerini model kimliğinden söker. */
    fun stripAmdModelPrefix(model: String): String = model.trim().replace(MODEL_PREFIX, "").trim()

    fun resolve(spec: VpsJobSpec): Resolution {
        val endpoints = LinkedHashMap<String, VpsFreePoolEndpoint>()
        val droppedPaid = ArrayList<String>()
        val skipped = ArrayList<String>()

        for (raw in spec.freeTierPool) {
            val ep = normalizeExplicit(raw)
            if (!FreeTierPoolRouter.isAllowedInFreeTier(ep.provider, ep.model, ep.verifiedFreeTier)) {
                droppedPaid += "${ep.provider.ifBlank { "?" }}/${ep.model.ifBlank { "?" }}"
                continue
            }
            if (!ep.enabled) {
                skipped += "${ep.id}: devre dışı"
                continue
            }
            if (ep.provider == AMD_PROVIDER && ep.model.isBlank()) {
                skipped += "${ep.id}: AMD Token Lab model adı boş"
                continue
            }
            endpoints.putIfAbsent(ep.id, ep)
        }

        for (b in spec.bindings) {
            if (!isAmdTokenLab(b.provider, b.model)) continue
            val model = stripAmdModelPrefix(b.model)
            val id = "amd-binding-${b.role.trim().ifBlank { "role" }.lowercase(Locale.ROOT)}"
            when {
                model.isBlank() -> skipped += "$id: AMD Token Lab model adı boş"
                b.apiKey.isBlank() -> skipped += "$id: AMD Token Lab API anahtarı yok"
                endpoints.values.any { it.provider == AMD_PROVIDER && it.model == model && it.apiKey == b.apiKey } -> Unit
                else ->
                    endpoints.putIfAbsent(
                        id,
                        derivedAmd(id = id, model = model, baseUrl = b.baseUrl, apiKey = b.apiKey),
                    )
            }
        }

        // Üst düzey model AMD ise ve bağlama yoluyla AMD uç çıkmadıysa üst düzey anahtarı kullan.
        if (isAmdTokenLab("", spec.model) && endpoints.values.none { it.provider == AMD_PROVIDER }) {
            val model = stripAmdModelPrefix(spec.model)
            when {
                model.isBlank() -> skipped += "amd-top-level: AMD Token Lab model adı boş"
                spec.apiKey.isBlank() -> skipped += "amd-top-level: AMD Token Lab API anahtarı yok"
                else ->
                    endpoints.putIfAbsent(
                        "amd-top-level",
                        derivedAmd(id = "amd-top-level", model = model, baseUrl = spec.baseUrl, apiKey = spec.apiKey),
                    )
            }
        }

        return Resolution(
            endpoints = endpoints.values.toList(),
            droppedPaid = droppedPaid,
            skipped = skipped,
        )
    }

    /** Açık havuz girdisi: AMD takma adlarını ([isAmdTokenLab]) kanonik `AMD_TOKENLAB` sağlayıcısına çevirir. */
    private fun normalizeExplicit(ep: VpsFreePoolEndpoint): VpsFreePoolEndpoint {
        if (!isAmdTokenLab(ep.provider, ep.model, ep.id)) return ep
        return ep.copy(
            provider = AMD_PROVIDER,
            model = stripAmdModelPrefix(ep.model),
            baseUrl = ep.baseUrl.ifBlank { AMD_DEFAULT_BASE_URL },
        )
    }

    private fun derivedAmd(
        id: String,
        model: String,
        baseUrl: String,
        apiKey: String,
    ): VpsFreePoolEndpoint =
        VpsFreePoolEndpoint(
            id = id,
            label = "AMD Token Lab",
            provider = AMD_PROVIDER,
            model = model,
            baseUrl = baseUrl.trim().trimEnd('/').ifBlank { AMD_DEFAULT_BASE_URL },
            apiKey = apiKey,
            rpmLimit = DERIVED_RPM_LIMIT,
            tpmLimit = DERIVED_TPM_LIMIT,
            priority = 0,
            enabled = true,
        )

    private fun normalizeKey(raw: String): String = raw.trim().lowercase(Locale.ROOT).replace('-', '_')
}
