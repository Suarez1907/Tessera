package com.suarez.coder.evolution.science

import org.json.JSONObject
import java.io.File
import kotlin.random.Random

/**
 * Everything evolution may tune, as named parameters with a type and a range, in one file the agent reads at start.
 * Mutations touch only this (axes 1-6), so every change is a diff of values and can be undone exactly. Code-level
 * changes (axis 7) stay pull requests that a person merges.
 */
data class EvolvableConfig(val values: Map<String, Any>, val id: String = "", val parentId: String = "") {

    enum class Type { INT, DOUBLE, BOOL, CHOICE }

    data class Param(
        val name: String,
        val axis: Int,
        val type: Type,
        val default: Any,
        val min: Double = 0.0,
        val max: Double = 1.0,
        val choices: List<String> = emptyList(),
        val description: String = "",
        /**
         * True when the parameter reaches the VPS replay that scores candidates. Only these are mutated: changing a
         * value the measurement never sees would make every "gain" noise. The others keep their value (the phone
         * agent may still read them) and come back into the search once they are wired to the replay. A replay runs on
         * the runner's core loop, so what only the older wheel loop reads (spin breaker, L1 turns) is not measured.
         */
        val measured: Boolean = false,
    )

    fun int(name: String): Int = (values[name] as? Number)?.toInt() ?: (param(name).default as Number).toInt()
    fun double(name: String): Double = (values[name] as? Number)?.toDouble() ?: (param(name).default as Number).toDouble()
    fun bool(name: String): Boolean = values[name] as? Boolean ?: param(name).default as Boolean
    fun choice(name: String): String = values[name] as? String ?: param(name).default as String

    /** Parameter names whose value differs from [other]. */
    fun diff(other: EvolvableConfig): Map<String, Pair<Any?, Any?>> =
        (values.keys + other.values.keys).filter { values[it] != other.values[it] }.associateWith { other.values[it] to values[it] }

    /**
     * A neighbour on [axis]: one to three parameters of that axis move by a step proportional to [scale] of their
     * range (choices and booleans switch). Values always stay inside their range.
     */
    fun mutate(axis: Int, random: Random, scale: Double = 0.2, choicesFor: (Param) -> List<String> = { it.choices }): EvolvableConfig {
        val params = PARAMS.filter { it.measured && it.axis == axis && (it.type != Type.CHOICE || choicesFor(it).size > 1) }
        if (params.isEmpty()) return this
        val picked = params.shuffled(random).take(1 + random.nextInt(minOf(3, params.size)))
        val next = values.toMutableMap()
        for (p in picked) {
            next[p.name] = when (p.type) {
                Type.INT -> {
                    val cur = int(p.name)
                    val step = maxOf(1, ((p.max - p.min) * scale).toInt())
                    (cur + (if (random.nextBoolean()) step else -step)).coerceIn(p.min.toInt(), p.max.toInt())
                }
                Type.DOUBLE -> {
                    val cur = double(p.name)
                    val step = (p.max - p.min) * scale * (0.5 + random.nextDouble())
                    (cur + (if (random.nextBoolean()) step else -step)).coerceIn(p.min, p.max)
                }
                Type.BOOL -> !bool(p.name)
                Type.CHOICE -> choicesFor(p).filter { it != choice(p.name) }.randomOrNull(random) ?: choice(p.name)
            }
        }
        return EvolvableConfig(next, id = "", parentId = id)
    }

    fun withId(newId: String) = copy(id = newId)

    fun toJson(): JSONObject = JSONObject().put("id", id).put("parentId", parentId).put("values", JSONObject(values))

