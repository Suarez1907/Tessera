package com.suarez.coder.evolution

/**
 * Ayni uzantidaki repo dosyasindan kisa bir ornek (<= 25 satir) cikarip
 * kucuk modele dinamik baglam olarak verir. Model cagrisi yapmaz.
 */
object RepoExemplarInjector {

    data class Exemplar(val path: String, val snippet: String, val lineCount: Int)

    const val MAX_LINES = 25

    /** Hedef dosyayla ayni uzantidaki en uygun ornegi bulur; yoksa null. */
    fun find(path: String, repoFiles: Map<String, String>, maxLines: Int = MAX_LINES): Exemplar? {
        val target = path.trim().trim('/')
        if (target.isEmpty()) return null
        val extension = target.substringAfterLast('.', "")
        if (extension.isEmpty()) return null
        val directory = target.substringBeforeLast('/', "")
        val candidates = repoFiles.entries
            .filter { it.key.trim('/') != target }
            .filter { it.key.substringAfterLast('.', "") == extension }
            .filter { it.value.isNotBlank() }
            .sortedWith(
                compareBy<Map.Entry<String, String>>(
                    { if (it.key.trim('/').substringBeforeLast('/', "") == directory) 0 else 1 },
                    { it.key },
                ),
            )
        for (candidate in candidates) {
            val snippet = excerpt(candidate.value, maxLines)
            if (snippet.isNotBlank()) {
                return Exemplar(candidate.key.trim('/'), snippet, snippet.lines().size)
            }
        }
        return null
    }

    /** Baglam metni; ornek yoksa null (statik baglam degismez). */
    fun context(path: String, repoFiles: Map<String, String>, maxLines: Int = MAX_LINES): String? {
        val exemplar = find(path, repoFiles, maxLines) ?: return null
        return "Ornek (${exemplar.path}):\n" + exemplar.snippet
    }

    private fun excerpt(text: String, maxLines: Int): String {
        val limit = maxLines.coerceAtLeast(1)
        val out = ArrayList<String>()
        for (line in text.lines()) {
            if (out.size >= limit) break
            out.add(line)
        }
        return out.joinToString("\n").trimEnd()
    }
}
