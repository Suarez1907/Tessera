package com.suarez.coder.vps

import org.json.JSONArray
import org.json.JSONObject

/**
 * Tek rol bağlaması (`PersistentVpsRunnerClient.ModelBindingPayload` ile birebir aynı tel sözleşmesi).
 * [apiKey] yalnızca bellekte tutulur; iş sonunda `wipeSecrets()` ile temizlenir, diske asla yazılmaz.
 */
data class VpsModelBinding(
    val role: String,
    val provider: String = "",
    val model: String = "",
    val baseUrl: String = "",
    var apiKey: String = "",
    val locked: Boolean = false,
)

/**
 * `POST /v2/jobs` gövdesinin normalize edilmiş hali.
 * Kırmızı çizgiler sabittir: [allowAutoMerge] her zaman false, [blockMain] her zaman true.
 */
data class VpsJobSpec(
    val repo: String,
    val baseBranch: String,
    val newBranch: String,
    val prompt: String,
    val bindings: List<VpsModelBinding> = emptyList(),
    var githubToken: String = "",
    var apiKey: String = "",
    val baseUrl: String = "",
    val model: String = "",
    val lockedArchitectModel: String = "",
) {
    val allowAutoMerge: Boolean get() = false
    val blockMain: Boolean get() = true

    /** finally bloğunda çağrılır: tüm API/GitHub token'larını bellekten siler. */
    fun wipeSecrets() {
        githubToken = ""
        apiKey = ""
        bindings.forEach { it.apiKey = "" }
    }

    companion object {
        /**
         * İstek gövdesinde `githubToken` / `ghToken` boşsa ortam değişkenlerinden
         * (`GITHUB_TOKEN`, ardından `GH_TOKEN`) fallback okur.
         */
        fun resolveGithubToken(
            rawToken: String = "",
            envProvider: (String) -> String? = System::getenv,
        ): String = rawToken.trim().ifBlank {
            envProvider("GITHUB_TOKEN")?.trim().orEmpty().ifBlank {
                envProvider("GH_TOKEN")?.trim().orEmpty()
            }
        }

        /** `modelBindings` hem JSONArray hem JSONObject (role -> binding) kabul edilir. */
        fun fromJson(
            o: JSONObject,
            jobId: String,
            envProvider: (String) -> String? = System::getenv,
        ): VpsJobSpec {
            val bindings = ArrayList<VpsModelBinding>()
            when (val raw = o.opt("modelBindings")) {
                is JSONArray -> for (i in 0 until raw.length()) {
                    val b = raw.optJSONObject(i) ?: continue
                    bindings += bindingFrom(b.optString("role"), b)
                }
                is JSONObject -> for (role in raw.keys()) {
                    val b = raw.optJSONObject(role) ?: continue
                    bindings += bindingFrom(role, b)
                }
            }
            val redLines = o.optJSONObject("redLines") ?: JSONObject()
            val base = o.optString("baseBranch").trim()
            val newBr = o.optString("newBranch").ifBlank { o.optString("branch") }.trim()
                .ifBlank { "feat/vps-${jobId.removePrefix("job-").take(12)}" }
            val rawGithubToken = o.optString("githubToken").trim()
                .ifBlank { o.optString("ghToken").trim() }
            return VpsJobSpec(
                repo = o.optString("repo").trim(),
                baseBranch = base,
                newBranch = newBr,
                prompt = o.optString("prompt"),
                bindings = bindings,
                githubToken = resolveGithubToken(rawGithubToken, envProvider),
                apiKey = o.optString("apiKey"),
                baseUrl = o.optString("baseUrl").trim().trimEnd('/'),
                model = o.optString("model").trim(),
                lockedArchitectModel = redLines.optString("lockedArchitectModel").trim(),
            )
        }

        private fun bindingFrom(role: String, b: JSONObject): VpsModelBinding = VpsModelBinding(
            role = role.trim().lowercase(),
            provider = b.optString("provider").trim().lowercase(),
            model = b.optString("model").trim(),
            baseUrl = b.optString("baseUrl").trim().trimEnd('/'),
            apiKey = b.optString("apiKey"),
            locked = b.optBoolean("locked", false),
        )
    }
}

/** Sunucunun iş başına çağırdığı motor sözleşmesi (testlerde sahte motor takılabilir). */
interface VpsJobEngine {
    suspend fun run(ctx: VpsJobContext)
}
