package com.suarez.coder.swarm

import org.json.JSONArray
import org.json.JSONObject

/**
 * Paralel Swarm DAG planı (saf JVM, Android bağımlılığı yok).
 *
 * Mimari (Divide & Merge): bir görev, dosya sahipliği **çakışmayan** 2..3 alt göreve bölünür;
 * her alt görev izole bir git worktree + yerel dalda çalışır, sonuçlar topolojik sırada
 * tek entegrasyon dalına `--no-ff` ile birleştirilir. Bölünme temiz değilse
 * [SwarmValidationResult.fallbackToSingleBranch] = true döner ve çağıran eski tek-dal
 * akışına aynen devam eder (davranış değişmez).
 */
data class SwarmSubtask(
    val id: String,
    val title: String,
    val ownedPaths: List<String>,
    val moduleScope: String,
    val instructions: String,
    val verifyCommand: String,
    val dependsOn: List<String> = emptyList(),
)

data class SwarmValidationResult(
    val ok: Boolean,
    val errors: List<String> = emptyList(),
    val fallbackToSingleBranch: Boolean = false,
    val fallbackReason: String? = null,
    val normalizedSubtasks: List<SwarmSubtask> = emptyList(),
    val topologicalOrder: List<SwarmSubtask> = emptyList(),
    val topologicalWaves: List<List<SwarmSubtask>> = emptyList(),
) {
    /** Topolojik sıradaki alt görev id'leri (deterministik). */
    val topologicalOrderIds: List<String> get() = topologicalOrder.map { it.id }

    /** [topologicalOrder] ile aynı liste (merge sırası). */
    val orderedSubtasks: List<SwarmSubtask> get() = topologicalOrder
}

