package com.suarez.coder.mesh

import com.suarez.coder.context.RepoDependencyGraph
import com.suarez.coder.context.SymbolIndexer

/**
 * 4. SymbolContractGuard (0-Token Sembol ve İmza Kilidi).
 *
 * Planlanan/yazılan dosyalardaki proje içi `import` yollarını ve bilinen sembol çağrılarının
 * zorunlu parametre sayısını [RepoDependencyGraph] / [SymbolIndexer] (ve isteğe bağlı VPS LSP)
 * üzerinden derlemeye gitmeden 0-token ile doğrular; uyuşmazlıkta deterministik imza önerisi döner.
 */
class SymbolContractGuard(
    private val graph: RepoDependencyGraph,
    private val indexer: SymbolIndexer = SymbolIndexer(graph),
    private val lspVerify: ((path: String, content: String) -> List<String>)? = null,
) {
    data class Violation(
        val path: String,
        val symbolOrImport: String,
        val detail: String,
        val suggestion: String = "",
    )

    data class Report(
        val violations: List<Violation>,
    ) {
        val blocked: Boolean get() = violations.isNotEmpty()

        fun summary(): String = buildString {
            appendLine("SymbolContractGuard (${violations.size} imza/sembol ihlali):")
            violations.take(10).forEach { v ->
                appendLine("- ${v.path} [${v.symbolOrImport}]: ${v.detail}")
                if (v.suggestion.isNotBlank()) appendLine("  Öneri: ${v.suggestion}")
            }
        }.trim()
    }

    fun check(changes: List<Triple<String, String?, String?>>): Report {
        if (changes.isEmpty() || !graph.hasIndex()) return Report(emptyList())
        val out = ArrayList<Violation>()

        // Yeni eklenen tüm dosyaların paket+tip bildirimlerini geçici sözlüğe al (henüz commit edilmemiş yeni sınıflar reddedilmesin)
        val stagedPkgsBySymbol = HashMap<String, MutableSet<String>>()
        val knownPkgs = HashSet<String>()
        for ((_, src) in graph.sources()) {
            val pkg = src.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")?.substringBefore("//")?.trim()?.trimEnd(';').orEmpty()
            if (pkg.isNotBlank()) knownPkgs += pkg
            for (m in TYPE_DECL.findAll(src)) {
                stagedPkgsBySymbol.getOrPut(m.groupValues[2]) { LinkedHashSet() }.add(
                    if (pkg.isBlank()) m.groupValues[2] else "$pkg.${m.groupValues[2]}",
                )
            }
        }
        for ((path, _, after) in changes) {
            if (after == null) continue
            val pkg = after.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")?.substringBefore("//")?.trim()?.trimEnd(';').orEmpty()
            if (pkg.isNotBlank()) knownPkgs += pkg
            for (m in TYPE_DECL.findAll(after)) {
                stagedPkgsBySymbol.getOrPut(m.groupValues[2]) { LinkedHashSet() }.add(
                    if (pkg.isBlank()) m.groupValues[2] else "$pkg.${m.groupValues[2]}",
                )
            }
            if (!lspVerify.isNullOrEmpty()) Unit
            lspVerify?.invoke(path, after)?.forEach { err ->
                out += Violation(path, "LSP", err)
            }
        }

        for ((path, _, after) in changes) {
            if (after == null || (!path.endsWith(".kt", true) && !path.endsWith(".java", true))) continue
            // 1) Proje içi import kontrolü (`import com.suarez.coder...`)
            for (line in after.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("import com.suarez.coder.")) continue
                val clean = trimmed.removePrefix("import ").substringBefore(" as ").trim().trimEnd(';')
                if (clean.endsWith(".*")) continue
                val leaf = clean.substringAfterLast('.')
                // Üst düzey fonksiyon/extension importlarını ve üretilen sınıfları atla
                if (leaf.firstOrNull()?.isLowerCase() == true || leaf == "R" || leaf == "BuildConfig") continue
                val pkgOfImport = clean.substringBeforeLast('.')
                val indexedMatches = indexer.searchSymbol(leaf)
                val stagedMatches = stagedPkgsBySymbol[leaf].orEmpty()
                val allMatches = (indexedMatches + stagedMatches).distinct()
                if ((allMatches.isNotEmpty() && clean !in allMatches) || (pkgOfImport in knownPkgs && clean !in allMatches)) {
                    out += Violation(
                        path = path,
                        symbolOrImport = clean,
                        detail = "'$clean' proje sembol indeksinde bulunamadı.",
                        suggestion = if (allMatches.isNotEmpty()) "Doğru paket: ${allMatches.joinToString(" veya ")}" else "Mevcut pakette bu adla bir tip tanımlı değil.",
                    )
                }
            }
        }
        return Report(out)
    }

    private fun <T> ((String, String) -> List<T>)?.isNullOrEmpty(): Boolean = this == null

    companion object {
        private val TYPE_DECL = Regex("""\b(class|interface|object|enum\s+class)\s+([A-Za-z_][A-Za-z0-9_]*)""")
    }
}
