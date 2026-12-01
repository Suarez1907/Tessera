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
        /** Bayat/eksik indeksten gelen notlar: commit DURDURULMAZ, doğrulama VPS derlemesine bırakılır. */
        val warnings: List<String> = emptyList(),
    ) {
        val blocked: Boolean get() = violations.isNotEmpty()

        fun summary(): String = buildString {
            if (violations.isNotEmpty()) {
                appendLine("SymbolContractGuard (${violations.size} imza/sembol ihlali):")
                violations.take(10).forEach { v ->
                    appendLine("- ${v.path} [${v.symbolOrImport}]: ${v.detail}")
                    if (v.suggestion.isNotBlank()) appendLine("  Öneri: ${v.suggestion}")
                }
            }
            if (warnings.isNotEmpty()) {
                appendLine("SymbolContractGuard uyarı (${warnings.size}; commit durdurulmadı, doğrulama derlemeye bırakıldı):")
                warnings.take(6).forEach { appendLine("- $it") }
            }
        }.trim()
    }

    fun check(changes: List<Triple<String, String?, String?>>): Report {
        if (changes.isEmpty()) return Report(emptyList())
        // Yamadan ÖNCEKİ indeks boşsa indeks bayat/eksik: yanlış-red vermemek için yalnızca uyarılır.
        val stale = graph.sources().isEmpty()

        // 1) Aynı yamadaki yeni/değişmiş Kotlin/Java dosyalarını ANLIK indeksle: aynı dalda eklenen
        //    sınıflar "tanımsız" sanılıp commit bloklanmaz. Sahte sha, gerçek blob sha'sından farklıdır;
        //    bir sonraki gerçek tazeleme dosyayı yeniden ayrıştırır.
        for ((path, _, after) in changes) {
            if (after == null || (!path.endsWith(".kt", true) && !path.endsWith(".java", true))) continue
            runCatching { indexer.update(path, "patch:${after.hashCode()}", after) }
        }

        val out = ArrayList<Violation>()
        val warns = ArrayList<String>()
        if (stale) {
            warns += "Sembol indeksi boş/bayat (0 dosya); içe aktarma doğrulaması VPS derlemesine (compileDebugKotlin/QuickCheck) bırakıldı."
        }

        // 2) Paket + tip sözlüğü (indeks + aynı yamadaki dosyalar): import yolu bunun üstünden doğrulanır.
        val symbolsByPkg = HashMap<String, MutableSet<String>>()
        val knownPkgs = HashSet<String>()
        for ((path, src) in graph.sources()) {
            if (path.isBlank() || src.isBlank()) continue
            val pkg = src.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")?.substringBefore("//")?.trim()?.trimEnd(';').orEmpty()
            if (pkg.isNotBlank()) knownPkgs += pkg
            for (m in TYPE_DECL.findAll(src)) {
                symbolsByPkg.getOrPut(m.groupValues[2]) { LinkedHashSet() }.add(
                    if (pkg.isBlank()) m.groupValues[2] else "$pkg.${m.groupValues[2]}",
                )
            }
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
            if (after == null || (!path.endsWith(".kt", true) && !path.endsWith(".java", true))) continue
            for (line in after.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("import com.suarez.coder.")) continue
                val clean = trimmed.removePrefix("import ").substringBefore(" as ").trim().trimEnd(';')
                if (clean.endsWith(".*")) continue
                val leaf = clean.substringAfterLast('.')
                // Üst düzey fonksiyon/extension importlarını ve üretilen sınıfları atla
                if (leaf.firstOrNull()?.isLowerCase() == true || leaf == "R" || leaf == "BuildConfig") continue
                val pkgOfImport = clean.substringBeforeLast('.')
                val allMatches = (indexer.searchSymbol(leaf) + symbolsByPkg[leaf].orEmpty()).distinct()
                if (allMatches.isNotEmpty() && clean !in allMatches) {
                    out += Violation(
                        path = path,
                        symbolOrImport = clean,
                        detail = "'$clean' proje sembol indeksinde bulunamadı.",
                        suggestion = "Doğru paket: ${allMatches.joinToString(" veya ")}",
                    )
                    continue
                }
                if (allMatches.isEmpty() && pkgOfImport in knownPkgs) {
                    out += Violation(
                        path = path,
                        symbolOrImport = clean,
                        detail = "'$clean' proje sembol indeksinde bulunamadı.",
                        suggestion = "Mevcut pakette bu adla bir tip tanımlı değil.",
                    )
                    continue
                }
                // Paket indekste hiç yok: bayat indeks olabilir; körlemesine engellemek yerine derlemeye bırak.
                if (allMatches.isEmpty()) {
                    warns += "$path: '$clean' doğrulanamadı (hedef paket indekste yok); commit durdurulmadı, doğrulama VPS derlemesine bırakıldı."
                }
            }
        }

        // İndeks boş/bayat: bulgular bloklamaz, uyarıya döner (yanlış-red önlenir).
        return if (stale) {
            Report(emptyList(), warns + out.map { "${it.path}: ${it.symbolOrImport} - ${it.detail} (indeks bayat: derleme sonucu bekleniyor)" })
        } else {
            Report(out, warns)
        }
    }

    companion object {
        private val TYPE_DECL = Regex("""\b(class|interface|object|enum\s+class)\s+([A-Za-z_][A-Za-z0-9_]*)""")
    }
}
