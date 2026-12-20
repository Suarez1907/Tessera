package com.suarez.coder.council

import org.json.JSONArray
import org.json.JSONObject

/**
 * P35a: read-only evidence for a Konsey debate, such as files of a repo, a pull request diff or a review pack.
 *
 * Every seat reads the whole pack. There is no cap on how much a seat reviews: the pack is only cut into pages that
 * fit in one model call, each page is read in its own call, and the seat writes notes for it. The notes, not the raw
 * text, go into the seat's first-round prompt, so a pack larger than any context window can still be read in full.
 * The council never writes anything.
 */
data class CouncilEvidenceDoc(
    val path: String,
    val content: String,
)

data class CouncilEvidencePack(
    val title: String,
    val docs: List<CouncilEvidenceDoc>,
    /**
     * Characters of document text in one page, so a single call stays inside the model's context window. It is not a
     * review limit: every page is read. About 3.5 characters make one token.
     */
    val pageCharLimit: Int = DEFAULT_PAGE_CHAR_LIMIT,
) {
    companion object {
        const val DEFAULT_PAGE_CHAR_LIMIT = 240_000
        const val MIN_PAGE_CHAR_LIMIT = 4_000
        const val MAX_PAGE_CHAR_LIMIT = 1_500_000
    }
}

data class CouncilEvidencePage(
    val index: Int,
    val count: Int,
    /** "path" for a whole document, or "path (bölüm 2/3)" for a part of a document longer than a page. */
    val parts: List<CouncilEvidenceDoc>,
) {
    fun chars(): Int = parts.sumOf { it.content.length }
}

data class CouncilEvidencePlan(
    val title: String,
    val manifest: List<Pair<String, Int>>,
    val pages: List<CouncilEvidencePage>,
) {
    fun totalChars(): Long = manifest.sumOf { it.second.toLong() }
}

/**
 * P-6: the evidence notes of one debate agenda, kept in [KonseyState] so a restart restores each seat's Round 1
 * prompt exactly. Holds no document text: the manifest and each seat's notes are enough to render the block again.
 */
data class CouncilEvidenceNotes(
    val title: String,
    val manifest: List<Pair<String, Int>>,
    val pageCount: Int,
    /** Seat id to that seat's note per page, in page order. A null entry is a page the seat could not note. */
    val notesBySeat: Map<String, List<String?>>,
) {
    fun toJson(): JSONObject {
        val manifestArr = JSONArray()
        manifest.forEach { (path, chars) ->
            manifestArr.put(JSONObject().put("path", path).put("chars", chars))
        }
        val notesObj = JSONObject()
        notesBySeat.forEach { (seatId, notes) ->
            val arr = JSONArray()
            notes.forEach { note -> arr.put(note ?: JSONObject.NULL) }
            notesObj.put(seatId, arr)
        }
        return JSONObject()
            .put("title", title)
            .put("pageCount", pageCount)
            .put("manifest", manifestArr)
            .put("notesBySeat", notesObj)
    }

    companion object {
        fun fromJson(obj: JSONObject?): CouncilEvidenceNotes? {
            if (obj == null) return null
            return runCatching {
                val manifestArr = obj.getJSONArray("manifest")
                val manifest = (0 until manifestArr.length()).map { i ->
                    val item = manifestArr.getJSONObject(i)
                    item.getString("path") to item.getInt("chars")
                }
                val notesObj = obj.getJSONObject("notesBySeat")
                val notesBySeat = LinkedHashMap<String, List<String?>>()
                notesObj.keys().forEach { seatId ->
                    val arr = notesObj.getJSONArray(seatId)
                    notesBySeat[seatId] = (0 until arr.length()).map { i -> if (arr.isNull(i)) null else arr.getString(i) }
                }
                CouncilEvidenceNotes(
                    title = obj.getString("title"),
                    manifest = manifest,
                    pageCount = obj.getInt("pageCount"),
                    notesBySeat = notesBySeat,
                )
            }.getOrNull()
        }
    }
}

