package com.suarez.coder.bots

import com.suarez.coder.security.UntrustedDataBoundary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Tek satırlık tembel (lazy) araştırma beceri indeksi girişi.
 * 177 skill'in tam gövdesi ASLA prompt'a doldurulmaz; yalnızca ad + 1 satırlık özet tutulur.
 */
data class ResearchSkillIndexEntry(
    val name: String,
    val repo: String,
    val oneLineSummary: String,
    val relPath: String,
) {
    fun indexLine(): String = "- $name [$repo]: ${oneLineSummary.lines().first().take(120)}"

    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("repo", repo)
        .put("oneLineSummary", oneLineSummary)
        .put("relPath", relPath)

    companion object {
        fun fromJson(obj: JSONObject): ResearchSkillIndexEntry? {
            val name = obj.optString("name").trim()
            if (name.isBlank()) return null
            val summary = obj.optString("oneLineSummary").ifBlank { obj.optString("description") }
                .replace('\n', ' ').trim().take(140)
            return ResearchSkillIndexEntry(
                name = name,
                repo = obj.optString("repo").ifBlank { "research" },
                oneLineSummary = summary.ifBlank { name },
                relPath = obj.optString("relPath").ifBlank { obj.optString("rel_path") },
            )
        }
    }
}

/**
 * Araştırmacı Bot'un ürettiği doğrulanmış, salt-okunur Araştırma Raporu.
 * Kod yazan diğer botlar (@kodcu, Mimar) bu raporu salt-okunur bağlam olarak kullanabilir.
 */
