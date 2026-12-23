package com.suarez.coder.council

import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.Provider
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.llm.Usage
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round

/**
 * Single configurable seat on the Konsey council (2 to 6 member seats + 1 Chairman).
 */
data class KonseySeat(
    val id: String,
    val modelRef: ModelRef,
    val displayName: String,
    val avatarColorHex: Long,
    val lens: String = "",
) {
    fun shortLabel(): String = displayName.trim().ifBlank { modelRef.model.substringAfterLast('/') }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("modelKey", modelRef.key)
        .put("displayName", displayName)
        .put("avatarColorHex", avatarColorHex)
        .put("lens", lens)

    companion object {
        val DEFAULT_AVATAR_COLORS: List<Long> = listOf(
            0xFF1D6BFFL, // Cobalt blue
            0xFF7C3AEDL, // Iris violet
            0xFF0F9D76L, // Emerald green
            0xFFE57936L, // Amber terracotta
            0xFFD9468FL, // Rose magenta
            0xFF0EA5E9L, // Sky azure
        )

        val DEFAULT_LENSES: List<String> = listOf(
            "Mimar",
            "Risk / Şüpheci",
            "Ürün / UX",
            "Maliyet / FinOps",
            "Vizyoner",
            "Performans / Ölçek",
        )

        fun fromJson(obj: JSONObject?): KonseySeat? {
            if (obj == null) return null
            val modelKey = obj.optString("modelKey", "").trim()
            val ref = ModelRef.parse(modelKey) ?: return null
            val rawId = obj.optString("id", "").trim()
            val cleanName = obj.optString("displayName", "").trim().ifBlank { ref.model.substringAfterLast('/') }
            val color = obj.optLong("avatarColorHex", DEFAULT_AVATAR_COLORS.first())
            val lens = obj.optString("lens", "").trim()
            return KonseySeat(
                id = rawId.ifBlank { "seat-${ref.key}" },
                modelRef = ref,
                displayName = cleanName,
                avatarColorHex = color,
                lens = lens,
            )
        }
    }
}

/**
 * Configurable council roster (2–6 member seats + 1 Chairman).
 */
