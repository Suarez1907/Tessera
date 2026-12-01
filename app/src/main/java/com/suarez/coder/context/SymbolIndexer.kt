package com.suarez.coder.context

/**
 * Entry point named by the phase-3 spec. Indexing stays in [RepoDependencyGraph]: only a changed SHA is reparsed.
 */
class SymbolIndexer(val graph: RepoDependencyGraph = RepoDependencyGraph()) {
    private val texts = LinkedHashMap<String, String>()

    fun update(path: String, sha: String, text: String): Boolean {
        texts[path] = text
        return graph.update(path, sha, text)
    }

    /** Adı tam eşleşen (case-sensitive) sınıf/tip/fonksiyon sembollerinin tam adlarını (pkg.Name) toplar. */
    fun searchSymbol(name: String): List<String> {
        val out = ArrayList<String>()
        val esc = Regex.escape(name)
        val declRe = Regex(
            "(?:class|interface|object|enum\\s+class|typealias)\\s+$esc\\b|" +
                "\\bfun\\s+(?:<[^>]+>\\s*)?(?:[A-Za-z_][A-Za-z0-9_.]*\\.)?$esc\\s*\\(",
        )
        val allSources = LinkedHashMap<String, String>(graph.sources())
        allSources.putAll(texts)
        for ((_, text) in allSources) {
            if (!declRe.containsMatchIn(text)) continue
            val pkg = text.lineSequence()
                .firstOrNull { it.trim().startsWith("package ") }
                ?.trim()?.substringAfter("package ")?.substringBefore("//")?.trim()?.trim(';').orEmpty()
            out.add(if (pkg.isBlank()) name else "$pkg.$name")
        }
        return out.distinct()
    }

    fun isProjectPackage(importLine: String, expectedRoot: String): Boolean {
        val fq = importLine.trim()
            .removePrefix("import ")
            .substringBeforeLast('.')
            .trim()
        val root = expectedRoot.trim().trimEnd('.', '.')
        return fq.startsWith("com.suarez.coder.") && fq.startsWith(root)
    }

    fun symbols(path: String): List<RepoDependencyGraph.Symbol> = graph.symbolsOf(path)

    /** Compact `kind name:line` list. No model call. */
    fun format(path: String): String {
        val rows = symbols(path)
        if (rows.isEmpty()) return "Sembol yok: $path"
        return rows.joinToString("\n", prefix = "$path\n") { s ->
            val params = if (s.requiredParams >= 0) " zorunlu=${s.requiredParams}" else ""
            "${s.kind} ${s.name}:${s.line}$params"
        }
    }
}
