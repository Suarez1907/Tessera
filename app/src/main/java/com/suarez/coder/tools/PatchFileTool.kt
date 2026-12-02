package com.suarez.coder.tools

import com.suarez.coder.diff.SearchReplace
import org.json.JSONArray
import org.json.JSONObject

/**
 * Cerrahi Search & Replace yaması (`patch_file` aracı).
 * Mevcut dosyalarda tüm dosyayı baştan yazmak yerine yalnızca değişen satırları yamayarak
 * 4x-5x hız kazandırır ve EOF kesilmelerini bitirir.
 *
 * Tekli kullanım: `patch_file(path, old_block, new_block)`
 * Çoklu kullanım: `patch_file(path, patches=[{old_block, new_block}, ...])`
 */
object PatchFileTool {

    data class PatchBlock(val oldBlock: String, val newBlock: String)

    data class ApplyResult(
        val ok: Boolean,
        val content: String = "",
        val appliedCount: Int = 0,
        val linesAdded: Int = 0,
        val linesRemoved: Int = 0,
        val error: String? = null,
    )

    fun parseBlocks(args: JSONObject): Pair<List<PatchBlock>, String?> {
        val patchesArr: JSONArray? = args.optJSONArray("patches")
            ?: args.optJSONArray("blocks")
            ?: args.optJSONArray("edits")
            ?: args.optJSONArray("hunks")
        if (patchesArr != null) {
            if (patchesArr.length() == 0) {
                return emptyList<PatchBlock>() to "'patches' dizisi boş olamaz."
            }
            val list = ArrayList<PatchBlock>(patchesArr.length())
            for (idx in 0 until patchesArr.length()) {
                val item = patchesArr.optJSONObject(idx)
                    ?: return emptyList<PatchBlock>() to "'patches[$idx]' bir JSON nesnesi olmalı."
                val oldBlock = pickFirstString(item, "old_block", "old_text", "search", "old", "find")
                    ?: return emptyList<PatchBlock>() to "'patches[$idx].old_block' gerekli ve boş olamaz."
                if (oldBlock.isEmpty()) {
                    return emptyList<PatchBlock>() to "'patches[$idx].old_block' boş olamaz."
                }
                val newBlock = pickFirstStringNullable(item, "new_block", "new_text", "replace", "new", "replacement") ?: ""
                list += PatchBlock(oldBlock, newBlock)
            }
            return list to null
        }

        val oldSingle = pickFirstString(args, "old_block", "old_text", "search", "old", "find")
            ?: return emptyList<PatchBlock>() to "'old_block' (veya çoklu blok için 'patches') parametresi gerekli."
        if (oldSingle.isEmpty()) {
            return emptyList<PatchBlock>() to "'old_block' boş olamaz; yeni dosya için github_write_files kullan."
        }
        val newSingle = pickFirstStringNullable(args, "new_block", "new_text", "replace", "new", "replacement") ?: ""
        return listOf(PatchBlock(oldSingle, newSingle)) to null
    }

    /**
     * Tüm blokları atomik uygular: tek bir blok bile benzersiz eşleşmezse dosya hiç değişmez.
     */
    fun applyBlocks(original: String, blocks: List<PatchBlock>): ApplyResult {
        if (blocks.isEmpty()) {
            return ApplyResult(ok = false, error = "Uygulanacak yama bloğu yok.")
        }
        val usesCrlf = original.contains("\r\n")
        val normalizedOrig = original.replace("\r\n", "\n")
        var working = normalizedOrig

        blocks.forEachIndexed { idx, rawBlock ->
            val blockNo = idx + 1
            val oldNorm = rawBlock.oldBlock.replace("\r\n", "\n")
            val newNorm = rawBlock.newBlock.replace("\r\n", "\n")
            if (oldNorm.isEmpty()) {
                return ApplyResult(ok = false, error = "Blok #$blockNo için 'old_block' boş olamaz.")
            }

            // Katman 1: Birebir alt dize eşleşmesi (benzersiz olmalı)
            val exactOffsets = allExactOccurrences(working, oldNorm)
            if (exactOffsets.size == 1) {
                val at = exactOffsets[0]
                working = working.substring(0, at) + newNorm + working.substring(at + oldNorm.length)
                return@forEachIndexed
            }
            if (exactOffsets.size > 1) {
                return ApplyResult(
                    ok = false,
                    error = "Blok #$blockNo dosyada ${exactOffsets.size} kez geçiyor; benzersiz eşleşme için etrafından 2-3 satır daha bağlam ekle.",
                )
            }

            // Katman 2 & 3: Satır bazlı esnek eşleşme (önce trailing whitespace, sonra girinti-duyarsız)
            val fileLines = working.split("\n")
            val oldLines = oldNorm.split("\n")
            val newLines = if (newNorm.isEmpty()) emptyList() else newNorm.split("\n")

            val rtrimMatches = findLineMatches(fileLines, oldLines) { a, b ->
                a.trimEnd() == b.trimEnd()
            }
            if (rtrimMatches.size == 1) {
                working = replaceLineRange(fileLines, rtrimMatches[0], oldLines.size, newLines).joinToString("\n")
                return@forEachIndexed
            }
            if (rtrimMatches.size > 1) {
                return ApplyResult(
                    ok = false,
                    error = "Blok #$blockNo (satır sonu boşluğu göz ardı edildiğinde) dosyada ${rtrimMatches.size} kez eşleşti; bağlamı genişlet.",
                )
            }

            val trimMatches = findLineMatches(fileLines, oldLines) { a, b ->
                a.trim() == b.trim()
            }
            if (trimMatches.size == 1) {
                val startIdx = trimMatches[0]
                val reindented = applyIndentDelta(fileLines[startIdx], oldLines.first(), newLines)
                working = replaceLineRange(fileLines, startIdx, oldLines.size, reindented).joinToString("\n")
                return@forEachIndexed
            }
            if (trimMatches.size > 1) {
                return ApplyResult(
                    ok = false,
                    error = "Blok #$blockNo (girinti göz ardı edildiğinde) dosyada ${trimMatches.size} kez eşleşti; bağlamı genişlet.",
                )
            }

            val hint = bestLineHint(fileLines, oldLines)
            return ApplyResult(
                ok = false,
                error = "Blok #$blockNo dosyada bulunamadı$hint. Dosyayı github_read_file ile okuyup mevcut satırları birebir ver.",
            )
        }

        val finalContent = if (usesCrlf) working.replace("\n", "\r\n") else working
        val (added, removed) = SearchReplace.lineDelta(original, finalContent)
        return ApplyResult(
            ok = true,
            content = finalContent,
            appliedCount = blocks.size,
            linesAdded = added,
            linesRemoved = removed,
        )
    }

