package com.suarez.coder.vps

import java.io.File
import java.util.regex.Pattern

/**
 * Guards against accidental removal of top-level symbols when writing files,
 * even for small files that bypass the >50% shrink guard.
 * 
 * Detects accidental removal of:
 * - Rust: `pub mod <name>;` / `mod <name>;`
 * - TypeScript/JS: `export (default )?(function|class|const|type|interface) <name>`
 * - Kotlin: top-level `class|object|interface <name>` declarations (skipping test files)
 */
object SymbolDeletionGuard {
    
    private val rustModPattern = Pattern.compile(
        """^\s*(pub\s+)?mod\s+([a-zA-Z_][a-zA-Z0-9_]*)\s*;""",
        Pattern.MULTILINE
    )
    
    private val tsJsExportPattern = Pattern.compile(
        """^\s*export\s+(default\s+)?(function|class|const|type|interface)\s+([a-zA-Z_$][a-zA-Z0-9_$]*)""",
        Pattern.MULTILINE
    )
    
    private val kotlinTopLevelPattern = Pattern.compile(
        """^\s*(class|object|interface)\s+([a-zA-Z_][a-zA-Z0-9_]*)""",
        Pattern.MULTILINE
    )
    
    data class Symbol(
        val name: String,
        val type: String,
        val line: String
    )
    
    /**
     * Check for accidental symbol removal when writing a file.
     * @param path The file path
     * @param oldContent Content before write (null if file didn't exist)
     * @param newContent Content after write
     * @return Rejection reason message if symbols were accidentally removed, null otherwise
     */
    fun rejectionReason(path: String, oldContent: String?, newContent: String?): String? {
        return checkForAccidentalSymbolRemoval(path, oldContent, newContent)
    }
    
    /**
     * Check for accidental symbol removal when writing a file.
     * Skips test files.
     */
    fun checkForAccidentalSymbolRemoval(
        path: String,
        oldContent: String?,
        newContent: String?
    ): String? {
        // Skip test files
        if (isTestFile(path)) {
            return null
        }
        
        if (oldContent.isNullOrEmpty()) {
            return null
        }
        
        if (newContent.isNullOrEmpty()) {
            // Complete file deletion - could be intentional, but check for symbols
            // For safety, don't block complete deletion here; other guards handle it
            return null
        }
        
        val oldSymbols = extractSymbols(path, oldContent)
        val newSymbols = extractSymbols(path, newContent)
        
        if (oldSymbols.isEmpty()) {
            return null
        }
        
        val removedSymbols = oldSymbols.filter { oldSym ->
            newSymbols.none { newSym -> 
                newSym.name == oldSym.name && newSym.type == oldSym.type 
            }
        }
        
        if (removedSymbols.isNotEmpty()) {
            val symbolList = removedSymbols.joinToString(", ") { "${oldSym -> oldSym.name}" }
            val fileType = getFileType(path)
            return buildRejectionMessage(path, fileType, removedSymbols)
        }
        
        return null
    }
    
    private fun isTestFile(path: String): Boolean {
        val normalizedPath = path.replace(File.separatorChar, '/')
        return normalizedPath.contains("/test/") || 
               normalizedPath.endsWith("Test.kt") || 
               normalizedPath.endsWith("Test.java") ||
               normalizedPath.endsWith("Spec.kt") ||
               normalizedPath.endsWith("_test.rs") ||
               normalizedPath.endsWith(".test.ts") ||
               normalizedPath.endsWith(".test.tsx") ||
               normalizedPath.endsWith(".spec.ts") ||
               normalizedPath.endsWith(".spec.tsx") ||
               normalizedPath.endsWith(".test.js") ||
               normalizedPath.endsWith(".spec.js")
    }
    
    private fun extractSymbols(path: String, content: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val fileType = getFileType(path)
        
        when (fileType) {
            FileType.RUST -> {
                val matcher = rustModPattern.matcher(content)
                while (matcher.find()) {
                    val visibility = matcher.group(1) ?: ""
                    val name = matcher.group(2) ?: continue
                    val type = if (visibility.contains("pub")) "pub mod" else "mod"
                    symbols.add(Symbol(name, type, matcher.group(0)))
                }
            }
            FileType.TYPESCRIPT, FileType.JAVASCRIPT -> {
                val matcher = tsJsExportPattern.matcher(content)
                while (matcher.find()) {
                    val isDefault = matcher.group(1) != null
                    val declType = matcher.group(2) ?: continue
                    val name = matcher.group(3) ?: continue
                    val type = "export${if (isDefault) " default" else ""} $declType"
                    symbols.add(Symbol(name, type, matcher.group(0)))
                }
            }
            FileType.KOTLIN -> {
                val matcher = kotlinTopLevelPattern.matcher(content)
                while (matcher.find()) {
                    val declType = matcher.group(1) ?: continue
                    val name = matcher.group(2) ?: continue
                    // Skip if it's inside a class/object/interface body? 
                    // Simple heuristic: look at indentation - top level typically starts at col 0 or after package
                    // But for safety and simplicity, we match line-start declarations
                    symbols.add(Symbol(name, declType, matcher.group(0)))
                }
            }
            FileType.OTHER -> {
                // No symbol extraction for other file types
            }
        }
        
        return symbols
    }
    
    private fun getFileType(path: String): FileType {
        val lower = path.lowercase()
        return when {
            lower.endsWith(".rs") -> FileType.RUST
            lower.endsWith(".ts") || lower.endsWith(".tsx") -> FileType.TYPESCRIPT
            lower.endsWith(".js") || lower.endsWith(".jsx") -> FileType.JAVASCRIPT
            lower.endsWith(".kt") || lower.endsWith(".kts") -> FileType.KOTLIN
            else -> FileType.OTHER
        }
    }
    
    private fun buildRejectionMessage(
        path: String,
        fileType: FileType,
        removedSymbols: List<Symbol>
    ): String {
        val symbolNames = removedSymbols.joinToString(", ") { it.name }
        val fileTypeStr = when (fileType) {
            FileType.RUST -> "Rust mod"
            FileType.TYPESCRIPT, FileType.JAVASCRIPT -> "TypeScript/JS export"
            FileType.KOTLIN -> "Kotlin top-level declaration"
            FileType.OTHER -> "symbol"
        }
        
        return """
            SymbolDeletionGuard: Accidental removal of $fileTypeStr detected in $path
            
            Removed symbol(s): $symbolNames
            
            This appears to be dropping unrelated modules/declarations. 
            Use surgical edits (patch_file/apply_patch) instead of overwriting the entire file.
            If this removal is intentional, use a more targeted approach.
        """.trimIndent()
    }
    
    private enum class FileType {
        RUST, TYPESCRIPT, JAVASCRIPT, KOTLIN, OTHER
    }
}