data class KonseyConfig(
    val seats: List<KonseySeat>,
    val chairman: ModelRef,
    val chairmanDisplayName: String = "",
    val debateRounds: Int = DEFAULT_DEBATE_ROUNDS,
    /**
     * Optional spend ceiling for one debate, in USD. Once the summed call cost reaches it, no new seat or peer-ranking
     * call starts; the chairman still writes the verdict from what exists. Null (the default) means no ceiling.
     */
    val maxCostUsd: Double? = null,
) {
    fun chairmanLabel(): String = chairmanDisplayName.trim().ifBlank { chairman.model.substringAfterLast('/') }

    /**
     * Normalizes seat IDs, strips blank models, and enforces 2..6 member seats while keeping
     * existing valid seats intact.
     */
    fun sanitized(): KonseyConfig {
        val seenIds = HashSet<String>()
        val cleaned = ArrayList<KonseySeat>(MAX_SEATS)
        val fallbackDefaults = defaultSeats()
        seats.forEachIndexed { idx, raw ->
            val model = raw.modelRef.model.trim()
            if (model.isBlank()) return@forEachIndexed
            val ref = raw.modelRef.copy(model = model)
            var candidateId = raw.id.trim().ifBlank { "seat-${idx + 1}" }
            if (!seenIds.add(candidateId)) {
                var suffix = 2
                while (!seenIds.add("$candidateId-$suffix")) suffix++
                candidateId = "$candidateId-$suffix"
            }
            val color = if (raw.avatarColorHex == 0L) {
                KonseySeat.DEFAULT_AVATAR_COLORS[cleaned.size % KonseySeat.DEFAULT_AVATAR_COLORS.size]
            } else {
                raw.avatarColorHex
            }
            cleaned += raw.copy(
                id = candidateId,
                modelRef = ref,
                displayName = raw.displayName.trim().ifBlank { ref.model.substringAfterLast('/') },
                avatarColorHex = color,
                lens = raw.lens.trim(),
            )
            if (cleaned.size >= MAX_SEATS) return@forEachIndexed
        }
        val existingModelKeys = cleaned.mapTo(HashSet()) { it.modelRef.key }
        var fallbackIdx = 0
        while (cleaned.size < MIN_SEATS && fallbackIdx < fallbackDefaults.size) {
            val candidate = fallbackDefaults[fallbackIdx++]
            if (candidate.modelRef.key !in existingModelKeys || fallbackDefaults.all { it.modelRef.key in existingModelKeys }) {
                var candidateId = candidate.id
                if (!seenIds.add(candidateId)) {
                    var suffix = 2
                    while (!seenIds.add("$candidateId-$suffix")) suffix++
                    candidateId = "$candidateId-$suffix"
                }
                cleaned += candidate.copy(
                    id = candidateId,
                    avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[cleaned.size % KonseySeat.DEFAULT_AVATAR_COLORS.size],
                )
                existingModelKeys += candidate.modelRef.key
            }
        }
        val cleanChairmanModel = chairman.model.trim().ifBlank { DEFAULT_CHAIRMAN.model }
        val cleanChairman = chairman.copy(model = cleanChairmanModel)
        val chairName = chairmanDisplayName.trim().ifBlank { cleanChairman.model.substringAfterLast('/') }
        val clampedRounds = debateRounds.coerceIn(MIN_DEBATE_ROUNDS, MAX_DEBATE_ROUNDS)
        return KonseyConfig(
            seats = cleaned.take(MAX_SEATS),
            chairman = cleanChairman,
            chairmanDisplayName = chairName,
            debateRounds = clampedRounds,
            maxCostUsd = maxCostUsd?.takeIf { it.isFinite() && it > 0.0 },
        )
    }

    fun toJson(): String {
        val safe = sanitized()
        val arr = JSONArray()
        safe.seats.forEach { arr.put(it.toJson()) }
        return JSONObject()
            .put("seats", arr)
            .put("chairman", safe.chairman.key)
            .put("chairmanDisplayName", safe.chairmanDisplayName)
            .put("debateRounds", safe.debateRounds)
            .toString()
    }

    companion object {
        const val MIN_SEATS = 2
        const val MAX_SEATS = 6
        const val DEFAULT_SEAT_COUNT = 5
        const val MIN_DEBATE_ROUNDS = 1
        const val MAX_DEBATE_ROUNDS = 10
        const val DEFAULT_DEBATE_ROUNDS = 2

        val DEFAULT_CHAIRMAN = ModelRef(Provider.GEMINI, "gemini-4-neon")

        fun defaultSeats(): List<KonseySeat> = listOf(
            KonseySeat(
                id = "seat-1",
                modelRef = ModelRef(Provider.AWS_BEDROCK, "global.amazon.ergo-1.0"),
                displayName = "Ergo 1.0",
                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[0],
                lens = KonseySeat.DEFAULT_LENSES[0],
            ),
            KonseySeat(
                id = "seat-2",
                modelRef = ModelRef(Provider.QWEN, "qwen4-max"),
                displayName = "Qwen 4 Max",
                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[1],
                lens = KonseySeat.DEFAULT_LENSES[1],
            ),
            KonseySeat(
                id = "seat-3",
                modelRef = ModelRef(Provider.NVIDIA_NIM, "nemotron-3-ultra-550b"),
                displayName = "Nemotron 3 Ultra",
                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[2],
                lens = KonseySeat.DEFAULT_LENSES[2],
            ),
            KonseySeat(
                id = "seat-4",
                modelRef = ModelRef(Provider.AWS_BEDROCK, "amazon.nova-pro-v1:0"),
                displayName = "Nova Pro",
                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[3],
                lens = KonseySeat.DEFAULT_LENSES[3],
            ),
            KonseySeat(
                id = "seat-5",
                modelRef = ModelRef(Provider.GEMINI, "gemini-4-hydrogen"),
                displayName = "Gemini 4 Hydrogen",
                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[4],
                lens = KonseySeat.DEFAULT_LENSES[4],
            ),
        )

        fun defaultConfig(): KonseyConfig = KonseyConfig(
            seats = defaultSeats(),
            chairman = DEFAULT_CHAIRMAN,
            chairmanDisplayName = "gemini-4-neon",
        )

        private val CHAIRMAN_PROVIDER_ORDER = listOf(
            Provider.GEMINI,
            Provider.ANTHROPIC,
            Provider.AZURE_AI,
            Provider.AWS_BEDROCK,
            Provider.OPENROUTER,
            Provider.QWEN,
            Provider.DEEPSEEK,
            Provider.NVIDIA_NIM,
            Provider.AMD_TOKENLAB,
        )

        private val SEAT_PROVIDER_ORDER = listOf(
            Provider.AWS_BEDROCK,
            Provider.QWEN,
            Provider.NVIDIA_NIM,
            Provider.AMD_TOKENLAB,
            Provider.GEMINI,
            Provider.AZURE_AI,
            Provider.OPENROUTER,
            Provider.ANTHROPIC,
            Provider.DEEPSEEK,
        )

        private val PREFERRED_MODELS_BY_PROVIDER: Map<Provider, List<String>> = mapOf(
            Provider.AWS_BEDROCK to listOf("global.amazon.ergo-1.0", "amazon.nova-pro-v1:0", "anthropic.claude-sonnet-4-6"),
            Provider.QWEN to listOf("qwen4-max", "qwen3-coder-plus", "qwen3-max"),
            Provider.NVIDIA_NIM to listOf("nemotron-3-ultra-550b", "nvidia/llama-3.3-nemotron-super-49b-v1.5", "nvidia/llama-3.1-nemotron-ultra-253b-v1"),
            Provider.AMD_TOKENLAB to listOf("DeepSeek-V4.1-Flash", "Gemma-4-31B-IT"),
            Provider.GEMINI to listOf("gemini-4-hydrogen", "gemini-4-neon", "gemini-3.8-flash", "gemini-2.5-pro"),
            Provider.AZURE_AI to listOf("gpt-5.4", "gpt-5.4-pro", "o3", "DeepSeek-R1"),
            Provider.OPENROUTER to listOf("anthropic/claude-sonnet-5.6", "openai/gpt-5.4", "deepseek/deepseek-v4-pro"),
            Provider.ANTHROPIC to ModelPresetRegistry.ANTHROPIC_CURATED_MODELS,
            Provider.DEEPSEEK to listOf("deepseek-reasoner", "deepseek-chat"),
        )

        private fun friendlyModelName(modelId: String): String {
            val bare = modelId.substringAfterLast('/')
            return when {
                bare.contains("ergo-1.0", ignoreCase = true) -> "Ergo 1.0"
                bare.equals("qwen4-max", ignoreCase = true) -> "Qwen 4 Max"
                bare.contains("nemotron-3-ultra-550b", ignoreCase = true) -> "Nemotron 3 Ultra"
                bare.contains("nova-pro", ignoreCase = true) -> "Nova Pro"
                bare.equals("gemini-4-hydrogen", ignoreCase = true) -> "Gemini 4 Hydrogen"
                bare.equals("gemini-4-neon", ignoreCase = true) -> "Gemini 4 Neon"
                bare.equals("deepseek-v4.1-flash", ignoreCase = true) -> "DeepSeek V4.1 Flash"
                bare.equals("gemma-4-31b-it", ignoreCase = true) -> "Gemma 4 31B IT"
                else -> bare.take(28)
            }
        }

        /**
         * Seeds up to 5 member seats + 1 Chairman from the user's actually configured providers/models.
         * Falls back to [defaultConfig] when no providers are configured yet.
         */
        fun autoSeed(configuredModelsByProvider: Map<Provider, List<String>>): KonseyConfig {
            val cleanMap = configuredModelsByProvider
                .mapValues { (_, models) -> models.map { it.trim() }.filter { it.isNotBlank() }.distinct() }
                .filterValues { it.isNotEmpty() }
            if (cleanMap.isEmpty()) return defaultConfig()

            val chairmanProvider = CHAIRMAN_PROVIDER_ORDER.firstOrNull { it in cleanMap } ?: cleanMap.keys.first()
            val chairmanCandidates = cleanMap[chairmanProvider].orEmpty()
            val chairmanModel = when (chairmanProvider) {
                Provider.GEMINI -> chairmanCandidates.firstOrNull { it.equals("gemini-4-neon", ignoreCase = true) }
                    ?: chairmanCandidates.first()
                else -> {
                    val prefs = PREFERRED_MODELS_BY_PROVIDER[chairmanProvider].orEmpty()
                    prefs.firstOrNull { p -> chairmanCandidates.any { it.equals(p, ignoreCase = true) } }
                        ?.let { match -> chairmanCandidates.first { it.equals(match, ignoreCase = true) } }
                        ?: chairmanCandidates.first()
                }
            }
            val chairmanRef = ModelRef(chairmanProvider, chairmanModel)

            val orderedPerProvider = LinkedHashMap<Provider, MutableList<String>>()
            for (p in SEAT_PROVIDER_ORDER) {
                val raw = cleanMap[p] ?: continue
                val prefs = PREFERRED_MODELS_BY_PROVIDER[p].orEmpty()
                val sorted = LinkedHashSet<String>()
                for (pref in prefs) {
                    raw.firstOrNull { it.equals(pref, ignoreCase = true) }?.let { sorted += it }
                }
                sorted.addAll(raw)
                orderedPerProvider[p] = sorted.toMutableList()
            }

            val pickedRefs = ArrayList<ModelRef>(DEFAULT_SEAT_COUNT)
            val seenKeys = HashSet<String>()

            // Pass 1: pick 1 primary model per distinct configured provider.
            for ((provider, models) in orderedPerProvider) {
                if (pickedRefs.size >= DEFAULT_SEAT_COUNT) break
                val chosen = models.firstOrNull { m ->
                    val ref = ModelRef(provider, m)
                    ref.key !in seenKeys && !(provider == Provider.GEMINI && m.equals(chairmanModel, ignoreCase = true) && models.size > 1)
                } ?: models.firstOrNull()
                if (chosen != null) {
                    val ref = ModelRef(provider, chosen)
                    if (seenKeys.add(ref.key)) {
                        pickedRefs += ref
                        models.remove(chosen)
                    }
                }
            }

            // Pass 2: fill remaining seats up to 5 with diverse secondary models from configured providers.
            var progress = true
            while (pickedRefs.size < DEFAULT_SEAT_COUNT && progress) {
                progress = false
                for ((provider, models) in orderedPerProvider) {
                    if (pickedRefs.size >= DEFAULT_SEAT_COUNT) break
                    val next = models.firstOrNull { m -> ModelRef(provider, m).key !in seenKeys } ?: continue
                    val ref = ModelRef(provider, next)
                    if (seenKeys.add(ref.key)) {
                        pickedRefs += ref
                        models.remove(next)
                        progress = true
                    }
                }
            }

            // Guarantee at least MIN_SEATS (2) even if the user only configured 1 provider with 1 model.
            if (pickedRefs.size < MIN_SEATS) {
                val fallback = defaultSeats()
                var idx = 0
                while (pickedRefs.size < MIN_SEATS && idx < fallback.size) {
                    val ref = fallback[idx++].modelRef
                    if (seenKeys.add(ref.key)) {
                        pickedRefs += ref
                    }
                }
            }

            val seats = pickedRefs.take(DEFAULT_SEAT_COUNT).mapIndexed { idx, ref ->
                KonseySeat(
                    id = "seat-${idx + 1}",
                    modelRef = ref,
                    displayName = friendlyModelName(ref.model),
                    avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[idx % KonseySeat.DEFAULT_AVATAR_COLORS.size],
                    lens = KonseySeat.DEFAULT_LENSES[idx % KonseySeat.DEFAULT_LENSES.size],
                )
            }
            return KonseyConfig(
                seats = seats,
                chairman = chairmanRef,
                chairmanDisplayName = chairmanRef.model.substringAfterLast('/'),
            ).sanitized()
        }

        fun fromJson(raw: String?): KonseyConfig? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val root = JSONObject(raw)
                val arr = root.optJSONArray("seats") ?: return null
                val seats = ArrayList<KonseySeat>(arr.length())
                for (i in 0 until arr.length()) {
                    KonseySeat.fromJson(arr.optJSONObject(i))?.let { seats += it }
                }
                if (seats.isEmpty()) return null
                val chairRef = ModelRef.parse(root.optString("chairman", "")) ?: DEFAULT_CHAIRMAN
                val chairName = root.optString("chairmanDisplayName", "").trim()
                    .ifBlank { chairRef.model.substringAfterLast('/') }
                val rounds = root.optInt("debateRounds", DEFAULT_DEBATE_ROUNDS)
                    .coerceIn(MIN_DEBATE_ROUNDS, MAX_DEBATE_ROUNDS)
                KonseyConfig(
                    seats = seats,
                    chairman = chairRef,
                    chairmanDisplayName = chairName,
                    debateRounds = rounds,
                ).sanitized()
            }.getOrNull()
        }
    }
}

