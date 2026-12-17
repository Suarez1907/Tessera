package com.suarez.coder.vps

import java.io.File
import java.util.regex.Pattern

/**
 * Guards against accidental removal of top-level symbols/modules when writing files,
 * even for small files that bypass the >50% shrink guard.
 *
 * Detects accidental removal of:
 * - Rust: `pub mod <name>;` / `mod <name>;`
 * - TypeScript/JS: `export (default )?(function|class|const|type|interface) <name>`
 * - Kotlin: top-level `class|object|interface <name>` declarations (skipping test files)
 */
object SymbolDeletionGuard {
    private val RUST_MOD_PATTERN = Pattern.compile(
        """^\s*(pub\s+)?mod\s+([A-Za-z_][A-Za-z0-9_]*)\s*;""",
        Pattern.MULTILINE
    )
    
    private val TS_EXPORT_PATTERN = Pattern.compile(
        """^\s*export\s+(default\s+)?(function|class|const|type|interface)\s+([A-Za-z_$][A-Za-z0-9_$]*)""",
        Pattern.MULTILINE
    )
    
    private val KT_TOP_LEVEL_PATTERN = Pattern.compile(
        """^\s*(class|object|interface)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        Pattern.MULTILINE
    )
    
    data class RemovedSymbol(
        val language: String,
        val kind: String,
        val name: String
    )
    
    /**
     * Inspects old vs new file content and detects removed top-level symbols.
     * @return A rejection message if symbols were accidentally removed, null otherwise.
     */
    fun checkForAccidentalSymbolRemoval(
        path: String,
        oldContent: String,
        newContent: String
    ): String? {
        // Skip test files as per requirement
        if (isTestFile(path)) {
            return null
        }
        
        val removedSymbols = mutableListOf<RemovedSymbol>()
        val fileExtension = getFileExtension(path)
        
        when (fileExtension) {
            "rs" -> {
                removedSymbols.addAll(findRemovedRustMods(oldContent, newContent))
            }
            "ts", "tsx", "js", "jsx" -> {
                removedSymbols.addAll(findRemovedTsExports(oldContent, newContent))
            }
            "kt", "kts" -> {
                removedSymbols.addAll(findRemovedKtTopLevel(oldContent, newContent))
            }
        }
        
        if (removedSymbols.isNotEmpty()) {
            val symbolList = removedSymbols.joinToString("\n") { 
                "  - ${it.language} ${it.kind} '${it.name}'" 
            }
            return buildString {
                append("Accidental symbol/module removal detected in $path:\n")
                append(symbolList)
                append("\n\nUse surgical edits (patch_file/apply_patch) instead of dropping unrelated modules.")
            }
        }
        
        return null
    }
    
    private fun isTestFile(path: String): Boolean {
        val normalizedPath = path.replace(File.separatorChar, '/')
        return normalizedPath.contains("/test/") || 
               normalizedPath.contains("/androidTest/") ||
               normalizedPath.contains("/commonTest/") ||
               normalizedPath.endsWith("Test.kt") ||
               normalizedPath.endsWith("Tests.kt") ||
               normalizedPath.endsWith("_test.kt") ||
               normalizedPath.endsWith("Test.java") ||
               normalizedPath.endsWith("Test.js") ||
               normalizedPath.endsWith("Test.ts") ||
               normalizedPath.endsWith(".spec.js") ||
               normalizedPath.endsWith(".spec.ts") ||
               normalizedPath.endsWith("_test.rs")
    }
    
    private fun getFileExtension(path: String): String {
        val lastDot = path.lastIndexOf('.')
        return if (lastDot >= 0 && lastDot < path.length - 1) {
            path.substring(lastDot + 1).lowercase()
        } else {
            ""
        }
    }
    
    private fun findRemovedRustMods(oldContent: String, newContent: String): List<RemovedSymbol> {
        val oldMods = extractRustMods(oldContent)
        val newMods = extractRustMods(newContent)
        return oldMods.filter { oldMod -> 
            newMods.none { it.name == oldMod.name } 
        }.map { 
            RemovedSymbol("Rust", if (it.isPub) "pub mod" else "mod", it.name) 
        }
    }
    
    private data class RustMod(val name: String, val isPub: Boolean)
    
    private fun extractRustMods(content: String): List<RustMod> {
        val mods = mutableListOf<RustMod>()
        val matcher = RUST_MOD_PATTERN.matcher(content)
        while (matcher.find()) {
            val isPub = matcher.group(1) != null
            val name = matcher.group(2) ?: continue
            mods.add(RustMod(name, isPub))
        }
        return mods
    }
    
    private fun findRemovedTsExports(oldContent: String, newContent: String): List<RemovedSymbol> {
        val oldExports = extractTsExports(oldContent)
        val newExports = extractTsExports(newContent)
        return oldExports.filter { oldExp -> 
            newExports.none { it.name == oldExp.name && it.kind == oldExp.kind } 
        }.map { 
            RemovedSymbol("TypeScript/JS", it.kind, it.name) 
        }
    }
    
    private data class TsExport(val name: String, val kind: String)
    
    private fun extractTsExports(content: String): List<TsExport> {
        val exports = mutableListOf<TsExport>()
        val matcher = TS_EXPORT_PATTERN.matcher(content)
        while (matcher.find()) {
            val kind = matcher.group(2) ?: continue
            val name = matcher.group(3) ?: continue
            exports.add(TsExport(name, kind))
        }
        return exports
    }
    
    private fun findRemovedKtTopLevel(oldContent: String, newContent: String): List<RemovedSymbol> {
        val oldDecls = extractKtTopLevel(oldContent)
        val newDecls = extractKtTopLevel(newContent)
        return oldDecls.filter { oldDecl -> 
            newDecls.none { it.name == oldDecl.name && it.kind == oldDecl.kind } 
        }.map { 
            RemovedSymbol("Kotlin", it.kind, it.name) 
        }
    }
    
    private data class KtDecl(val name: String, val kind: String)
    
    private fun extractKtTopLevel(content: String): List<KtDecl> {
        val decls = mutableListOf<KtDecl>()
        val matcher = KT_TOP_LEVEL_PATTERN.matcher(content)
        while (matcher.find()) {
            val kind = matcher.group(1) ?: continue
            val name = matcher.group(2) ?: continue
            // Simple heuristic: top-level declarations typically don't start with spaces in a certain way
            // But the pattern already captures from line start with optional spaces
            decls.add(KtDecl(name, kind))
        }
        return decls
    }
}