object CouncilEvidencePacker {
    /** Cuts the pack into pages in path order. A document longer than a page is split into numbered parts. */
    fun plan(pack: CouncilEvidencePack): CouncilEvidencePlan {
        val limit = pack.pageCharLimit.coerceIn(CouncilEvidencePack.MIN_PAGE_CHAR_LIMIT, CouncilEvidencePack.MAX_PAGE_CHAR_LIMIT)
        val docs =
            pack.docs
                .filter { it.path.isNotBlank() && it.content.isNotBlank() }
                .distinctBy { it.path }
                .sortedBy { it.path }
        val pieces = ArrayList<CouncilEvidenceDoc>()
        for (doc in docs) {
            if (doc.content.length <= limit) {
                pieces += doc
            } else {
                val chunks = doc.content.chunked(limit)
                chunks.forEachIndexed { i, chunk -> pieces += CouncilEvidenceDoc("${doc.path} (bölüm ${i + 1}/${chunks.size})", chunk) }
            }
        }
        val raw = ArrayList<MutableList<CouncilEvidenceDoc>>()
        var current = ArrayList<CouncilEvidenceDoc>()
        var used = 0
        for (piece in pieces) {
            if (current.isNotEmpty() && used + piece.content.length > limit) {
                raw += current
                current = ArrayList()
                used = 0
            }
            current += piece
            used += piece.content.length
        }
        if (current.isNotEmpty()) raw += current
        return CouncilEvidencePlan(
            title = pack.title.trim().ifBlank { "İnceleme paketi" },
            manifest = docs.map { it.path to it.content.length },
            pages = raw.mapIndexed { i, parts -> CouncilEvidencePage(i + 1, raw.size, parts) },
        )
    }

    /** User prompt for one page-reading call. The seat answers with notes only. */
    fun renderPagePrompt(
        plan: CouncilEvidencePlan,
        page: CouncilEvidencePage,
        topic: String,
    ): String =
        buildString {
            appendLine("İNCELEME — SAYFA ${page.index}/${page.count} (salt okunur): ${plan.title}")
            appendLine("Konu: $topic")
            appendLine("Bu sayfayı oku ve yalnızca konuyla ilgili bulgularını not al: hatalar, riskler, eksikler, güçlü yanlar.")
            appendLine("Her bulguya dosya yolunu ve mümkünse satırı yaz. Sayfada önemli bir şey yoksa bunu tek satırla söyle.")
            page.parts.forEach { d ->
                appendLine()
                appendLine("===== ${d.path} =====")
                appendLine(d.content)
            }
            appendLine("===== SAYFA SONU =====")
        }

    /** The block added to a seat's first-round prompt: the full manifest and the seat's notes for every page. */
    fun renderNotesBlock(
        notes: CouncilEvidenceNotes,
        notesByPage: List<String?>,
    ): String =
        buildString {
            appendLine("İNCELEME MATERYALİ (salt okunur): ${notes.title}")
            appendLine("${notes.manifest.size} belgenin tamamını ${notes.pageCount} sayfada okudun. Belgeler:")
            notes.manifest.forEach { (path, chars) -> appendLine("- $path ($chars karakter)") }
            appendLine()
            appendLine("Sayfa sayfa kendi inceleme notların:")
            for (i in 0 until notes.pageCount) {
                val note = notesByPage.getOrNull(i)
                appendLine("— Sayfa ${i + 1}/${notes.pageCount}: ${note?.trim()?.ifBlank { null } ?: "okunamadı (model yanıt vermedi)"}")
            }
            appendLine("===== MATERYAL SONU =====")
        }

    /** Convenience for a freshly read plan: the notes record the seats wrote for it. */
    fun notesRecord(plan: CouncilEvidencePlan, notesBySeat: Map<String, List<String?>>): CouncilEvidenceNotes =
        CouncilEvidenceNotes(
            title = plan.title,
            manifest = plan.manifest,
            pageCount = plan.pages.size,
            notesBySeat = notesBySeat,
        )
}
