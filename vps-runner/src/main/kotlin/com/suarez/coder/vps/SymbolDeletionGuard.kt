package com.suarez.coder.vps

import java.io.File

/**
 * Detects accidental removal of top-level symbols/modules during write_file operations.
 * This guard runs even for small files that bypass the >50% shrink guard.
 */
object SymbolDeletionGuard {
    
    data class RemovedSymbol(
        val language: String,
        val symbol: String,
        val line: Int
    )
    
    data class CheckResult(
        val blocked: Boolean,
        val removedSymbols: List<RemovedSymbol>,
        val message: String? = null
    )
    
    private val RUST_MOD_PATTERN = Regex("""^\s*(pub\s+)?mod\s+(\w+)\s*;""")
    private val TS_EXPORT_PATTERN = Regex("""^\s*export\s+(default\s+)?(function|class|const|type|interface)\s+(\w+)""")
    private val KOTLIN_DECL_PATTERN = Regex("""^\s*(class|object|interface)\s+(\w+)""")
    
    private val TEST_FILE_PATTERNS = listOf(
        Regex(""".*_test\.rs$"""),
        Regex(""".*\.test\.(ts|tsx|js|jsx)$"""),
        Regex(""".*Test\.kt$"""),
        Regex(""".*Tests\.kt$"""),
        Regex(""".*/test/.*"""),
        Regex(""".*/tests/.*""")
    )
    
    fun check(path: String, oldContent: String, newContent: String): CheckResult {
        // Skip test files
        if (TEST_FILE_PATTERNS.any { it.matches(path) }) {
            return CheckResult(blocked = false, removedSymbols = emptyList())
        }
        
        val oldSymbols = extractSymbols(path, oldContent)
        val newSymbols = extractSymbols(path, newContent)
        
        val removedSymbols = oldSymbols.filter { old ->
            newSymbols.none { new -> new.symbol == old.symbol }
        }
        
        if (removedSymbols.isEmpty()) {
            return CheckResult(blocked = false, removedSymbols = emptyList())
        }
        
        val message = buildMessage(path, removedSymbols)
        return CheckResult(blocked = true, removedSymbols = removedSymbols, message = message)
    }
    
    private fun extractSymbols(path: String, content: String): List<RemovedSymbol> {
        val extension = File(path).extension.lowercase()
        val symbols = mutableListOf<RemovedSymbol>()
        
        content.lines().forEachIndexed { index, line ->
            when (extension) {
                "rs" -> extractRustSymbol(line, index + 1)?.let { symbols.add(it) }
                "ts", "tsx", "js", "jsx" -> extractTsSymbol(line, index + 1)?.let { symbols.add(it) }
                "kt", "kts" -> extractKotlinSymbol(line, index + 1)?.let { symbols.add(it) }
            }
        }
        
        return symbols
    }
    
    private fun extractRustSymbol(line: String, lineNumber: Int): RemovedSymbol? {
        val match = RUST_MOD_PATTERN.find(line) ?: return null
        val isPub = match.groupValues[1].isNotEmpty()
        val name = match.groupValues[2]
        val symbol = if (isPub) "pub mod $name" else "mod $name"
        return RemovedSymbol("Rust", symbol, lineNumber)
    }
    
    private fun extractTsSymbol(line: String, lineNumber: Int): RemovedSymbol? {
        val match = TS_EXPORT_PATTERN.find(line) ?: return null
        val isDefault = match.groupValues[1].isNotEmpty()
        val kind = match.groupValues[2]
        val name = match.groupValues[3]
        val symbol = if (isDefault) "export default $kind $name" else "export $kind $name"
        return RemovedSymbol("TypeScript", symbol, lineNumber)
    }
    
    private fun extractKotlinSymbol(line: String, lineNumber: Int): RemovedSymbol? {
        val match = KOTLIN_DECL_PATTERN.find(line) ?: return null
        val kind = match.groupValues[1]
        val name = match.groupValues[2]
        return RemovedSymbol("Kotlin", "$kind $name", lineNumber)
    }
    
    private fun buildMessage(path: String, removedSymbols: List<RemovedSymbol>): String {
        val symbolList = removedSymbols.joinToString("\n") { 
            "  - ${it.language}: ${it.symbol} (line ${it.line})" 
        }
        return """
            |SymbolDeletionGuard: Accidental removal of top-level symbols detected in $path
            |
            |Removed symbols:
            |$symbolList
            |
            |This appears to be an accidental deletion. Use surgical edits (patch_file) instead of 
            |rewriting the entire file to preserve unrelated modules and declarations.
            |
            |If this removal is intentional, use delete_file followed by write_file, or add a comment 
            |explaining why these symbols are being removed.
        """.trimMargin()
    }
}