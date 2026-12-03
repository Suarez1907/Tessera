package com.suarez.coder.data

import com.suarez.coder.llm.ModelRef
import org.json.JSONObject

/**
 * Uygulama içindeki bağımsız ajan rolleri.
 * Her rol kendi API sağlayıcısını, modelini, efor seviyesini ve sert kilidini taşıyabilir.
 */
enum class AgentRole(
    val id: String,
    val label: String,
    val description: String,
    val defaultLocked: Boolean = false,
) {
    ARCHITECT("architect", "Mimar", "Salt-okunur mimari planlama ve yükseltme rehberliği", defaultLocked = true),
    IMPLEMENTER("implementer", "Uygulayıcı", "Kod düzenleme, SEARCH/REPLACE ve yama uygulaması", defaultLocked = false),
    AGENT("agent", "Genel Ajan / Sohbet", "Tek-model sohbet ve doğrudan araç döngüsü", defaultLocked = false),
    PLANNER("planner", "Planlayıcı", "Orkestratör ve DAG görev bölme planlaması", defaultLocked = false),
    VERIFIER("verifier", "Doğrulayıcı / Critic", "Plan eleştirmeni, öz-denetim ve çapraz diff incelemesi", defaultLocked = false),
    EVOLUTION("evolution", "Evrim", "Öz-evrim sentezi ve oturum sonrası öğrenme", defaultLocked = false);

    companion object {
        fun fromId(raw: String?): AgentRole? {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return when (clean) {
                "architect" -> ARCHITECT
                "implementer", "editor" -> IMPLEMENTER
                "agent", "single", "chat" -> AGENT
                "planner" -> PLANNER
                "verifier", "critic", "reviewer", "review" -> VERIFIER
                "evolution", "evo" -> EVOLUTION
                else -> entries.firstOrNull { it.name.equals(clean, ignoreCase = true) || it.id == clean }
            }
        }
    }
}

/**
 * Bir rol veya bot slotu için bağımsız API sağlayıcısı, model ve sert kilit tanımı.
 */
data class RoleEndpointBinding(
    val provider: Provider,
    val modelId: String,
    val effortOverride: String? = null,
    val locked: Boolean = false,
) {
    fun normalized(): RoleEndpointBinding = copy(
        modelId = modelId.trim(),
        effortOverride = effortOverride?.trim()?.lowercase()?.takeIf { it.isNotBlank() && it != "auto" },
    )

    fun toModelRef(): ModelRef? {
        val clean = modelId.trim()
        return if (clean.isBlank()) null else ModelRef(provider, clean)
    }

    fun badgeLabel(): String = buildString {
        append(provider.label)
        append(if (locked) " • Kilitli" else " • Açık")
    }

    fun toJson(): JSONObject = JSONObject()
        .put("provider", provider.name)
        .put("modelId", modelId.trim())
        .put("locked", locked)
        .apply {
            effortOverride?.trim()?.takeIf { it.isNotBlank() }?.let { put("effortOverride", it) }
        }

    companion object {
        fun fromJson(obj: JSONObject?): RoleEndpointBinding? {
            if (obj == null) return null
            val provRaw = obj.optString("provider").trim()
            val provider = Provider.entries.firstOrNull { it.name.equals(provRaw, ignoreCase = true) } ?: return null
            val modelId = obj.optString("modelId").ifBlank { obj.optString("model") }.trim()
            val effort = obj.optString("effortOverride").trim().ifBlank { null }
            val locked = obj.optBoolean("locked", false)
            return RoleEndpointBinding(
                provider = provider,
                modelId = modelId,
                effortOverride = effort,
                locked = locked,
            ).normalized()
        }
    }
}

/**
 * Tüm roller için kalıcı API + Model + Kilit matrisi.
 */
data class RoleRoutingMatrix(
    val bindings: Map<AgentRole, RoleEndpointBinding> = emptyMap(),
) {
    fun bindingFor(role: AgentRole): RoleEndpointBinding? = bindings[role]

    fun isLocked(role: AgentRole): Boolean = bindings[role]?.locked ?: role.defaultLocked

    fun withBinding(role: AgentRole, binding: RoleEndpointBinding?): RoleRoutingMatrix {
        val next = LinkedHashMap(bindings)
        if (binding == null) next.remove(role) else next[role] = binding.normalized()
        return RoleRoutingMatrix(next)
    }

    fun toJson(): String {
        val root = JSONObject()
        bindings.forEach { (role, binding) ->
            root.put(role.name, binding.toJson())
        }
        return root.toString()
    }

    companion object {
        fun fromJson(raw: String?): RoleRoutingMatrix {
            if (raw.isNullOrBlank()) return RoleRoutingMatrix()
            return runCatching {
                val root = JSONObject(raw)
                val map = LinkedHashMap<AgentRole, RoleEndpointBinding>()
                for (role in AgentRole.entries) {
                    val obj = root.optJSONObject(role.name) ?: root.optJSONObject(role.id) ?: continue
                    val parsed = RoleEndpointBinding.fromJson(obj) ?: continue
                    map[role] = parsed
                }
                RoleRoutingMatrix(map)
            }.getOrDefault(RoleRoutingMatrix())
        }
    }
}
