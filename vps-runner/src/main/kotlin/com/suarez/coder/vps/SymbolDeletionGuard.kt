package com.suarez.coder.vps

import java.io.File

/**
 * Guards against accidental removal of top-level symbols when writing files.
 * Even small files that bypass the >50% shrink guard are inspected.
 */
object SymbolDeletionGuard {
    private val rustPubMod = Regex("""^\s*pub\s+mod\s+([A-Za-z_][A-Za-z0-9_]*)\s*;\s*$""")
    private val rustMod = Regex("""^\s*mod\s+([A-Za-z_][A-Za-z0-9_]*)\s*;\s*$""")
    private val tsExport = Regex(
        """^\s*export\s+(?:default\s+)?(?:function|class|const|type|interface)\s+([A-Za-z_$][A-Za-z0-9_$]*)\b""",
    )
    private val ktTopLevel = Regex(
        """^\s*(?:public\s+|internal\s+|private\s+|sealed\s+|data\s+|enum\s+|annotation\s+|inline\s+|value\s+)?(?:class|object|interface)\s+([A-Za-z_][A-Za-z0-9_]*)\b""",
    )

    fun rejectionReason(
        path: String,
        before: String?,
        after: String,
    ): String? {
        if (before.isNullOrEmpty()) return null
        if (isTestFile(path)) return null
        val removed = mutableListOf<String>()
        removed += findRemovedRustMods(before, after)
        removed += findRemovedTsExports(before, after)
        removed += findRemovedKtTopLevel(before, after)
        if (removed.isEmpty()) return null
        val unique = removed.distinct().sorted()
        return buildMessage(path, unique)
    }

    private fun isTestFile(path: String): Boolean {
        val lower = path.lowercase()
        return lower.contains("/test/") || lower.contains("test.") || lower.endsWith("test.kt") ||
            lower.endsWith("test.java") || lower.endsWith("spec.ts") || lower.endsWith("test.ts") ||
            lower.endsWith("spec.js") || lower.endsWith("test.js") || lower.endsWith("_test.rs") ||
            lower.endsWith("tests.rs")
    }

    private fun findRemovedRustMods(before: String, after: String): List<String> {
        val beforeNames = extractRustModNames(before)
        val afterNames = extractRustModNames(after)
        return beforeNames - afterNames
    }

    private fun extractRustModNames(text: String): Set<String> {
        val names = mutableSetOf<String>()
        text.lineSequence().forEach { line ->
            rustPubMod.find(line)?.groupValues?.get(1)?.let { names.add(it) }
            rustMod.find(line)?.groupValues?.get(1)?.let { names.add(it) }
        }
        return names
    }

    private fun findRemovedTsExports(before: String, after: String): List<String> {
        val beforeNames = extractTsExportNames(before)
        val afterNames = extractTsExportNames(after)
        return beforeNames - afterNames
    }

    private fun extractTsExportNames(text: String): Set<String> {
        val names = mutableSetOf<String>()
        text.lineSequence().forEach { line ->
            tsExport.find(line)?.groupValues?.get(1)?.let { names.add(it) }
        }
        return names
    }

    private fun findRemovedKtTopLevel(before: String, after: String): List<String> {
        val beforeNames = extractKtTopLevelNames(before)
        val afterNames = extractKtTopLevelNames(after)
        return beforeNames - afterNames
    }

    private fun extractKtTopLevelNames(text: String): Set<String> {
        val names = mutableSetOf<String>()
        text.lineSequence().forEach { line ->
            ktTopLevel.find(line)?.groupValues?.get(1)?.let { names.add(it) }
        }
        return names
    }

    private fun buildMessage(path: String, removed: List<String>): String {
        val sb = StringBuilder()
        sb.append("SymbolDeletionGuard: Accidental removal of top-level symbol(s) detected in ").append(path).append("\n")
        removed.forEach { sb.append("- ").append(it).append("\n") }
        sb.append("Use surgical edits (patch_file/apply_patch) instead of dropping unrelated modules.")
        return sb.toString()
    }
}