data class ResearchReport(
    val id: String = "rep-" + UUID.randomUUID().toString().take(8),
    val title: String,
    val query: String,
    val summary: String,
    val findingsMarkdown: String,
    val sourceUrls: List<String>,
    val dateIso: String = defaultIsoDate(),
    val confidence: String = "ORTA",
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun toReadOnlyContextBlock(): String = buildString {
        appendLine("[ARAŞTIRMA RAPORU · $dateIso · Güven: $confidence]")
        appendLine("Başlık: $title")
        appendLine("Özet: ${summary.take(350)}")
        if (sourceUrls.isNotEmpty()) {
            appendLine("Kaynaklar:")
            sourceUrls.take(6).forEach { appendLine("- $it") }
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("query", query)
        .put("summary", summary)
        .put("findingsMarkdown", findingsMarkdown)
        .put("sourceUrls", JSONArray(sourceUrls))
        .put("dateIso", dateIso)
        .put("confidence", confidence)
        .put("createdAt", createdAt)

    companion object {
        fun defaultIsoDate(nowMs: Long = System.currentTimeMillis()): String {
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            return fmt.format(Date(nowMs))
        }

        fun fromJson(obj: JSONObject): ResearchReport? {
            val id = obj.optString("id").trim()
            if (id.isBlank()) return null
            val urls = buildList {
                val arr = obj.optJSONArray("sourceUrls")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }
            return ResearchReport(
                id = id,
                title = obj.optString("title", "Araştırma Raporu"),
                query = obj.optString("query", ""),
                summary = obj.optString("summary", ""),
                findingsMarkdown = obj.optString("findingsMarkdown", ""),
                sourceUrls = urls,
                dateIso = obj.optString("dateIso", defaultIsoDate()),
                confidence = obj.optString("confidence", "ORTA"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
            )
        }
    }
}

class ResearchReportStore(private val file: File) {
    private val _stream = MutableStateFlow(readAll())
    val stream: StateFlow<List<ResearchReport>> = _stream.asStateFlow()

    @Synchronized
    fun all(): List<ResearchReport> = readAll()

    @Synchronized
    fun save(report: ResearchReport): ResearchReport {
        val current = readAll().filterNot { it.id == report.id }.toMutableList()
        current.add(0, report)
        writeAll(current.take(MAX_REPORTS))
        return report
    }

    @Synchronized
    fun delete(reportId: String): Boolean {
        val current = readAll()
        val next = current.filterNot { it.id == reportId }
        if (next.size == current.size) return false
        writeAll(next)
        return true
    }

    @Synchronized
    fun latestContextForCoders(limit: Int = 2): String {
        val reports = readAll().take(limit.coerceIn(1, 5))
        if (reports.isEmpty()) return ""
        return UntrustedDataBoundary.wrap(
            "research_reports",
            reports.joinToString("\n\n") { it.toReadOnlyContextBlock() },
        )
    }

    private fun readAll(): List<ResearchReport> {
        if (!file.exists() || file.length() == 0L) return emptyList()
        return runCatching {
            val arr = JSONArray(file.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { ResearchReport.fromJson(it) }?.let { add(it) }
                }
            }
        }.getOrElse { emptyList() }
    }

    private fun writeAll(list: List<ResearchReport>) {
        file.parentFile?.mkdirs()
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(file)) {
            file.writeText(arr.toString(2))
            tmp.delete()
        }
        _stream.value = list
    }

    companion object {
        const val MAX_REPORTS = 40
    }
}

/**
 * Progressive / Lazy Araştırma Beceri Yükleyicisi.
 * Hot VPS üzerindeki `~/.coder_research_skills/` (last30days-skill + scientific-agent-skills)
 * indeksini yalnızca ad + 1 satırlık özet olarak tutar; tam `SKILL.md` gövdesini yalnızca
 * konuya en alakalı 1-3 beceri için talep anında okur (sıfır token şişmesi).
 */
class ResearchSkillLoader(private val dir: File) {

    private val indexFile = File(dir, "research_skill_index.json")
    private val cacheDir = File(dir, "cache")

    init {
        dir.mkdirs()
        cacheDir.mkdirs()
    }

    @Synchronized
    fun index(): List<ResearchSkillIndexEntry> {
        if (!indexFile.exists() || indexFile.length() == 0L) {
            return builtinSeedIndex()
        }
        val parsed = runCatching {
            val arr = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { ResearchSkillIndexEntry.fromJson(it) }?.let { add(it) }
                }
            }
        }.getOrElse { emptyList() }
        return parsed.ifEmpty { builtinSeedIndex() }
    }

    @Synchronized
    fun replaceIndex(entries: List<ResearchSkillIndexEntry>): List<ResearchSkillIndexEntry> {
        val deduped = entries
            .distinctBy { "${it.repo}:${it.name}" }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
        val arr = JSONArray()
        deduped.forEach { arr.put(it.toJson()) }
        dir.mkdirs()
        val tmp = File(dir, "${indexFile.name}.tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(indexFile)) {
            indexFile.writeText(arr.toString(2))
            tmp.delete()
        }
        return deduped
    }

    /**
     * Prompt'a yalnızca indeks özetini koyar; ASLA 177 skill'in tam `SKILL.md` gövdesini eklemez.
     */
    fun buildPromptIndexBlock(topic: String = "", maxEntries: Int = MAX_PROMPT_INDEX_ENTRIES): String {
        val entries = index()
        val chosen = if (topic.isBlank()) {
            entries.take(maxEntries)
        } else {
            val ranked = selectRelevant(topic, maxEntries)
            if (ranked.isNotEmpty()) ranked else entries.take(maxEntries)
        }
        return buildString {
            appendLine("ARAŞTIRMA BECERİ İNDEKSİ (${entries.size} toplam · yalnızca ilk ${chosen.size} özet satır gösteriliyor; tam gövde için research_load_skill çağır):")
            chosen.forEach { appendLine(it.indexLine()) }
        }.trim()
    }

    /** Konuya göre en alakalı en fazla 1-3 beceriyi seçer. */
    fun selectRelevant(topic: String, maxCount: Int = MAX_LAZY_LOAD_COUNT): List<ResearchSkillIndexEntry> {
        val limit = maxCount.coerceIn(1, 25)
        val tokens = topic.lowercase(Locale.ROOT)
            .split(Regex("[^a-z0-9çğıöşü]+"))
            .filter { it.length >= 2 }
            .toSet()
        val all = index()
        if (tokens.isEmpty()) return all.take(limit)

        return all.map { entry ->
            val hayName = entry.name.lowercase(Locale.ROOT)
            val hayDesc = entry.oneLineSummary.lowercase(Locale.ROOT)
            var score = 0
            tokens.forEach { t ->
                if (hayName.contains(t)) score += 5
                if (hayDesc.contains(t)) score += 2
            }
            if (topic.contains("30", true) || topic.contains("gün", true) || topic.contains("trend", true) || topic.contains("yenilik", true)) {
                if (entry.name.contains("last30days", true)) score += 6
            }
            if (topic.contains("makale", true) || topic.contains("literatür", true) || topic.contains("bilimsel", true) || topic.contains("atıf", true)) {
                if (entry.name.contains("literature", true) || entry.name.contains("research", true)) score += 6
            }
            entry to score
        }
            .sortedWith(compareByDescending<Pair<ResearchSkillIndexEntry, Int>> { it.second }.thenBy { it.first.name })
            .take(limit)
            .map { it.first }
    }

    /** Seçilen 1-3 becerinin `SKILL.md` gövdesini tembel olarak yükler ve `<untrusted_data>` ile sarar. */
    suspend fun loadSkillsOnDemand(
        topic: String,
        maxSkills: Int = MAX_LAZY_LOAD_COUNT,
        remoteReader: suspend (relPath: String) -> String?,
    ): String {
        val selected = selectRelevant(topic, maxSkills.coerceIn(1, MAX_LAZY_LOAD_COUNT))
        if (selected.isEmpty()) return "Eşleşen araştırma becerisi bulunamadı."

        val sections = selected.map { entry ->
            val cached = readCachedBody(entry)
            val rawBody = cached ?: run {
                val fetched = if (entry.relPath.isNotBlank()) runCatching { remoteReader(entry.relPath) }.getOrNull() else null
                val body = fetched?.takeIf { it.isNotBlank() } ?: builtinFallbackBody(entry)
                writeCachedBody(entry, body)
                body
            }
            val safeBody = UntrustedDataBoundary.wrap("research_skill:${entry.name}", rawBody.take(MAX_SKILL_BODY_CHARS))
            "### ${entry.name} (${entry.repo})\n$safeBody"
        }
        return sections.joinToString("\n\n")
    }

    private fun readCachedBody(entry: ResearchSkillIndexEntry): String? {
        val key = entry.relPath.ifBlank { entry.name }.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val f = File(cacheDir, "$key.md")
        return if (f.exists() && f.length() > 0L) runCatching { f.readText() }.getOrNull() else null
    }

    private fun writeCachedBody(entry: ResearchSkillIndexEntry, body: String) {
        val key = entry.relPath.ifBlank { entry.name }.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        runCatching {
            cacheDir.mkdirs()
            File(cacheDir, "$key.md").writeText(body.take(MAX_SKILL_BODY_CHARS))
        }
    }

    private fun builtinFallbackBody(entry: ResearchSkillIndexEntry): String = when {
        entry.name.contains("last30days") -> """
            # last30days-skill
            Son 30 günün topluluk tartışmalarını (Reddit, X, HackerNews, YouTube, GitHub) tarayıp
            en az 2 bağımsız kaynakla çapraz doğrula. Her bulguya tarih (YYYY-MM-DD), tıklanabilir URL
            ve güven derecesi (YÜKSEK/ORTA/DÜŞÜK) ekle.
        """.trimIndent()
        entry.name.contains("literature") -> """
            # literature-review
            Konuyu alt sorulara böl, birincil doküman ve akademik/mühendislik kaynaklarını `fetch_md`
            ve `web_search` ile oku, doğrulanmış atıfları URL ve tarih ile listele.
        """.trimIndent()
        else -> """
            # ${entry.name}
            ${entry.oneLineSummary}
            Çıktıda mutlaka kaynak URL, tarih ve güven derecesi belirt.
        """.trimIndent()
    }

    companion object {
        const val MAX_LAZY_LOAD_COUNT = 3
        const val MAX_PROMPT_INDEX_ENTRIES = 20
        const val MAX_SKILL_BODY_CHARS = 12_000
        const val REPO_LAST30DAYS = "https://github.com/mvanhorn/last30days-skill"
        const val REPO_SCIENTIFIC = "https://github.com/K-Dense-AI/scientific-agent-skills"

        fun builtinSeedIndex(): List<ResearchSkillIndexEntry> = listOf(
            ResearchSkillIndexEntry(
                name = "last30days-skill",
                repo = "mvanhorn/last30days-skill",
                oneLineSummary = "Son 30 günün Reddit/X/YouTube/HN/GitHub topluluk gündemi ve çapraz doğrulama",
                relPath = "last30days-skill/SKILL.md",
            ),
            ResearchSkillIndexEntry(
                name = "literature-review",
                repo = "K-Dense-AI/scientific-agent-skills",
                oneLineSummary = "Sistematik literatür taraması, çoklu kaynak sentezi ve doğrulanmış atıf",
                relPath = "scientific-agent-skills/skills/literature-review/SKILL.md",
            ),
            ResearchSkillIndexEntry(
                name = "research-lookup",
                repo = "K-Dense-AI/scientific-agent-skills",
                oneLineSummary = "Güncel teknik ve bilimsel kaynak arama, birincil belge doğrulama",
                relPath = "scientific-agent-skills/skills/research-lookup/SKILL.md",
            ),
        )
    }
}
