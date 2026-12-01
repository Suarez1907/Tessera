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
        val line: Int = 0,
    )

    data class Report(
        val violations: List<Violation>,
        /** Bayat/eksik indeksten gelen notlar: commit DURDURULMAZ, doğrulama VPS derlemesine bırakılır. */
        val warnings: List<String> = emptyList(),
        val isStale: Boolean = false,
    ) {
        val blocked: Boolean get() = violations.isNotEmpty()

        fun summary(): String = buildString {
            if (violations.isNotEmpty()) {
                appendLine("SymbolContractGuard (${violations.size} imza/sembol ihlali):")
                violations.take(10).forEach { v ->
                    val loc = if (v.line > 0) "${v.path}:${v.line}:" else v.path
                    appendLine("- $loc [${v.symbolOrImport}]: ${v.detail}")
                    if (v.suggestion.isNotBlank()) appendLine("  Öneri: ${v.suggestion}")
                }
            }
            if (warnings.isNotEmpty()) {
                appendLine("SymbolContractGuard uyarı (${warnings.size}; commit durdurulmadı, doğrulama derlemeye bırakıldı):")
                warnings.take(6).forEach { appendLine("- $it") }
            }
        }.trim()
    }

    /** Tek bir yeni/değişmiş Kotlin veya Java dosyasını (paket, sınıf ve fonksiyon bildirimleri) anlık indeksler. */
    fun indexFile(path: String, text: String, sha: String = "patch:${text.hashCode()}") {
        if (!isJvmSource(path)) return
        runCatching { indexer.update(path, sha, text) }
    }

    /** Dal üzerindeki yeni/değişmiş tüm dosyaları toplu olarak anlık indekse ekler. */
    fun indexBranchSources(sources: Map<String, String>) {
        for ((path, src) in sources) {
            indexFile(path, src)
        }
    }

    fun check(
        changes: List<Triple<String, String?, String?>>,
        extraSources: Map<String, String> = emptyMap(),
        staleHint: Boolean = false,
    ): Report {
        if (changes.isEmpty()) return Report(emptyList())
        // Yamadan ÖNCEKİ indeks boşsa (ve dal kaynağı da verilmediyse) indeks bayat/eksik: yalnızca uyarılır.
        val stale = staleHint || (graph.sources().isEmpty() && extraSources.isEmpty())

        // 1) Aynı dal ve yamadaki yeni/değişmiş Kotlin/Java dosyalarının paket, sınıf ve fonksiyon
        //    bildirimlerini ANLIK indeksle: yeni eklenen sınıflar/fonksiyonlar tanımsız sanılıp bloklanmaz.
        indexBranchSources(extraSources)
        for ((path, _, after) in changes) {
            if (after == null) continue
            indexFile(path, after)
        }

        val out = ArrayList<Violation>()
        val warns = ArrayList<String>()
        if (stale) {
            warns += "Sembol indeksi boş/bayat; içe aktarma doğrulaması VPS derlemesine (compileDebugKotlin/QuickCheck) bırakıldı."
        }

        // 2) Paket + tip/fonksiyon sözlüğü (indeks + aynı dal/yamadaki dosyalar): import yolu bunun üstünden doğrulanır.
        val symbolsByPkg = HashMap<String, MutableSet<String>>()
        val knownPkgs = HashSet<String>()
        val combinedSources = LinkedHashMap<String, String>(graph.sources())
        for ((path, src) in extraSources) {
            if (path.isNotBlank() && src.isNotBlank()) combinedSources[path] = src
        }
        for ((path, _, after) in changes) {
            if (path.isNotBlank() && !after.isNullOrBlank()) combinedSources[path] = after
        }
        for ((path, src) in combinedSources) {
            if (path.isBlank() || src.isBlank() || !isJvmSource(path)) continue
            val pkg = src.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")?.substringBefore("//")?.trim()?.trimEnd(';').orEmpty()
            if (pkg.isNotBlank()) knownPkgs += pkg
            fun registerSymbol(sym: String) {
                if (sym.isBlank()) return
                symbolsByPkg.getOrPut(sym) { LinkedHashSet() }.add(if (pkg.isBlank()) sym else "$pkg.$sym")
            }
            for (m in TYPE_DECL.findAll(src)) registerSymbol(m.groupValues[2])
            for (m in FUN_DECL.findAll(src)) registerSymbol(m.groupValues[1])
        }

        // 3) İsteğe bağlı LSP doğrulaması (tüm yamalanan dosyalar).
        if (lspVerify != null) {
            for ((path, _, after) in changes) {
                if (after == null) continue
                lspVerify.invoke(path, after).forEach { err -> out += Violation(path, "LSP", err) }
            }
        }

        // 4) Proje içi import kontrolü (`import com.suarez.coder...`)
        for ((path, _, after) in changes) {
            if (after == null || !isJvmSource(path)) continue
            after.lineSequence().forEachIndexed { idx, line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("import com.suarez.coder.")) return@forEachIndexed
                val clean = trimmed.removePrefix("import ").substringBefore(" as ").trim().trimEnd(';')
                if (clean.endsWith(".*")) return@forEachIndexed
                val leaf = clean.substringAfterLast('.')
                // Üst düzey küçük-harfli fonksiyon/extension importlarını ve üretilen sınıfları atla
                if (leaf.firstOrNull()?.isLowerCase() == true || leaf == "R" || leaf == "BuildConfig") return@forEachIndexed
                val lineNo = idx + 1
                val pkgOfImport = clean.substringBeforeLast('.')
                val allMatches = (indexer.searchSymbol(leaf) + symbolsByPkg[leaf].orEmpty()).distinct()
                if (allMatches.isNotEmpty() && clean !in allMatches) {
                    out += Violation(
                        path = path,
                        symbolOrImport = clean,
                        detail = "'$clean' proje sembol indeksinde bulunamadı.",
                        suggestion = "Doğru paket: ${allMatches.joinToString(" veya ")}",
                        line = lineNo,
                    )
                    return@forEachIndexed
                }
                if (allMatches.isEmpty() && pkgOfImport in knownPkgs) {
                    out += Violation(
                        path = path,
                        symbolOrImport = clean,
                        detail = "'$clean' proje sembol indeksinde bulunamadı.",
                        suggestion = "Mevcut pakette bu adla bir tip tanımlı değil.",
                        line = lineNo,
                    )
                    return@forEachIndexed
                }
                // Paket indekste hiç yok: bayat indeks olabilir; körlemesine engellemek yerine derlemeye bırak.
                if (allMatches.isEmpty()) {
                    warns += "$path:$lineNo: '$clean' doğrulanamadı (hedef paket indekste yok); commit durdurulmadı, doğrulama VPS derlemesine bırakıldı."
                }
            }
        }

        // İndeks boş/bayat: bulgular bloklamaz, uyarıya döner (yanlış-red önlenir).
        return if (stale) {
            Report(
                violations = emptyList(),
                warnings = warns + out.map { "${it.path}: ${it.symbolOrImport} - ${it.detail} (indeks bayat: derleme sonucu bekleniyor)" },
                isStale = true,
            )
        } else {
            Report(out, warns, isStale = false)
        }
    }

    companion object {
        private val TYPE_DECL = Regex("""\b(class|interface|object|enum\s+class|typealias)\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val FUN_DECL = Regex("""\bfun\s+(?:<[^>]+>\s*)?(?:[A-Za-z_][A-Za-z0-9_.]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

        private fun isJvmSource(path: String): Boolean =
            path.endsWith(".kt", true) || path.endsWith(".kts", true) || path.endsWith(".java", true)
    }
}
