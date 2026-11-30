package com.suarez.coder.agent

import com.suarez.coder.context.SymbolIndexer

/** Modelin maliyet sınıfı. Ücretsiz ve hızlı-küçük modeller hayali import/alan adı üretmeye açıktır. */
enum class ModelTier {
    FREE_AGENT,
    FAST_SMALL,
    STANDARD,
    ;

    val isSmall: Boolean get() = this == FREE_AGENT || this == FAST_SMALL
}

/**
 * Yazma öncesi deterministik kapı (tek kanonik sınıf):
 * - Oturum boyunca okunan dosya yollarını ([readPaths]) takip eder.
 * - [block]: Mevcut ve okunmamış dosyaya yazmayı \$0 maliyetle durdurur; yeni dosya (`exists=false`) serbesttir.
 * - [beforeWrite]: Küçük/ücretsiz modellerde [SymbolIndexer] üzerinden Sembol Kartı üreterek engeller.
 * - [validateTestImports]: Yeni `*Test.kt` dosyalarındaki hayali paket importlarını engeller.
 */
class ReadBeforeWriteGate(
    private val tier: ModelTier = ModelTier.FAST_SMALL,
    private val symbolIndex: SymbolIndexer? = null,
    private val fileReader: (String) -> String? = { null },
) {
    private val readFiles = LinkedHashSet<String>()

    data class Decision(val blocked: Boolean, val message: String = "", val symbolCard: String = "") {
        val allowed: Boolean get() = !blocked
    }

    data class SymbolCard(
        val pkg: String,
        val ctors: List<String>,
        val funs: List<String>,
    ) {
        fun render(): String = buildString {
            append("package ").append(pkg).append('\n')
            ctors.take(5).forEach { append("ctor: ").append(it).append('\n') }
            funs.take(8).forEach { append("fun: ").append(it).append('\n') }
        }
    }

    fun markRead(path: String) {
        if (path.isNotBlank()) readFiles += norm(path)
    }

    fun hasRead(path: String): Boolean = norm(path) in readFiles

    fun readPaths(): Set<String> = readFiles.toSet()

    fun reset() = readFiles.clear()

    /** Engel metni; dosya okunduysa, yeni ise veya kapı kapalıysa null. */
    fun block(path: String, exists: Boolean, enabled: Boolean = true): String? {
        if (!enabled || !exists) return null
        if (hasRead(path)) return null
        return "Okunmamış dosya yazılamaz: $path. Önce github_read_file (veya read_symbol) ile oku, " +
            "sonra aynı dosyayı değiştir. Tahminle yazma engellendi."
    }

    /** Dosya içeriklerinden Sembol Kartı üretir; mainClassPath yoksa testPath'ten tahmin edilir. */
    fun buildSymbolCard(repoRoot: String, mainClassPath: String?, testPath: String?): SymbolCard {
        val target = mainClassPath ?: guessMainFromTest(testPath) ?: return SymbolCard("", emptyList(), emptyList())
        val text = runCatching { fileReader(target) }.getOrNull() ?: return SymbolCard("", emptyList(), emptyList())
        var pkg = ""
        val ctors = ArrayList<String>()
        val funs = ArrayList<String>()
        for (raw in text.lines()) {
            val t = raw.trim()
            when {
                t.startsWith("package ") -> pkg = t.substringAfter("package ").trim().trim(';')
                classCtorRe.containsMatchIn(t) -> ctors.add(t.take(160))
                funRe.containsMatchIn(t) -> funs.add(t.take(160))
            }
        }
        return SymbolCard(pkg, ctors, funs)
    }

    /** Mevcut ve okunmamış dosyaya yazma denemesi ([ModelTier.isSmall] için Sembol Kartı ile). */
    fun beforeWrite(path: String, existing: Boolean = true): Decision {
        if (!tier.isSmall || !existing || hasRead(path)) return Decision(false)
        val card = symbolCard(path)
        return Decision(
            blocked = true,
            message = "[READ-BEFORE-WRITE] Önce oku, sonra yaz: dosya bu oturumda hiç okunmadı (" + path + ", model tier = " + tier + "). " +
                "Dosyayı github_read_file ile oku; ardından sadece değiştirmen gereken satırları yaz. Sembol kartı:\n\n" + card,
            symbolCard = card,
        )
    }

    /** Yeni test dosyasındaki import'ların gerçekten var olan paketlere gittiğini doğrular. */
    fun validateTestImports(path: String, content: String, repoPackages: Collection<String>): Decision {
        if (!path.endsWith("Test.kt")) return Decision(false)
        val known = repoPackages.filter { it.isNotBlank() }.toSet()
        if (known.isEmpty()) return Decision(false)
        val problems = ArrayList<String>()
        for (m in importRe.findAll(content)) {
            val fq = m.groupValues[1]
            val pkg = fq.substringBeforeLast('.', "")
            if (pkg.isBlank() || pkg in known) continue
            val suggestion = nearestPackage(pkg, known)
            val hint = if (suggestion != null) "; doğrusu muhtemelen " + suggestion + "." else "."
            problems.add("import " + fq + " -> " + pkg + " diye bir paket yok" + hint)
        }
        if (problems.isEmpty()) return Decision(false)
        return Decision(
            blocked = true,
            message = "Hayali import engellendi (" + path + "):\n- " + problems.joinToString("\n- ") +
                "\n\nImport yollarını github_list_symbols ile doğrula; uydurma paket yazma.",
        )
    }

    /** Kompakt sembol kartı: package + data class alanları + fun imzaları (satır numaralı). */
    fun symbolCard(path: String): String {
        val text = runCatching { fileReader(path) }.getOrNull()
        val sb = StringBuilder()
        val idx = symbolIndex
        if (text != null && idx != null) {
            runCatching { idx.update(path, text.hashCode().toString(), text) }
            runCatching { sb.append(idx.format(path)) }
        }
        if (text != null) {
            val extra = compact(text)
            if (extra.isNotBlank()) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(extra)
            }
        }
        return if (sb.isBlank()) "Sembol kartı yok: " + path + " (dosya okunamadı)." else sb.toString()
    }

    private fun compact(text: String): String {
        val out = ArrayList<String>()
        text.lines().forEachIndexed { index, raw ->
            val t = raw.trim()
            val line = (index + 1).toString()
            val noBody = t.replace('{', ' ').replace('}', ' ').substringBefore(" = ").trim()
            when {
                t.startsWith("package ") -> out.add("package: " + t.substringAfter("package ").trim())
                t.startsWith("data class ") || t.startsWith("class ") || t.startsWith("interface ") ||
                    t.startsWith("object ") || t.startsWith("enum class ") -> out.add(line + ": " + t.take(160))
                t.contains(" fun ") || t.startsWith("fun ") || t.startsWith("suspend fun ") ||
                    t.startsWith("internal fun ") || t.startsWith("private fun ") -> out.add(line + ": " + noBody.take(140))
                (t.startsWith("val ") || t.startsWith("var ")) && t.contains(":") -> out.add(line + ": " + t.take(120))
            }
        }
        return out.distinct().take(60).joinToString("\n")
    }

    private fun norm(p: String): String = p.trim().removePrefix("./").trim('/')

    companion object {
        private val importRe = Regex(
            "^\\s*import\\s+(?!java\\.|javax\\.|kotlin\\.|kotlinx\\.|android\\.|androidx\\.)([A-Za-z_][A-Za-z0-9_.]*)",
            RegexOption.MULTILINE,
        )
        private val classCtorRe = Regex("^(data )?class\\s+[A-Za-z_][A-Za-z0-9_]*\\s*\\(")
        private val funRe = Regex("^(public |internal |private |suspend )?fun\\s+[A-Za-z_][A-Za-z0-9_]*\\s*\\(")

        private fun guessMainFromTest(testPath: String?): String? {
            if (testPath == null) return null
            return testPath.replace("\\", "/")
                .replace("/test/", "/main/")
                .removeSuffix("Test.kt") + ".kt"
        }

        private fun distance(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                val tmp = prev
                prev = cur
                cur = tmp
            }
            return prev[b.length]
        }

        private fun nearestPackage(pkg: String, known: Set<String>): String? =
            known.minByOrNull { distance(pkg, it) }?.takeIf { distance(pkg, it) <= maxOf(3, pkg.length / 3) }
    }
}
