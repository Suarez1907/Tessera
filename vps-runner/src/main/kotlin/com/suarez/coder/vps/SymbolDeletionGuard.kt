package com.suarez.coder.vps

import java.util.regex.Pattern

/**
 * Guards against accidental removal of top-level symbols when writing files,
 * even for small files that might bypass other shrink guards.
 */
class SymbolDeletionGuard {
    data class RemovedSymbol(
        val language: String,
        val kind: String,
        val name: String,
    )

    data class CheckResult(
        val shouldBlock: Boolean,
        val removedSymbols: List<RemovedSymbol>,
        val blockMessage: String?,
    )

    fun check(path: String, oldContent: String, newContent: String): CheckResult {
        // Skip test files as specified
        if (isTestFile(path)) {
            return CheckResult(false, emptyList(), null)
        }

        val removedSymbols = mutableListOf<RemovedSymbol>()
        removedSymbols.addAll(findRemovedRustSymbols(oldContent, newContent))
        removedSymbols.addAll(findRemovedTypeScriptSymbols(oldContent, newContent))
        removedSymbols.addAll(findRemovedKotlinSymbols(oldContent, newContent))

        return if (removedSymbols.isNotEmpty()) {
            val message = buildBlockMessage(path, removedSymbols)
            CheckResult(true, removedSymbols, message)
        } else {
            CheckResult(false, emptyList(), null)
        }
    }

    private fun isTestFile(path: String): Boolean {
        val normalized = path.lowercase()
        return normalized.contains("_test.") ||
            normalized.contains(".test.") ||
            normalized.contains("test/") ||
            normalized.contains("tests/")
    }

    private fun findRemovedRustSymbols(oldContent: String, newContent: String): List<RemovedSymbol> {
        val symbols = mutableListOf<RemovedSymbol>()
        // Match: pub mod name; or mod name;
        val pattern = Pattern.compile("^\\s*(pub\\s+)?mod\\s+([A-Za-z0-9_]+)\\s*;\\s*$", Pattern.MULTILINE)
        val oldMatches = pattern.matcher(oldContent).results().toList()
        val newMatches = pattern.matcher(newContent).results().toList()
        
        val oldSet = oldMatches.map { it.group(2) }.toSet()
        val newSet = newMatches.map { it.group(2) }.toSet()
        
        for (name in oldSet) {
            if (!newSet.contains(name)) {
                symbols.add(RemovedSymbol("rust", "mod", name))
            }
        }
        return symbols
    }

    private fun findRemovedTypeScriptSymbols(oldContent: String, newContent: String): List<RemovedSymbol> {
        val symbols = mutableListOf<RemovedSymbol>()
        // Match: export (default)? (function|class|const|type|interface) name
        val pattern = Pattern.compile(
            "^\\s*export\\s+(default\\s+)?(function|class|const|type|interface)\\s+([A-Za-z0-9_$]+)",
            Pattern.MULTILINE
        )
        val oldMatches = pattern.matcher(oldContent).results().toList()
        val newMatches = pattern.matcher(newContent).results().toList()
        
        val oldSet = oldMatches.map { Triple(it.group(1) != null, it.group(2), it.group(3)) }.toSet()
        val newSet = newMatches.map { Triple(it.group(1) != null, it.group(2), it.group(3)) }.toSet()
        
        for (triple in oldSet) {
            if (!newSet.contains(triple)) {
                symbols.add(RemovedSymbol("tsjs", triple.second, triple.third))
            }
        }
        return symbols
    }

    private fun findRemovedKotlinSymbols(oldContent: String, newContent: String): List<RemovedSymbol> {
        val symbols = mutableListOf<RemovedSymbol>()
        // Match top-level class|object|interface name (not inside other scopes, simple heuristic)
        val pattern = Pattern.compile(
            "^\\s*(class|object|interface)\\s+([A-Za-z0-9_]+)",
            Pattern.MULTILINE
        )
        val oldMatches = pattern.matcher(oldContent).results().toList()
        val newMatches = pattern.matcher(newContent).results().toList()
        
        val oldSet = oldMatches.map { Pair(it.group(1), it.group(2)) }.toSet()
        val newSet = newMatches.map { Pair(it.group(1), it.group(2)) }.toSet()
        
        for (pair in oldSet) {
            if (!newSet.contains(pair)) {
                symbols.add(RemovedSymbol("kotlin", pair.first, pair.second))
            }
        }
        return symbols
    }

    private fun buildBlockMessage(path: String, removedSymbols: List<RemovedSymbol>): String {
        val sb = StringBuilder()
        sb.append("SymbolDeletionGuard blocked write to $path: detected removal of top-level symbol(s):\n")
        for (sym in removedSymbols) {
            sb.append("- ${sym.language}:${sym.kind} ${sym.name}\n")
        }
        sb.append("Use surgical edits (patch_file/apply_patch) instead of dropping unrelated modules.")
        return sb.toString()
    }
}
