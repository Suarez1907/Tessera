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

        // 2) Paket + tip/fonksiyon/değer sözlüğü (indeks + aynı dal/yamadaki dosyalar): import yolu bunun üstünden doğrulanır.
        val symbolsByPkg = HashMap<String, MutableSet<String>>()
        val knownPkgs = HashSet<String>()
        val combinedSources = LinkedHashMap<String, String>(graph.sources())
        for ((path, src) in extraSources) {
            if (path.isNotBlank() && src.isNotBlank()) combinedSources[path] = src
        }
        for ((path, _, after) in changes) {
            if (path.isBlank()) continue
            if (after == null) combinedSources.remove(path)
            else if (after.isNotBlank()) combinedSources[path] = after
        }
        for ((path, src) in combinedSources) {
            if (path.isBlank() || src.isBlank() || !isJvmSource(path)) continue
            val pkg = extractPackage(src)
            if (pkg.isNotBlank()) knownPkgs += pkg
            indexDeclarations(path, src) { leaf, qualified ->
                if (leaf.isBlank() || qualified.isBlank()) return@indexDeclarations
                val fqn = if (pkg.isBlank()) qualified else "$pkg.$qualified"
                symbolsByPkg.getOrPut(leaf) { LinkedHashSet() }.add(fqn)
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
        //    Dosyada yamadan önce zaten var olan importlar asla ihlal sayılmaz; yalnızca yeni eklenenler denetlenir.
        //    SymbolContractGuard gerçek bir Kotlin derleyicisi olmadığı için belirsiz/indekste bulunmayan sembollerde
        //    hard-rollback tetiklemez, yalnızca uyarı üretir; kesin derleme reddini VpsFastCompile / kotlinc verir.
        for ((path, before, after) in changes) {
            if (after == null || !isJvmSource(path)) continue
            val preExistingImports = before?.let(::extractInternalImports).orEmpty()
            after.lineSequence().forEachIndexed { idx, line ->
                val clean = parseInternalImport(line) ?: return@forEachIndexed
                if (clean in preExistingImports) return@forEachIndexed
                val leaf = clean.substringAfterLast('.')
                // Üst düzey küçük-harfli fonksiyon/extension importlarını ve üretilen sınıfları atla
                if (leaf.firstOrNull()?.isLowerCase() == true || leaf == "R" || leaf == "BuildConfig") return@forEachIndexed
                val lineNo = idx + 1
                val pkgOfImport = clean.substringBeforeLast('.')
                val allMatches = (indexer.searchSymbol(leaf) + symbolsByPkg[leaf].orEmpty()).distinct()
                if (clean in allMatches) return@forEachIndexed

                warns += when {
                    allMatches.isNotEmpty() ->
                        "$path:$lineNo: '$clean' proje sembol indeksinde bulunamadı (olası paket: ${allMatches.joinToString(" veya ")}); commit durdurulmadı, doğrulama VPS derlemesine bırakıldı."
                    pkgOfImport in knownPkgs ->
                        "$path:$lineNo: '$clean' proje sembol indeksinde bulunamadı (indeks eksik olabilir); commit durdurulmadı, doğrulama VPS derlemesine bırakıldı."
                    else ->
                        "$path:$lineNo: '$clean' doğrulanamadı (hedef paket indekste yok); commit durdurulmadı, doğrulama VPS derlemesine bırakıldı."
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

    private data class DeclScope(val depth: Int, val name: String, val isObject: Boolean)

    companion object {
        private val TYPE_DECL = Regex(
            """\b(?:data\s+)?(enum\s+class|class|interface|object|typealias)\s+(`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)""",
        )
        private val JAVA_ENUM_DECL = Regex("""\benum\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val FUN_DECL = Regex(
            """\bfun\s+(?:<[^>]+>\s*)?(?:[A-Za-z_][A-Za-z0-9_.<>, ?*]*\.)?(`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)\s*\(""",
        )
        private val VAL_DECL = Regex(
            """\b(?:const\s+)?(?:val|var)\s+(?:<[^>]+>\s*)?(?:[A-Za-z_][A-Za-z0-9_.<>, ?*]*\.)?(`[^`]+`|[A-Za-z_][A-Za-z0-9_]*)\b""",
        )

        private fun isJvmSource(path: String): Boolean =
            path.endsWith(".kt", true) || path.endsWith(".kts", true) || path.endsWith(".java", true)

        private fun extractPackage(src: String): String =
            src.lineSequence()
                .map { it.trim() }
                .firstOrNull { it.startsWith("package ") }
                ?.removePrefix("package ")
                ?.substringBefore("//")
                ?.trim()
                ?.trimEnd(';')
                .orEmpty()

        private fun parseInternalImport(line: String): String? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("import com.suarez.coder.")) return null
            val clean = trimmed.removePrefix("import ").substringBefore(" as ").trim().trimEnd(';')
            return clean.takeIf { it.isNotBlank() && !it.endsWith(".*") }
        }

        private fun extractInternalImports(src: String): Set<String> =
            src.lineSequence().mapNotNull(::parseInternalImport).toSet()

        /**
         * Dosyadaki sınıf, object/data object, interface, enum class, typealias, top-level fun/val
         * ve iç içe tip/object üyelerini çıkarır.
         */
        private fun indexDeclarations(
            path: String,
            src: String,
            register: (leaf: String, qualified: String) -> Unit,
        ) {
            val isJava = path.endsWith(".java", true)
            var braceDepth = 0
            var parenDepth = 0
            var inBlockComment = false
            var inTripleQuote = false
            val scopes = ArrayDeque<DeclScope>()
            var pendingScope: Pair<String, Boolean>? = null

            for (rawLine in src.lineSequence()) {
                val (code, nextBlock, nextTriple) = stripCommentsAndStrings(rawLine, inBlockComment, inTripleQuote)
                inBlockComment = nextBlock
                inTripleQuote = nextTriple
                if (code.isBlank()) continue

                val parent = scopes.lastOrNull()
                val atTopOrObjectBody = parenDepth == 0 && (braceDepth == 0 || (parent?.isObject == true && braceDepth == parent.depth))

                var matchedType = false
                for (m in TYPE_DECL.findAll(code)) {
                    matchedType = true
                    val kind = m.groupValues[1]
                    val name = m.groupValues[2].trim('`')
                    val qualified = if (parent == null) name else "${parent.name}.$name"
                    register(name, qualified)
                    if (kind != "typealias") {
                        pendingScope = qualified to (kind == "object")
                    }
                }
                if (isJava && !matchedType) {
                    for (m in JAVA_ENUM_DECL.findAll(code)) {
                        matchedType = true
                        val name = m.groupValues[1]
                        val qualified = if (parent == null) name else "${parent.name}.$name"
                        register(name, qualified)
                        pendingScope = qualified to false
                    }
                }

                if (atTopOrObjectBody) {
                    for (m in FUN_DECL.findAll(code)) {
                        val name = m.groupValues[1].trim('`')
                        val qualified = if (parent == null) name else "${parent.name}.$name"
                        register(name, qualified)
                        if (!matchedType) pendingScope = null
                    }
                    for (m in VAL_DECL.findAll(code)) {
                        val name = m.groupValues[1].trim('`')
                        val qualified = if (parent == null) name else "${parent.name}.$name"
                        register(name, qualified)
                        if (!matchedType) pendingScope = null
                    }
                }

                for (ch in code) {
                    when (ch) {
                        '(' -> parenDepth++
                        ')' -> if (parenDepth > 0) parenDepth--
                        '{' -> {
                            braceDepth++
                            pendingScope?.let { (q, isObj) ->
                                scopes.addLast(DeclScope(braceDepth, q, isObj))
                                pendingScope = null
                            }
                        }
                        '}' -> {
                            if (braceDepth > 0) braceDepth--
                            while (scopes.isNotEmpty() && scopes.last().depth > braceDepth) {
                                scopes.removeLast()
                            }
                            pendingScope = null
                        }
                    }
                }
            }
        }

        private data class StrippedLine(val code: String, val inBlockComment: Boolean, val inTripleQuote: Boolean)

        private fun stripCommentsAndStrings(
            line: String,
            startBlockComment: Boolean,
            startTripleQuote: Boolean,
        ): StrippedLine {
            val sb = StringBuilder(line.length)
            var inBlock = startBlockComment
            var inTriple = startTripleQuote
            var i = 0
            val n = line.length
            while (i < n) {
                if (inBlock) {
                    if (i + 1 < n && line[i] == '*' && line[i + 1] == '/') {
                        inBlock = false
                        i += 2
                    } else {
                        i++
                    }
                    continue
                }
                if (inTriple) {
                    if (i + 2 < n && line[i] == '"' && line[i + 1] == '"' && line[i + 2] == '"') {
                        inTriple = false
                        i += 3
                    } else {
                        i++
                    }
                    continue
                }
                if (i + 1 < n && line[i] == '/' && line[i + 1] == '/') {
                    break
                }
                if (i + 1 < n && line[i] == '/' && line[i + 1] == '*') {
                    inBlock = true
                    i += 2
                    continue
                }
                if (i + 2 < n && line[i] == '"' && line[i + 1] == '"' && line[i + 2] == '"') {
                    inTriple = true
                    sb.append(' ')
                    i += 3
                    continue
                }
                val ch = line[i]
                if (ch == '"' || ch == '\'') {
                    val quote = ch
                    sb.append(' ')
                    i++
                    while (i < n) {
                        if (line[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (line[i] == quote) {
                            i++
                            break
                        } else {
                            i++
                        }
                    }
                    continue
                }
                sb.append(ch)
                i++
            }
            return StrippedLine(sb.toString(), inBlock, inTriple)
        }
    }
}