data class SwarmDagPlan(
    val sharedInterfaceContract: String,
    val subtasks: List<SwarmSubtask>,
    val integrationVerifyCommand: String,
) {
    /**
     * Bağımlılıkları önceleyecek şekilde deterministik topolojik sıra (Kahn; hazır düğümler
     * arasında id alfabetik tiebreak). Döngü/bozuk bağımlılık varsa kalan id'ler sıraya
     * alfabetik eklenir — kesin denetim [validate] üzerinden yapılır, bu fonksiyon fırlatmaz.
     */
    fun topologicalOrder(): List<SwarmSubtask> {
        val byId = subtasks.associateBy { it.id.trim() }
        val indegree = HashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        for (s in subtasks) {
            val id = s.id.trim()
            if (id.isBlank() || (byId[id] !== s && subtasks.firstOrNull { it.id.trim() == id } !== s)) continue
            val deps =
                s.dependsOn
                    .map { it.trim() }
                    .filter { it.isNotBlank() && it != id && byId.containsKey(it) }
                    .let { (it + implicitModuleDeps(id, byId)).distinct() }
            indegree[id] = deps.size
            for (d in deps) dependents.getOrPut(d) { ArrayList() } += id
        }
        val ready = java.util.PriorityQueue<String>()
        for ((id, deg) in indegree) if (deg == 0) ready += id
        val out = ArrayList<SwarmSubtask>()
        val seen = HashSet<String>()
        while (ready.isNotEmpty()) {
            val id = ready.poll()
            if (!seen.add(id)) continue
            byId[id]?.let { out += it }
            for (dep in dependents[id].orEmpty()) {
                val next = (indegree[dep] ?: 0) - 1
                indegree[dep] = next
                if (next == 0) ready += dep
            }
        }
        // Döngüde kalanlar: deterministik olması için alfabetik ekle (validate hata üretir).
        for (s in subtasks.sortedBy { it.id.trim() }) {
            val id = s.id.trim()
            if (id.isNotBlank() && seen.add(id)) out += s
        }
        return out
    }

    fun topologicalOrderIds(): List<String> = topologicalOrder().map { it.id.trim() }

    /**
     * Deterministik Kahn seviye-seviye dalga gruplaması (Swarm v2.1).
     * Her dalga, `dependsOn`'larının tamamı önceki dalgalarda olan alt görevleri içerir;
     * dalga içi sıra id'ye göre alfabetiktir. Bilinmeyen/self bağımlılık düğümü engeller,
     * döngüde kalan düğümler dalgalara alınmaz. Asla fırlatmaz; bozuk grafikte kısmi liste döner.
     */
    fun topologicalWaves(): List<List<SwarmSubtask>> {
        val byId = LinkedHashMap<String, SwarmSubtask>()
        for (s in subtasks) {
            val id = s.id.trim()
            if (id.isNotBlank() && id !in byId) byId[id] = s
        }
        if (byId.isEmpty()) return emptyList()
        val indegree = HashMap<String, Int>()
        val dependents = HashMap<String, MutableList<String>>()
        val blocked = HashSet<String>()
        for ((id, s) in byId) {
            val deps =
                s.dependsOn
                    .map { it.trim() }
                    .filter { it.isNotBlank() }
                    .distinct()
            if (deps.any { it == id || it !in byId }) blocked += id
            val known = (deps.filter { it in byId && it != id } + implicitModuleDeps(id, byId)).distinct()
            indegree[id] = known.size
            for (d in known) dependents.getOrPut(d) { ArrayList() } += id
        }
        val waves = ArrayList<List<SwarmSubtask>>()
        val done = HashSet<String>()
        var ready = byId.keys.filter { (indegree[it] ?: 0) == 0 && it !in blocked }.sorted()
        while (ready.isNotEmpty()) {
            waves += ready.mapNotNull { byId[it] }
            val next = ArrayList<String>()
            for (id in ready) {
                done += id
                for (dep in dependents[id].orEmpty()) {
                    val deg = (indegree[dep] ?: 0) - 1
                    indegree[dep] = deg
                    if (deg == 0 && dep !in blocked && dep !in done) next += dep
                }
            }
            ready = next.distinct().sorted()
        }
        return waves
    }

    /**
     * Açık `dependsOn` + örtük Gradle modül sırası bağımlılıkları (dalga gruplamasıyla aynı kaynak).
     * Zamanlayıcı (scheduler) yalnızca `dependsOn`'a bakarsa modül-sıralı dalgalar uygulanmaz; bu yüzden
     * yürütücüler hazır olma kararını bu haritayla vermelidir. Asla fırlatmaz.
     */
    fun effectiveDependencies(): Map<String, List<String>> {
        val byId = LinkedHashMap<String, SwarmSubtask>()
        for (s in subtasks) {
            val id = s.id.trim()
            if (id.isNotBlank() && id !in byId) byId[id] = s
        }
        return byId.mapValues { (id, s) ->
            (s.dependsOn.map { it.trim() }.filter { it.isNotBlank() && it != id && it in byId } + implicitModuleDeps(id, byId))
                .distinct()
        }
    }

    /**
     * Gradle modül sırası: `:core` < `:vps-runner` < `:app`. Bir alt görevin tüm modülleri, başka bir alt görevin
     * tüm modüllerinden sonra geliyorsa (aralıklar kesişmiyorsa) bağımlı modül aynı paralel dalgaya konmaz.
     * Aralık kuralı katı bir kısmi sıra olduğundan döngü üretmez.
     */
    private fun implicitModuleDeps(
        id: String,
        byId: Map<String, SwarmSubtask>,
    ): List<String> {
        val mine = moduleRanks(byId.getValue(id)) ?: return emptyList()
        return byId.entries
            .filter { (otherId, other) ->
                otherId != id &&
                    (moduleRanks(other)?.let { it.last() < mine.first() } ?: false) &&
                    !explicitlyDependsOn(otherId, id, byId)
            }.map { it.key }
    }

    /** Açık `dependsOn` zincirinde [from], [target]'a (dolaylı olarak) bağlı mı? Açık ters bağımlılık kullanıcı kararıdır. */
    private fun explicitlyDependsOn(
        from: String,
        target: String,
        byId: Map<String, SwarmSubtask>,
    ): Boolean {
        val seen = HashSet<String>()
        val stack = ArrayDeque<String>()
        stack.addLast(from)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            if (!seen.add(cur)) continue
            for (d in byId[cur]?.dependsOn.orEmpty().map { it.trim() }) {
                if (d == target) return true
                stack.addLast(d)
            }
        }
        return false
    }

    /**
     * Sıkı doğrulama:
     * - subtask sayısı `2..maxBranches.coerceIn(2,3)`; `< 2` → tek-dala fallback gerekçesi.
     * - paralel alt görevler arasında **ayrık** dosya/dizin sahipliği (normalize sonrası
     *   birebir veya ebeveyn/çocuk önek çakışması reddedilir).
     * - bilinmeyen/self bağımlılık ve döngü reddedilir; sıra [topologicalOrder] ile deterministiktir.
     * - kırmızı çizgi yolları (`app/coder.keystore`, `.github/workflows/…`, `docs/screenshots/…`)
     *   hiçbir alt görev tarafından sahiplenilemez.
     */
    /**
     * Drops subtasks that own no files (e.g. "run the release workflow", "wait for CI"). They are not code work a
     * parallel branch can do; the single worker that verifies the integrated branch still runs with the full task,
     * so they are done there. Before this, one such subtask failed validation and the whole swarm fell back.
     * Returns the cleaned plan and the dropped ids; dependencies on a dropped subtask are removed.
     */
    fun withoutPathlessSubtasks(): Pair<SwarmDagPlan, List<String>> {
        val dropped = subtasks.filter { s -> s.ownedPaths.none { it.isNotBlank() } }.map { it.id.trim() }
        if (dropped.isEmpty()) return this to emptyList()
        val gone = dropped.toSet()
        val kept = subtasks.filter { it.id.trim() !in gone }.map { s -> s.copy(dependsOn = s.dependsOn.filter { it.trim() !in gone }) }
        return copy(subtasks = kept) to dropped
    }

    fun validate(maxBranches: Int = 3): SwarmValidationResult {
        val effectiveMax = maxBranches.coerceIn(2, 3)
        val errors = ArrayList<String>()

        if (subtasks.size < 2) {
            val reason =
                "Swarm bölünmesi için en az 2 alt görev gerekir; plan ${subtasks.size} alt görev içeriyor. " +
                    "Tek-dal akışına geri dönülüyor (fallback-to-single-branch)."
            return SwarmValidationResult(
                ok = false,
                errors = listOf(reason),
                fallbackToSingleBranch = true,
                fallbackReason = reason,
                normalizedSubtasks = normalizeSubtasks(subtasks),
                topologicalWaves = topologicalWaves(),
            )
        }
        if (subtasks.size > effectiveMax) {
            errors += "Alt görev sayısı ${subtasks.size}, izin verilen üst sınırın ($effectiveMax) üzerinde."
        }

        val normalized = normalizeSubtasks(subtasks)
        val ids = normalized.map { it.id }
        val duplicateIds =
            ids
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .sorted()
        if (duplicateIds.isNotEmpty()) errors += "Yinelenen alt görev id'leri: ${duplicateIds.joinToString(", ")}"
        val idSet = ids.toSet()

        for (s in normalized) {
            if (s.id.isBlank()) errors += "Alt görev id'si boş olamaz."
            if (s.title.isBlank()) errors += "Alt görev '${s.id}': title boş olamaz."
            if (s.ownedPaths.isEmpty()) errors += "Alt görev '${s.id}': ownedPaths boş olamaz."
            if (s.instructions.isBlank()) errors += "Alt görev '${s.id}': instructions boş olamaz."
            for (dep in s.dependsOn) {
                if (dep == s.id) {
                    errors += "Alt görev '${s.id}': kendisine bağımlı olamaz (self-loop)."
                } else if (dep !in idSet) {
                    errors += "Alt görev '${s.id}': bilinmeyen bağımlılık '$dep'."
                }
            }
            for (p in s.ownedPaths) {
                if (p.isBlank()) {
                    errors += "Alt görev '${s.id}': boş ownedPath girdisi."
                    continue
                }
                if (p.split('/').any { it == ".." }) {
                    errors += "Alt görev '${s.id}': path traversal yasak: '$p'."
                }
                if (isRedLinePath(p)) {
                    errors += "Alt görev '${s.id}': kırmızı çizgi yol sahiplenilemez: '$p' " +
                        "(app/coder.keystore, .github/workflows/*, docs/screenshots/* yasak)."
                }
            }
        }

        // Ayrık sahiplik: farklı alt görevlerin yolları birebir veya önek (ebeveyn/çocuk) çakışamaz.
        for (i in normalized.indices) {
            for (j in i + 1 until normalized.size) {
                val a = normalized[i]
                val b = normalized[j]
                for (pa in a.ownedPaths) {
                    for (pb in b.ownedPaths) {
                        if (pathsOverlap(pa, pb)) {
                            errors += "Yol sahipliği çakışması: '${a.id}' ($pa) ile '${b.id}' ($pb) çakışıyor; " +
                                "paralel alt görevler ayrık dosya kümelerine sahip olmalıdır."
                        }
                    }
                }
            }
        }

        // Döngü denetimi: Kahn sonrası kalanlar döngüdedir.
        val order = topologicalOrder()
        val orderedIds = order.map { it.id }.toSet()
        val cyclic = normalized.map { it.id }.filter { it !in orderedIds }.sorted()
        // topologicalOrder() döngüde kalanları da eklediği için ayrıca Kahn kalıntısını hesapla:
        val remaining = cycleRemainder(normalized)
        if (remaining.isNotEmpty()) {
            errors += "Bağımlılık döngüsü tespit edildi; döngüde kalan alt görevler: ${remaining.joinToString(", ")}."
        }
        @Suppress("UNUSED_EXPRESSION")
        cyclic

        val ok = errors.isEmpty()
        return SwarmValidationResult(
            ok = ok,
            errors = errors,
            fallbackToSingleBranch = false,
            fallbackReason = null,
            normalizedSubtasks = normalized,
            topologicalOrder = if (ok) order else emptyList(),
            topologicalWaves =
                if (ok) {
                    SwarmDagPlan(sharedInterfaceContract, normalized, integrationVerifyCommand).topologicalWaves()
                } else {
                    emptyList()
                },
        )
    }

    fun toJson(): JSONObject {
        val arr = JSONArray()
        for (s in subtasks) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("title", s.title)
                    .put("ownedPaths", JSONArray(s.ownedPaths))
                    .put("moduleScope", s.moduleScope)
                    .put("instructions", s.instructions)
                    .put("verifyCommand", s.verifyCommand)
                    .put("dependsOn", JSONArray(s.dependsOn)),
            )
        }
        return JSONObject()
            .put("sharedInterfaceContract", sharedInterfaceContract)
            .put("subtasks", arr)
            .put("integrationVerifyCommand", integrationVerifyCommand)
    }

    companion object {
        /** Bağımlılık sırası: küçük rank önce tamamlanmalıdır. */
        val MODULE_ORDER: List<String> = listOf("core", "vps-runner", "app")

        /** Alt görevin dokunduğu bilinen modüllerin sıralı rank'leri; hiç yoksa null. */
        internal fun moduleRanks(s: SwarmSubtask): List<Int>? {
            fun rankOf(name: String) = MODULE_ORDER.indexOf(name)
            // Sahip olunan yollar belirleyicidir; moduleScope yalnızca yol modül vermiyorsa kullanılır.
            var ranks =
                s.ownedPaths
                    .map { rankOf(normalizePath(it).substringBefore('/')) }
                    .filter { it >= 0 }
                    .distinct()
                    .sorted()
            if (ranks.isEmpty()) {
                val scope = s.moduleScope.trim().trimStart(':', '/').substringBefore('/').substringBefore(':')
                ranks = listOf(rankOf(scope)).filter { it >= 0 }
            }
            return ranks.ifEmpty { null }
        }

        const val MIN_BRANCHES = 2
        const val MAX_BRANCHES = 3

        /** Kırmızı çizgi yolları: hiçbir swarm alt görevi bunları sahiplenemez. */
        val RED_LINE_EXACT_PATHS: Set<String> = setOf("app/coder.keystore")
        val RED_LINE_PREFIXES: List<String> = listOf(".github/workflows", "docs/screenshots")

        /** Yol normalizasyonu: `\`→`/`, `./` öneki, tekrarlı `/`, sondaki `/` ve `.` segmentleri temizlenir. */
        fun normalizePath(raw: String): String {
            var p = raw.trim().replace('\\', '/')
            while (p.startsWith("./")) p = p.substring(2)
            p = p.trimStart('/')
            val segments = p.split('/').filter { it.isNotEmpty() && it != "." }
            return segments.joinToString("/")
        }

        fun normalizeSubtasks(subtasks: List<SwarmSubtask>): List<SwarmSubtask> =
            subtasks.map { s ->
                s.copy(
                    id = s.id.trim(),
                    title = s.title.trim(),
                    ownedPaths =
                        s.ownedPaths
                            .map { normalizePath(it) }
                            .filter { it.isNotBlank() }
                            .distinct()
                            .sorted(),
                    moduleScope = s.moduleScope.trim(),
                    instructions = s.instructions.trim(),
                    verifyCommand = s.verifyCommand.trim(),
                    dependsOn =
                        s.dependsOn
                            .map { it.trim() }
                            .filter { it.isNotBlank() }
                            .distinct()
                            .sorted(),
                )
            }

        /** İki yol birebir aynıysa veya biri diğerinin ebeveyn diziniyse çakışır. */
        fun pathsOverlap(
            a: String,
            b: String,
        ): Boolean {
            val pa = normalizePath(a)
            val pb = normalizePath(b)
            if (pa.isBlank() || pb.isBlank()) return false
            return pa == pb || pa.startsWith("$pb/") || pb.startsWith("$pa/")
        }

        /** Yol kırmızı çizgideyse (birebir, altında veya üst dizini olarak) true. */
        fun isRedLinePath(raw: String): Boolean {
            val p = normalizePath(raw)
            if (p.isBlank()) return false
            if (p in RED_LINE_EXACT_PATHS) return true
            if (p.endsWith(".keystore") && (p == "app/coder.keystore" || p.startsWith("app/"))) return true
            for (banned in RED_LINE_EXACT_PATHS) {
                if (banned.startsWith("$p/")) return true // örn. "app" sahiplenmek keystore'u kapsar
            }
            for (prefix in RED_LINE_PREFIXES) {
                if (p == prefix || p.startsWith("$prefix/") || prefix.startsWith("$p/")) return true
            }
            return false
        }

        /**
         * Değişen dosya yollarından, [subtask] sahipliği dışına taşanları döner.
         * Commit öncesi guard: boş liste = temiz.
         */
        fun ownedPathViolations(
            changedPaths: List<String>,
            subtask: SwarmSubtask,
        ): List<String> {
            val owned = subtask.ownedPaths.map { normalizePath(it) }.filter { it.isNotBlank() }
            return changedPaths
                .map { normalizePath(it) }
                .filter { it.isNotBlank() }
                .filter { changed -> owned.none { o -> changed == o || changed.startsWith("$o/") } }
                .distinct()
                .sorted()
        }

        private fun cycleRemainder(subtasks: List<SwarmSubtask>): List<String> {
            val byId = subtasks.associateBy { it.id }
            val indegree = HashMap<String, Int>()
            val dependents = HashMap<String, MutableList<String>>()
            for (s in subtasks) {
                val deps = s.dependsOn.filter { it in byId && it != s.id }.distinct()
                indegree[s.id] = deps.size
                for (d in deps) dependents.getOrPut(d) { ArrayList() } += s.id
            }
            val queue = ArrayDeque<String>()
            for ((id, deg) in indegree) if (deg == 0) queue.addLast(id)
            val done = HashSet<String>()
            while (queue.isNotEmpty()) {
                val id = queue.removeFirst()
                if (!done.add(id)) continue
                for (dep in dependents[id].orEmpty()) {
                    val next = (indegree[dep] ?: 0) - 1
                    indegree[dep] = next
                    if (next == 0) queue.addLast(dep)
                }
            }
            return subtasks.map { it.id }.filter { it !in done }.sorted()
        }

        /**
         * JSON metninden plan ayrıştırır. Fenced markdown (```json / ```) bloklarına ve
         * metin içindeki ilk dengeli `{...}` bloğuna toleranslıdır.
         * @throws IllegalArgumentException JSON bulunamaz/bozuksa.
         */
        fun fromJson(raw: String): SwarmDagPlan =
            fromJsonOrNull(raw) ?: throw IllegalArgumentException("SwarmDagPlan JSON'u ayrıştırılamadı.")

        fun fromJsonOrNull(raw: String): SwarmDagPlan? {
            val jsonText = extractJsonObjectText(raw) ?: return null
            val obj = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
            val subtasksArr = obj.optJSONArray("subtasks") ?: obj.optJSONArray("tasks") ?: return null
            val subtasks = ArrayList<SwarmSubtask>()
            for (i in 0 until subtasksArr.length()) {
                val s = subtasksArr.optJSONObject(i) ?: continue
                subtasks +=
                    SwarmSubtask(
                        id = s.optString("id").trim(),
                        title = s.optString("title").trim(),
                        ownedPaths = stringList(s, "ownedPaths", "owned_paths", "paths", "ownedFiles", "files"),
                        moduleScope = firstString(s, "moduleScope", "module_scope", "module", "scope"),
                        instructions = firstString(s, "instructions", "instruction", "prompt"),
                        verifyCommand = firstString(s, "verifyCommand", "verify_command", "verify", "verificationCommand"),
                        dependsOn = stringList(s, "dependsOn", "depends_on", "dependencies"),
                    )
            }
            return SwarmDagPlan(
                sharedInterfaceContract =
                    firstString(obj, "sharedInterfaceContract", "shared_interface_contract", "sharedContract", "contract"),
                subtasks = subtasks,
                integrationVerifyCommand =
                    firstString(obj, "integrationVerifyCommand", "integration_verify_command", "integrationVerify"),
            )
        }

        private fun firstString(
            o: JSONObject,
            vararg keys: String,
        ): String {
            for (k in keys) {
                val v = o.optString(k).trim()
                if (v.isNotBlank()) return v
            }
            return ""
        }

        private fun stringList(
            o: JSONObject,
            vararg keys: String,
        ): List<String> {
            for (k in keys) {
                val arr = o.optJSONArray(k)
                if (arr != null) {
                    return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf { v -> v.isNotBlank() } }
                }
                val single = o.optString(k).trim()
                if (single.isNotBlank()) return listOf(single)
            }
            return emptyList()
        }

        /** Fenced bloğu soyar; yoksa ilk dengeli `{...}` bloğunu (string kaçışlarına duyarlı) alır. */
        internal fun extractJsonObjectText(raw: String): String? {
            var text = raw.trim()
            if (text.startsWith("```")) {
                val firstNl = text.indexOf('\n')
                if (firstNl >= 0) text = text.substring(firstNl + 1)
                val fenceEnd = text.lastIndexOf("```")
                if (fenceEnd >= 0) text = text.substring(0, fenceEnd)
                text = text.trim()
            }
            val start = text.indexOf('{')
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until text.length) {
                val c = text[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (c == '\\') {
                        escaped = true
                    } else if (c == '"') {
                        inString = false
                    }
                    continue
                }
                when (c) {
                    '"' -> {
                        inString = true
                    }

                    '{' -> {
                        depth++
                    }

                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
            return null
        }
    }
}