    fun save(file: File) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(toJson().toString(2))
        if (!tmp.renameTo(file)) { file.writeText(tmp.readText()); tmp.delete() }
    }

    companion object {
        /** The parameter space, axis by axis, in the order the axes open (see [AxisScheduler]). */
        val PARAMS: List<Param> = listOf(
            // 1. Thresholds
            Param("mesh.similarity", 1, Type.DOUBLE, 0.88, 0.75, 0.97, description = "Geçmiş karar önbelleği benzerlik eşiği"),
            Param("router.riskLow", 1, Type.INT, 35, 15.0, 55.0, description = "Ucuz yol üst risk sınırı"),
            Param("router.riskHigh", 1, Type.INT, 70, 50.0, 90.0, description = "Mimar yolu alt risk sınırı"),
            Param("context.summarizeTokens", 1, Type.INT, 24_000, 12_000.0, 48_000.0, description = "Geçmiş özetleme eşiği"),
            Param("llm.failoverCount", 1, Type.INT, 2, 0.0, 4.0, description = "Yedek modele geçiş sayısı"),
            // 2. Model routing (choices filled from the user's model catalog at run time)
            Param("model.architect", 2, Type.CHOICE, "", description = "Mimar modeli", measured = true),
            Param("model.editor", 2, Type.CHOICE, "", description = "Uygulayıcı modeli", measured = true),
            Param("model.verifier", 2, Type.CHOICE, "", description = "Doğrulayıcı modeli"),
            Param("router.cheapFirst", 2, Type.BOOL, true, description = "Önce ucuz modelle dene"),
            // 3. Prompts and rules (index of the prompt section variant; 0 = shipped text)
            Param("prompt.executorVariant", 3, Type.INT, 0, 0.0, 4.0, description = "Uygulayıcı kural bölümü varyantı"),
            Param("prompt.workflowVariant", 3, Type.INT, 0, 0.0, 4.0, description = "İş akışı bölümü varyantı"),
            Param("rules.scopedMax", 3, Type.INT, 12, 4.0, 30.0, description = "İsteme eklenen kapsamlı kural sayısı"),
            // 4. Tool choice and order
            Param("tools.parallelPrefetch", 4, Type.BOOL, true, description = "Ön adımları paralel başlat"),
            Param("tools.lazySchemas", 4, Type.BOOL, true, description = "Araç şemalarını gerektiğinde yükle"),
            Param("tools.readBatch", 4, Type.INT, 40, 10.0, 80.0, description = "Tek istekte okunan dosya sayısı"),
            // 5. Wheel, NPU, swarm, layers of the runner's loop
            Param("wheel.gear2Files", 5, Type.INT, 3, 2.0, 8.0, description = "Vites 2 dosya eşiği"),
            Param("wheel.gear3Files", 5, Type.INT, 6, 4.0, 16.0, description = "Vites 3 dosya eşiği", measured = true),
            Param("npu.l1Entries", 5, Type.INT, 64, 16.0, 256.0, description = "L1 bellek boyutu"),
            Param("vps.spinBreakerEnforce", 5, Type.BOOL, true, description = "Döngü kesici müdahale etsin (yalnızca kayıt değil)"),
            Param("vps.spinBreakerThreshold", 5, Type.INT, 3, 2.0, 6.0, description = "Döngü kesici: ilerlemesiz tur eşiği"),
            Param("vps.l1RecentTurns", 5, Type.INT, 3, 2.0, 8.0, description = "Tam metin tutulan son tur sayısı (VPS)"),
            Param("swarm.maxBranches", 5, Type.INT, 2, 2.0, 3.0, description = "Paralel alt görev sayısı"),
            // Only layers that advise. The ones that check the work (verify, contract) or save it (checkpoint) are not up for a vote.
            Param("core.map", 5, Type.BOOL, true, description = "Görevdeki adların koddaki yerini baştan göster", measured = true),
            Param("core.start", 5, Type.BOOL, true, description = "Düzenleme gecikince eksikleri hatırlat", measured = true),
            Param("core.batch", 5, Type.BOOL, true, description = "Tek yanıtta birden çok araç çağrısı iste", measured = true),
            Param("core.wrapup", 5, Type.BOOL, true, description = "İlk yeşil testte görevi yeniden göster", measured = true),
            Param("core.testsFirst", 5, Type.BOOL, true, description = "Hata görevinde ucuz modele önce başarısız test yazdır", measured = true),
            Param("core.review", 5, Type.BOOL, false, description = "Bitirmeden önce değişikliği bir kez incelet", measured = true),
            // 6. Meta policy
            Param("meta.mutationScale", 6, Type.DOUBLE, 0.2, 0.05, 0.5, description = "Mutasyon büyüklüğü"),
            Param("meta.noveltyWeight", 6, Type.DOUBLE, 0.20, 0.05, 0.40, description = "Ebeveyn seçiminde yenilik ağırlığı"),
        )

        fun param(name: String): Param = PARAMS.first { it.name == name }

        /** Axes that have at least one measured parameter, in opening order. */
        val MEASURED_AXES: List<Int> get() = PARAMS.filter { it.measured }.map { it.axis }.distinct().sorted()

        val DEFAULT = EvolvableConfig(PARAMS.associate { it.name to it.default }, id = "default")

        fun fromJson(o: JSONObject): EvolvableConfig {
            val v = o.optJSONObject("values") ?: JSONObject()
            val map = LinkedHashMap<String, Any>()
            for (p in PARAMS) {
                if (!v.has(p.name)) { map[p.name] = p.default; continue }
                map[p.name] = when (p.type) {
                    Type.INT -> v.optInt(p.name, (p.default as Number).toInt()).coerceIn(p.min.toInt(), p.max.toInt())
                    Type.DOUBLE -> v.optDouble(p.name, (p.default as Number).toDouble()).coerceIn(p.min, p.max)
                    Type.BOOL -> v.optBoolean(p.name, p.default as Boolean)
                    Type.CHOICE -> v.optString(p.name, p.default as String)
                }
            }
            return EvolvableConfig(map, o.optString("id"), o.optString("parentId"))
        }

        /**
         * Parameter -> the VPS job field (`VpsJobSpec.fromJson`) that carries it; a layer goes under [LAYER_FLAGS]. Every
         * measured parameter except [APP_RESOLVED] must be here; :vps-runner's tests fail when one is missing or the
         * runner ignores it.
         */
        val RUNNER_FIELDS: Map<String, String> = linkedMapOf(
            "vps.spinBreakerEnforce" to "spinBreakerEnforce",
            "vps.spinBreakerThreshold" to "spinBreakerThreshold",
            "vps.l1RecentTurns" to "l1RecentTurns",
            "swarm.maxBranches" to "swarmMaxBranches",
            "wheel.gear2Files" to "gear2MinFiles",
            "wheel.gear3Files" to "gear2MaxFiles",
            "core.map" to "$LAYER_FLAGS.TESSERA_CORE_MAP",
            "core.start" to "$LAYER_FLAGS.TESSERA_CORE_START",
            "core.batch" to "$LAYER_FLAGS.TESSERA_CORE_BATCH",
            "core.wrapup" to "$LAYER_FLAGS.TESSERA_CORE_WRAPUP",
            "core.testsFirst" to "$LAYER_FLAGS.TESSERA_CORE_TESTS_FIRST",
            "core.review" to "$LAYER_FLAGS.TESSERA_CORE_REVIEW",
        )

        /** The job field that holds the switches of single layers. */
        private const val LAYER_FLAGS = "harnessFlags"

        /** Measured parameters the app turns into model bindings before sending (the runner sees their effect). */
        val APP_RESOLVED: Set<String> = setOf("model.architect", "model.editor")

        /**
         * Job payload fields for [config]. A replay sends every measured value, so the run measures exactly that
         * candidate. A real job passes [onlyChangedFrom] = [DEFAULT]: only values evolution moved (with evidence)
         * are sent, so a default never overrides the user's own settings. A layer is only named when it is switched
         * against its default, because some defaults depend on the model.
         */
        fun runnerFields(config: EvolvableConfig, onlyChangedFrom: EvolvableConfig? = null): JSONObject {
            val out = JSONObject()
            val layers = JSONObject()
            for ((name, field) in RUNNER_FIELDS) {
                val v = config.values[name] ?: param(name).default
                val layer = field.substringAfter("$LAYER_FLAGS.", "")
                if (layer.isNotEmpty()) {
                    if (v != param(name).default) layers.put(layer, v)
                    continue
                }
                if (onlyChangedFrom != null && v == (onlyChangedFrom.values[name] ?: param(name).default)) continue
                out.put(field, v)
            }
            if (layers.length() > 0) out.put(LAYER_FLAGS, layers)
            // A pair of gear thresholds travels together, so the runner never sees max < min from one moved value.
            if (out.has("gear2MinFiles") || out.has("gear2MaxFiles")) {
                out.put("gear2MinFiles", config.int("wheel.gear2Files"))
                out.put("gear2MaxFiles", maxOf(config.int("wheel.gear2Files"), config.int("wheel.gear3Files")))
            }
            return out
        }

        /** The champion the agent uses; the default when there is none or the file is damaged. */
        fun load(file: File): EvolvableConfig = runCatching { fromJson(JSONObject(file.readText())) }.getOrDefault(DEFAULT)
    }
}
