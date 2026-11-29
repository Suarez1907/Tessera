package com.suarez.coder.evolution

import com.suarez.coder.context.SymbolIndexer

data class FixReport(
    val applied: Boolean,
    val summary: String,
    val before: String? = null,
    val after: String? = null,
)

object DeterministicKotlinAutoFixer {

    fun fixPackageMismatch(path: String, content: String, repoRoot: String): FixReport {
        val expected = expectedPackage(path) ?: return FixReport(false, "paket türetilemedi: $path")
        val lines = content.lines()
        val pkgLineIdx = lines.indexOfFirst { it.trim().startsWith("package ") }
        if (pkgLineIdx < 0) return FixReport(false, "package satırı yok: $path")
        val current = lines[pkgLineIdx].trim().substringAfter("package ").trim().trim(';')
        if (current == expected) return FixReport(false, "paket zaten doğru: $current")
        val fixed = lines.toMutableList()
        fixed[pkgLineIdx] = "package $expected"
        val after = fixed.joinToString("\n")
        LOGGER("[ZERO-TOKEN FIX] package düzeltildi ($current -> $expected) @ $path")
        return FixReport(true, "package $current -> $expected", content, after)
    }

    fun addMissingImports(
        compileErrorLine: String,
        fileText: String,
        indexer: SymbolIndexer,
        repoRoot: String,
    ): FixReport {
        val m = unresolvedRe.find(compileErrorLine) ?: return FixReport(false, "unresolved reference yok")
        val sym = m.groupValues[1]
        val candidates = runCatching { indexer.searchSymbol(sym) }.getOrDefault(emptyList())
            .filter { fq -> !fq.startsWith("java.") && !fq.startsWith("kotlin.") && !fq.startsWith("kotlinx.") && !fq.startsWith("android.") && !fq.startsWith("androidx.") }
        if (candidates.size != 1) {
            return FixReport(false, "belirsiz/boş aday (${candidates.size}) sembol=$sym; dokunulmadı")
        }
        val fq = candidates[0]
        val importLine = "import $fq"
        if (fileText.lines().any { it.trim() == importLine }) {
            return FixReport(false, "import zaten mevcut: $importLine")
        }
        val lines = fileText.lines().toMutableList()
        val pkgIdx = lines.indexOfFirst { it.trim().startsWith("package ") }
        val insertAt = if (pkgIdx >= 0) pkgIdx + 1 else 0
        lines.add(insertAt, importLine)
        val after = lines.joinToString("\n")
        LOGGER("[ZERO-TOKEN FIX] import eklendi: $importLine (sem=$sym) @ repoRoot=$repoRoot")
        return FixReport(true, "import $importLine", fileText, after)
    }

    private fun expectedPackage(path: String): String? {
        val norm = path.replace('\\', '/')
        val marker = "/java/"
        val idx = norm.lastIndexOf(marker)
        val rel = if (idx >= 0) norm.substring(idx + marker.length) else return null
        val pkg = rel.substringBeforeLast('/').replace('/', '.')
        return pkg.ifBlank { null }
    }

    private val unresolvedRe = Regex("Unresolved reference:\\s*([A-Za-z_][A-Za-z0-9_]*)")

    private fun LOGGER(msg: String) {
        System.out.println("DeterministicKotlinAutoFixer: $msg")
    }
}
