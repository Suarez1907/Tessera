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

    /** Adı tam eşleşen (case-sensitive) sembollerin tam adlarını (pkg.Name) tüm bilinen path'lerden toplar. */
    fun searchSymbol(name: String): List<String> {
        val out = ArrayList<String>()
        val declRe = Regex("(class|interface|object|enum class)\\s+" + Regex.escape(name) + "\\b")
        for ((path, text) in texts) {
            if (!declRe.containsMatchIn(text)) continue
            val pkg = text.lineSequence()
                .firstOrNull { it.trim().startsWith("package ") }
                ?.trim()?.substringAfter("package ")?.trim()?.trim(';').orEmpty()
            out.add(if (pkg.isBlank()) name else pkg + "." + name)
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
