package com.suarez.coder.memory

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.llm.ToolSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * The only two memory tools exposed to the model. Small/free models must not be flooded with the 54-tool registry:
 * recall is automatic (Turn-0 block) and these two cover the rest.
 */
class MemoryTools(
    private val store: HybridMemoryStore,
    private val repoKey: () -> String,
    private val sessionId: () -> String = { "" },
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val searchSpec = ToolSpec(
        "memory_search",
        "Bu repoda daha önce kristalleşmiş kararları, tuzakları ve kuralları arar (BM25, anahtar gerekmez).",
        schema(
            "query" to JSONObject().put("type", "string").put("description", "Aranan konu, dosya veya sembol"),
            required = listOf("query"),
        ),
    )

    private val saveSpec = ToolSpec(
        "memory_save",
        "Kısa bir mühendislik anısı kaydeder (en fazla 280 karakter özet). Aynı konuda eski karar otomatik SUPERSEDED olur.",
        schema(
            "kind" to JSONObject().put("type", "string")
                .put("enum", JSONArray(MemoryKind.values().map { it.name }))
                .put("description", "Anı türü"),
            "title" to JSONObject().put("type", "string").put("description", "Tek satır başlık"),
            "summary" to JSONObject().put("type", "string").put("description", "Özet (<=280 karakter)"),
            "relatedFiles" to JSONObject().put("type", "array")
                .put("description", "İlgili dosya yolları")
                .put("items", JSONObject().put("type", "string")),
            required = listOf("kind", "title", "summary"),
        ),
    )

    fun specs(): List<ToolSpec> = listOf(searchSpec, saveSpec)

    /** @return null when [name] is not a memory tool (the caller keeps routing to the main registry). */
    fun handle(name: String, args: JSONObject, graph: RepoDependencyGraph? = null, activePaths: List<String> = emptyList()): String? =
        when (name) {
            "memory_search" -> search(args.optString("query"), graph, activePaths)
            "memory_save" -> save(args)
            else -> null
        }

    fun search(query: String, graph: RepoDependencyGraph? = null, activePaths: List<String> = emptyList()): String {
        val repo = repoKey()
        if (repo.isBlank()) return "Aktif repo yok; hafıza araması yapılamadı."
        val hits = HybridMemorySearch.search(
            entries = store.entries(repo),
            repoKey = repo,
            query = query,
            graph = graph,
            activePaths = activePaths,
            now = now(),
        )
        if (hits.isEmpty()) return "Bu repoda eşleşen anı yok."
        store.recall(hits.map { it.entry.id }, now())
        return hits.joinToString("\n") { HybridMemorySearch.render(it.entry, now()) }
    }

    fun save(args: JSONObject): String {
        val repo = repoKey()
        if (repo.isBlank()) return "Aktif repo yok; anı kaydedilemedi."
        val kind = runCatching { MemoryKind.valueOf(args.optString("kind").trim().uppercase()) }
            .getOrDefault(MemoryKind.ARCHITECTURAL_DECISION)
        val title = args.optString("title").trim()
        val summary = args.optString("summary").trim()
        if (title.isBlank() || summary.isBlank()) return "title ve summary zorunlu."
        val files = ArrayList<String>()
        val arr = args.optJSONArray("relatedFiles")
        if (arr != null) for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { files += it }
        val upsert = store.upsertWithSupersede(
            MemoryEntry(
                id = "",
                repoKey = repo,
                kind = kind,
                title = title,
                summary = summary,
                relatedFiles = files,
                confidence = 0.7,
                sourceSessionId = sessionId(),
                createdAt = now(),
            ),
        )
        val replaced = if (upsert.supersededIds.isEmpty()) "" else " (${upsert.supersededIds.size} eski karar superseded)"
        return "Kaydedildi: ${MemoryEntry.clampSummary(title)}$replaced"
    }

    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val o = JSONObject()
        val p = JSONObject()
        props.forEach { (k, v) -> p.put(k, v) }
        o.put("type", "object").put("properties", p)
        if (required.isNotEmpty()) o.put("required", JSONArray(required))
        return o
    }
}