enum class KonseyPhase(val label: String) {
    IDLE("Hazır"),
    ROUND_1_INITIAL("Tur 1 · İlk Görüşler"),
    ROUND_2_DEBATE("Tur 2 · Çapraz Tartışma"),
    ROUND_3_RANKING("Tur 3 · Anonim Oylama"),
    CHAIRMAN_SYNTHESIS("Başkan Kararı"),
    REVISION_ROUND("Revize Turu"),
    COMPLETE("Karar Hazır"),
}

enum class ConsensusState {
    NONE,
    DRAFT_VERDICT,
    APPROVED,
    REVISION_REQUESTED,
}

enum class KonseyMessageKind {
    USER_TOPIC,
    USER_INTERVENTION,
    MEMBER_ROUND_1,
    MEMBER_ROUND_2,
    MEMBER_REVISION,
    SYSTEM_STATUS,
    CHAIRMAN_VERDICT,
}

data class PeerRankEntry(
    val label: String,
    val seatId: String,
    val modelKey: String,
    val displayName: String,
    val averageRank: Double,
    val rankingsCount: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("label", label)
        .put("seatId", seatId)
        .put("modelKey", modelKey)
        .put("displayName", displayName)
        .put("averageRank", averageRank)
        .put("rankingsCount", rankingsCount)

    companion object {
        fun fromJson(obj: JSONObject?): PeerRankEntry? {
            if (obj == null) return null
            val label = obj.optString("label", "").trim()
            val seatId = obj.optString("seatId", "").trim()
            if (label.isBlank() || seatId.isBlank()) return null
            return PeerRankEntry(
                label = label,
                seatId = seatId,
                modelKey = obj.optString("modelKey", ""),
                displayName = obj.optString("displayName", seatId),
                averageRank = obj.optDouble("averageRank", 0.0),
                rankingsCount = obj.optInt("rankingsCount", 0),
            )
        }
    }
}