    /** Diff görüntüleyici için SEARCH/REPLACE metnine dönüştürür. */
    fun toSearchReplaceMarkdown(path: String, args: JSONObject): String? {
        val (blocks, err) = parseBlocks(args)
        if (err != null || blocks.isEmpty()) return null
        return buildString {
            blocks.forEach { b ->
                appendLine(path)
                appendLine("<<<<<<< SEARCH")
                appendLine(b.oldBlock)
                appendLine("=======")
                appendLine(b.newBlock)
                appendLine(">>>>>>> REPLACE")
            }
        }
    }

    private fun pickFirstString(obj: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                val v = obj.optString(k)
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    private fun pickFirstStringNullable(obj: JSONObject, vararg keys: String): String? {
        for (k in keys) {
            if (obj.has(k) && !obj.isNull(k)) {
                return obj.optString(k)
            }
        }
        return null
    }

    private fun allExactOccurrences(haystack: String, needle: String): List<Int> {
        val hits = ArrayList<Int>(2)
        var idx = haystack.indexOf(needle)
        while (idx >= 0) {
            hits += idx
            idx = haystack.indexOf(needle, idx + needle.length.coerceAtLeast(1))
        }
        return hits
    }

    private inline fun findLineMatches(
        fileLines: List<String>,
        oldLines: List<String>,
        eq: (String, String) -> Boolean,
    ): List<Int> {
        if (oldLines.isEmpty() || oldLines.size > fileLines.size) return emptyList()
        val hits = ArrayList<Int>(2)
        val limit = fileLines.size - oldLines.size
        for (start in 0..limit) {
            var matched = true
            for (j in oldLines.indices) {
                if (!eq(fileLines[start + j], oldLines[j])) {
                    matched = false
                    break
                }
            }
            if (matched) hits += start
        }
        return hits
    }

    private fun replaceLineRange(
        fileLines: List<String>,
        start: Int,
        oldCount: Int,
        newLines: List<String>,
    ): List<String> = fileLines.subList(0, start) + newLines + fileLines.subList(start + oldCount, fileLines.size)

    private fun applyIndentDelta(fileLine: String, oldLine: String, newLines: List<String>): List<String> {
        val fileIndent = leadingWs(fileLine)
        val oldIndent = leadingWs(oldLine)
        if (fileIndent == oldIndent) return newLines
        return newLines.map { line ->
            if (line.isBlank()) line
            else if (oldIndent.isNotEmpty() && line.startsWith(oldIndent)) fileIndent + line.removePrefix(oldIndent)
            else if (oldIndent.isEmpty()) fileIndent + line
            else line
        }
    }

    private fun leadingWs(line: String): String {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        return line.substring(0, i)
    }

    private fun bestLineHint(fileLines: List<String>, oldLines: List<String>): String {
        val anchor = oldLines.firstOrNull { it.trim().length >= 4 }?.trim() ?: return ""
        val tokens = anchor.split(Regex("\\W+")).filter { it.length >= 3 }.toSet()
        if (tokens.isEmpty()) return ""
        var bestLine = -1
        var bestScore = 0
        fileLines.forEachIndexed { idx, line ->
            val lt = line.trim()
            if (lt.isEmpty()) return@forEachIndexed
            val lineTokens = lt.split(Regex("\\W+")).filter { it.length >= 3 }.toSet()
            val overlap = tokens.count { it in lineTokens }
            if (overlap > bestScore) {
                bestScore = overlap
                bestLine = idx + 1
            }
        }
        return if (bestLine > 0 && bestScore > 0) " (en yakın satır ~$bestLine)" else ""
    }
}