data class PeerBallot(
    val voterSeatId: String,
    val voterModelKey: String,
    val rawEvaluation: String,
    val parsedRanking: List<String>,
)

data class ChairmanVerdict(
    val verdictId: String,
    val agendaId: String,
    val topic: String,
    val chairmanModelKey: String,
    val chairmanDisplayName: String,
    val rawMarkdown: String,
    val recommendation: String,
    val consensusSummary: String,
    val openRisks: List<String>,
    val aggregateRankings: List<PeerRankEntry>,
    val labelToSeatId: Map<String, String>,
    val consensusState: ConsensusState = ConsensusState.DRAFT_VERDICT,
    val revisionCount: Int = 0,
    val sentToKodcuMissionId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject {
        val ranks = JSONArray().apply { aggregateRankings.forEach { put(it.toJson()) } }
        val mapObj = JSONObject().apply { labelToSeatId.forEach { (k, v) -> put(k, v) } }
        val risks = JSONArray(openRisks)
        return JSONObject()
            .put("verdictId", verdictId)
            .put("agendaId", agendaId)
            .put("topic", topic)
            .put("chairmanModelKey", chairmanModelKey)
            .put("chairmanDisplayName", chairmanDisplayName)
            .put("rawMarkdown", rawMarkdown)
            .put("recommendation", recommendation)
            .put("consensusSummary", consensusSummary)
            .put("openRisks", risks)
            .put("aggregateRankings", ranks)
            .put("labelToSeatId", mapObj)
            .put("consensusState", consensusState.name)
            .put("revisionCount", revisionCount)
            .put("createdAt", createdAt)
            .apply {
                sentToKodcuMissionId?.takeIf { it.isNotBlank() }?.let { put("sentToKodcuMissionId", it) }
            }
    }

    companion object {
        fun fromJson(obj: JSONObject?): ChairmanVerdict? {
            if (obj == null) return null
            val verdictId = obj.optString("verdictId", "").trim()
            if (verdictId.isBlank()) return null
            val risksArr = obj.optJSONArray("openRisks")
            val risks = buildList {
                if (risksArr != null) {
                    for (i in 0 until risksArr.length()) {
                        risksArr.optString(i, "").trim().takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            val ranksArr = obj.optJSONArray("aggregateRankings")
            val ranks = buildList {
                if (ranksArr != null) {
                    for (i in 0 until ranksArr.length()) {
                        PeerRankEntry.fromJson(ranksArr.optJSONObject(i))?.let { add(it) }
                    }
                }
            }
            val mapObj = obj.optJSONObject("labelToSeatId")
            val labelMap = LinkedHashMap<String, String>()
            if (mapObj != null) {
                val keys = mapObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = mapObj.optString(k, "")
                    if (v.isNotBlank()) labelMap[k] = v
                }
            }
            val missionId = if (obj.has("sentToKodcuMissionId") && !obj.isNull("sentToKodcuMissionId")) {
                obj.optString("sentToKodcuMissionId", "").trim().ifBlank { null }
            } else {
                null
            }
            val state = runCatching {
                ConsensusState.valueOf(obj.optString("consensusState", ConsensusState.DRAFT_VERDICT.name))
            }.getOrDefault(ConsensusState.DRAFT_VERDICT)
            return ChairmanVerdict(
                verdictId = verdictId,
                agendaId = obj.optString("agendaId", ""),
                topic = obj.optString("topic", ""),
                chairmanModelKey = obj.optString("chairmanModelKey", ""),
                chairmanDisplayName = obj.optString("chairmanDisplayName", ""),
                rawMarkdown = obj.optString("rawMarkdown", ""),
                recommendation = obj.optString("recommendation", ""),
                consensusSummary = obj.optString("consensusSummary", ""),
                openRisks = risks,
                aggregateRankings = ranks,
                labelToSeatId = labelMap,
                consensusState = state,
                revisionCount = obj.optInt("revisionCount", 0),
                sentToKodcuMissionId = missionId,
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            )
        }
    }
}

data class KonseyMessage(
    val id: String,
    val agendaId: String,
    val kind: KonseyMessageKind,
    val round: Int,
    val senderSeatId: String? = null,
    val senderName: String,
    val senderModelKey: String = "",
    val senderLens: String = "",
    val avatarColorHex: Long = 0xFF1D6BFFL,
    val text: String,
    val verdict: ChairmanVerdict? = null,
    val usage: Usage? = null,
    val costUsd: Double = 0.0,
    val isError: Boolean = false,
    val timestamp: Long = System.currentTimeMillis(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("agendaId", agendaId)
        .put("kind", kind.name)
        .put("round", round)
        .put("senderName", senderName)
        .put("senderModelKey", senderModelKey)
        .put("senderLens", senderLens)
        .put("avatarColorHex", avatarColorHex)
        .put("text", text)
        .put("costUsd", costUsd)
        .put("isError", isError)
        .put("timestamp", timestamp)
        .apply {
            senderSeatId?.takeIf { it.isNotBlank() }?.let { put("senderSeatId", it) }
            verdict?.let { put("verdict", it.toJson()) }
            usage?.let { u ->
                put(
                    "usage",
                    JSONObject()
                        .put("i", u.input)
                        .put("o", u.output)
                        .put("c", u.cached)
                        .put("th", u.thoughts),
                )
            }
        }

    companion object {
        fun fromJson(obj: JSONObject?): KonseyMessage? {
            if (obj == null) return null
            val id = obj.optString("id", "").trim()
            if (id.isBlank()) return null
            val kind = runCatching {
                KonseyMessageKind.valueOf(obj.optString("kind", KonseyMessageKind.SYSTEM_STATUS.name))
            }.getOrDefault(KonseyMessageKind.SYSTEM_STATUS)
            val seatId = if (obj.has("senderSeatId") && !obj.isNull("senderSeatId")) {
                obj.optString("senderSeatId", "").trim().ifBlank { null }
            } else {
                null
            }
            val usageObj = obj.optJSONObject("usage")
            val usage = usageObj?.let {
                Usage(
                    input = it.optLong("i", 0L),
                    output = it.optLong("o", 0L),
                    cached = it.optLong("c", 0L),
                    thoughts = it.optLong("th", 0L),
                )
            }
            return KonseyMessage(
                id = id,
                agendaId = obj.optString("agendaId", ""),
                kind = kind,
                round = obj.optInt("round", 0),
                senderSeatId = seatId,
                senderName = obj.optString("senderName", ""),
                senderModelKey = obj.optString("senderModelKey", ""),
                senderLens = obj.optString("senderLens", ""),
                avatarColorHex = obj.optLong("avatarColorHex", 0xFF1D6BFFL),
                text = obj.optString("text", ""),
                verdict = ChairmanVerdict.fromJson(obj.optJSONObject("verdict")),
                usage = usage,
                costUsd = obj.optDouble("costUsd", 0.0),
                isError = obj.optBoolean("isError", false),
                timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
            )
        }
    }
}

data class KonseySessionStats(
    val totalInputTokens: Long = 0L,
    val totalOutputTokens: Long = 0L,
    val totalCachedTokens: Long = 0L,
    val totalCostUsd: Double = 0.0,
    val callsCount: Int = 0,
) {
    fun plus(usage: Usage, costUsd: Double): KonseySessionStats = KonseySessionStats(
        totalInputTokens = totalInputTokens + usage.input.coerceAtLeast(0L),
        totalOutputTokens = totalOutputTokens + usage.output.coerceAtLeast(0L) + usage.thoughts.coerceAtLeast(0L),
        totalCachedTokens = totalCachedTokens + usage.cached.coerceAtLeast(0L),
        totalCostUsd = totalCostUsd + costUsd.coerceAtLeast(0.0),
        callsCount = callsCount + 1,
    )

    val totalTokens: Long get() = totalInputTokens + totalOutputTokens

    fun cacheHitPercent(): Int {
        if (totalCachedTokens <= 0L || totalInputTokens <= 0L) return 0
        return ((totalCachedTokens.coerceAtMost(totalInputTokens) * 100L) / totalInputTokens)
            .toInt()
            .coerceIn(0, 100)
    }

    fun compactLabel(): String {
        if (callsCount == 0 && totalTokens == 0L) return "0 çağrı · $0"
        val tokText = "${Pricing.formatTokens(totalTokens)} tok"
        val roundedUsd = round(totalCostUsd * 100_000.0) / 100_000.0
        val cacheSuffix = if (totalCachedTokens > 0L) {
            val pct = cacheHitPercent()
            if (pct > 0) {
                " · önbellek ${Pricing.formatTokens(totalCachedTokens)} (%$pct)"
            } else {
                " · önbellek ${Pricing.formatTokens(totalCachedTokens)}"
            }
        } else {
            ""
        }
        return "$callsCount çağrı · $tokText$cacheSuffix · ${Pricing.formatUsd(roundedUsd)}"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("totalInputTokens", totalInputTokens)
        .put("totalOutputTokens", totalOutputTokens)
        .put("totalCachedTokens", totalCachedTokens)
        .put("totalCostUsd", totalCostUsd)
        .put("callsCount", callsCount)

    companion object {
        fun fromJson(obj: JSONObject?): KonseySessionStats {
            if (obj == null) return KonseySessionStats()
            return KonseySessionStats(
                totalInputTokens = obj.optLong("totalInputTokens", 0L),
                totalOutputTokens = obj.optLong("totalOutputTokens", 0L),
                totalCachedTokens = obj.optLong("totalCachedTokens", 0L),
                totalCostUsd = obj.optDouble("totalCostUsd", 0.0),
                callsCount = obj.optInt("callsCount", 0),
            )
        }
    }
}

/** A seat call that failed: where it happened, which seat, the exception type and a short message. */
data class KonseySeatError(
    val stage: String,
    val seatId: String,
    val seatName: String,
    val errorType: String,
    val message: String,
)

data class KonseyState(
    val agendaId: String = "",
    val topic: String = "",
    val phase: KonseyPhase = KonseyPhase.IDLE,
    val activeSpeakerName: String? = null,
    val activeSpeakerModel: String? = null,
    val activeSpeakerPreview: String = "",
    val activeSpeakerColorHex: Long = 0xFF1D6BFFL,
    val paused: Boolean = false,
    val messages: List<KonseyMessage> = emptyList(),
    val latestVerdict: ChairmanVerdict? = null,
    val stats: KonseySessionStats = KonseySessionStats(),
    val unreadCount: Int = 0,
    val lastActivityAt: Long = 0L,
    val currentRound: Int = 0,
    val targetRounds: Int = KonseyConfig.DEFAULT_DEBATE_ROUNDS,
    /** P-6: evidence notes of the agenda, saved so a restart renders the same Round 1 prompt. Null without evidence. */
    val evidence: CouncilEvidenceNotes? = null,
    /** True once the debate's maxCostUsd was reached and further seat calls were not started. */
    val costCapReached: Boolean = false,
    /** Seat calls that failed in this debate, in the order they failed. */
    val seatErrors: List<KonseySeatError> = emptyList(),
) {
    val isDebateActive: Boolean
        get() = phase != KonseyPhase.IDLE && phase != KonseyPhase.COMPLETE

    fun phaseHeadline(): String = when (phase) {
        KonseyPhase.ROUND_1_INITIAL -> "Tur 1/${targetRounds.coerceAtLeast(1)} · İlk Görüşler"
        KonseyPhase.ROUND_2_DEBATE -> "Tur ${currentRound.coerceAtLeast(2)}/${targetRounds.coerceAtLeast(2)} · Çapraz Tartışma"
        else -> phase.label
    }

    fun toJson(): JSONObject {
        val msgArr = JSONArray().apply { messages.forEach { put(it.toJson()) } }
        return JSONObject()
            .put("agendaId", agendaId)
            .put("topic", topic)
            .put("phase", phase.name)
            .put("paused", paused)
            .put("messages", msgArr)
            .put("stats", stats.toJson())
            .put("unreadCount", unreadCount)
            .put("lastActivityAt", lastActivityAt)
            .put("currentRound", currentRound)
            .put("targetRounds", targetRounds)
            .apply {
                activeSpeakerName?.let { put("activeSpeakerName", it) }
                activeSpeakerModel?.let { put("activeSpeakerModel", it) }
                if (activeSpeakerPreview.isNotBlank()) put("activeSpeakerPreview", activeSpeakerPreview)
                put("activeSpeakerColorHex", activeSpeakerColorHex)
                latestVerdict?.let { put("latestVerdict", it.toJson()) }
                evidence?.let { put("evidence", it.toJson()) }
            }
    }

    companion object {
        fun fromJson(raw: String?): KonseyState {
            if (raw.isNullOrBlank()) return KonseyState()
            return runCatching {
                val obj = JSONObject(raw)
                val msgArr = obj.optJSONArray("messages")
                val msgs = buildList {
                    if (msgArr != null) {
                        for (i in 0 until msgArr.length()) {
                            KonseyMessage.fromJson(msgArr.optJSONObject(i))?.let { add(it) }
                        }
                    }
                }
                val parsedVerdict = ChairmanVerdict.fromJson(obj.optJSONObject("latestVerdict"))
                    ?: msgs.lastOrNull { it.kind == KonseyMessageKind.CHAIRMAN_VERDICT }?.verdict
                val rawPhase = runCatching {
                    KonseyPhase.valueOf(obj.optString("phase", KonseyPhase.IDLE.name))
                }.getOrDefault(KonseyPhase.IDLE)
                KonseyState(
                    agendaId = obj.optString("agendaId", ""),
                    topic = obj.optString("topic", ""),
                    phase = rawPhase,
                    activeSpeakerName = if (obj.has("activeSpeakerName") && !obj.isNull("activeSpeakerName")) {
                        obj.optString("activeSpeakerName", "").ifBlank { null }
                    } else null,
                    activeSpeakerModel = if (obj.has("activeSpeakerModel") && !obj.isNull("activeSpeakerModel")) {
                        obj.optString("activeSpeakerModel", "").ifBlank { null }
                    } else null,
                    activeSpeakerPreview = obj.optString("activeSpeakerPreview", ""),
                    activeSpeakerColorHex = obj.optLong("activeSpeakerColorHex", 0xFF1D6BFFL),
                    paused = obj.optBoolean("paused", false),
                    messages = msgs,
                    latestVerdict = parsedVerdict,
                    stats = KonseySessionStats.fromJson(obj.optJSONObject("stats")),
                    unreadCount = obj.optInt("unreadCount", 0),
                    lastActivityAt = obj.optLong("lastActivityAt", 0L),
                    currentRound = obj.optInt("currentRound", 0),
                    targetRounds = obj.optInt("targetRounds", KonseyConfig.DEFAULT_DEBATE_ROUNDS).coerceAtLeast(1),
                    evidence = CouncilEvidenceNotes.fromJson(obj.optJSONObject("evidence")),
                )
            }.getOrDefault(KonseyState())
        }
    }
}
