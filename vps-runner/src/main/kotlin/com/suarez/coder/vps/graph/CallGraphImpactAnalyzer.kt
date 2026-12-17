package com.suarez.coder.vps.graph

import java.io.File
import java.util.regex.Pattern

data class ImpactReport(
    val changedFiles: List<String>,
    val directCallers: List<String>,
    val transitiveDependents: List<String>,
    val impactedSymbols: List<String>,
    val riskScore: Int,
    val summaryMarkdown: String
)

object CallGraphImpactAnalyzer {
    
    private val KOTLIN_DECL_PATTERNS = listOf(
        Pattern.compile("^\\s*(?:public|internal|private|protected)?\\s*(?:class|object|interface)\\s+([A-Za-z0-9_]+)"),
        Pattern.compile("^\\s*(?:public|internal|private|protected|inline|suspend|tailrec|operator|override)?\\s*fun\\s+([A-Za-z0-9_]+)\\s*\\(")
    )
    
    private val RUST_DECL_PATTERNS = listOf(
        Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:fn|struct|enum|trait)\\s+([A-Za-z0-9_]+)")
    )
    
    private val IGNORED_DIRS = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val normalizedChanged = changedFiles.map { normalizePath(it) }.toSet()
        
        // Build symbol declarations: file -> set of symbols
        val fileToSymbols = mutableMapOf<String, MutableSet<String>>()
        // Build symbol to declaring files
        val symbolToFiles = mutableMapOf<String, MutableSet<String>>()
        
        scanRepo(repoRoot) { file, relativePath ->
            val symbols = extractDeclarations(file)
            if (symbols.isNotEmpty()) {
                fileToSymbols[relativePath] = symbols.toMutableSet()
                symbols.forEach { sym ->
                    symbolToFiles.getOrPut(sym) { mutableSetOf() }.add(relativePath)
                }
            }
        }
        
        // Find symbols declared in changed files
        val changedSymbols = mutableSetOf<String>()
        normalizedChanged.forEach { f ->
            fileToSymbols[f]?.let { changedSymbols.addAll(it) }
        }
        
        // Build reverse references: file -> set of symbols it references
        val fileToReferences = mutableMapOf<String, MutableSet<String>>()
        scanRepo(repoRoot) { file, relativePath ->
            val refs = extractReferences(file)
            if (refs.isNotEmpty()) {
                fileToReferences[relativePath] = refs.toMutableSet()
            }
        }
        
        // Compute direct callers (1-hop dependents)
        val directCallers = mutableSetOf<String>()
        changedSymbols.forEach { sym ->
            symbolToFiles[sym]?.let { declFiles ->
                // dependents are files that reference this symbol
                fileToReferences.forEach { (file, refs) ->
                    if (refs.contains(sym) && !normalizedChanged.contains(file)) {
                        directCallers.add(file)
                    }
                }
            }
        }
        
        // Also find files that reference symbols from changed files
        fileToReferences.forEach { (file, refs) ->
            if (normalizedChanged.contains(file)) return@forEach
            refs.forEach { ref ->
                if (changedSymbols.contains(ref)) {
                    directCallers.add(file)
                }
            }
        }
        
        // Transitive dependents up to maxDepth
        val transitiveDependents = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        var currentLevel = directCallers.toMutableSet()
        var depth = 1
        while (depth < maxDepth && currentLevel.isNotEmpty()) {
            val nextLevel = mutableSetOf<String>()
            currentLevel.forEach { file ->
                if (visited.contains(file)) return@forEach
                visited.add(file)
                // find who depends on symbols in this file?
                val fileSyms = fileToSymbols[file] ?: emptySet()
                fileToReferences.forEach { (other, refs) ->
                    if (normalizedChanged.contains(other) || directCallers.contains(other) || transitiveDependents.contains(other)) {
                        return@forEach
                    }
                    if (refs.intersect(fileSyms).isNotEmpty() || refs.intersect(changedSymbols).isNotEmpty()) {
                        nextLevel.add(other)
                    }
                }
            }
            transitiveDependents.addAll(nextLevel)
            currentLevel = nextLevel
            depth++
        }
        
        val allImpacted = (directCallers + transitiveDependents).toSet()
        val riskScore = computeRiskScore(directCallers.size, transitiveDependents.size, allImpacted.size, maxDepth)
        
        val summaryMarkdown = buildSummary(normalizedChanged, directCallers, transitiveDependents, riskScore)
        
        return ImpactReport(
            changedFiles = normalizedChanged.sorted(),
            directCallers = directCallers.sorted(),
            transitiveDependents = transitiveDependents.sorted(),
            impactedSymbols = changedSymbols.sorted(),
            riskScore = riskScore,
            summaryMarkdown = summaryMarkdown
        )
    }
    
    private fun normalizePath(path: String): String {
        return path.replace(File.separatorChar, '/')
    }
    
    private fun scanRepo(repoRoot: File, onFile: (File, String) -> Unit) {
        repoRoot.walkTopDown()
            .onEnter { dir ->
                val name = dir.name
                !IGNORED_DIRS.contains(name)
            }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "rs") }
            .forEach { file ->
                val relative = file.relativeTo(repoRoot).path.replace(File.separatorChar, '/')
                onFile(file, relative)
            }
    }
    
    private fun extractDeclarations(file: File): Set<String> {
        val symbols = mutableSetOf<String>()
        val patterns = if (file.extension == "kt") KOTLIN_DECL_PATTERNS else RUST_DECL_PATTERNS
        file.readLines().forEach { line ->
            patterns.forEach { pattern ->
                val matcher = pattern.matcher(line)
                if (matcher.find()) {
                    matcher.group(1)?.let { symbols.add(it) }
                }
            }
        }
        return symbols
    }
    
    private fun extractReferences(file: File): Set<String> {
        val refs = mutableSetOf<String>()
        // Simple heuristic: look for symbol names (word boundaries)
        // Also catch imports/use
        file.readLines().forEach { line ->
            // Kotlin imports
            if (line.trim().startsWith("import ")) {
                val parts = line.substringAfter("import ").trim().split('.', ' ', '\t')
                if (parts.isNotEmpty()) {
                    refs.add(parts.last().removeSuffix(";"))
                }
            }
            // Rust use
            if (line.contains("use ")) {
                val parts = line.substringAfter("use ").trim().split("::", '{', '}', ',', ';', ' ')
                parts.filter { it.isNotEmpty() && it[0].isLetter() }.forEach { refs.add(it) }
            }
            // General symbol references (simple)
            Regex("\\b([A-Z][A-Za-z0-9_]*)\\b").findAll(line).forEach { m ->
                refs.add(m.groupValues[1])
            }
            Regex("\\b([a-z_][A-Za-z0-9_]*)\\b").findAll(line).forEach { m ->
                val name = m.groupValues[1]
                if (name !in setOf("fun", "class", "object", "interface", "val", "var", "if", "else", "for", "while", "return", "when", "is", "as", "in", "out", "true", "false", "null", "this", "super", "package", "import", "file", "const", "let", "mut", "impl", "pub", "mod", "use", "crate", "self", "match", "loop", "break", "continue", "fn", "struct", "enum", "trait", "type", "where")) {
                    refs.add(name)
                }
            }
        }
        return refs
    }
    
    private fun computeRiskScore(direct: Int, transitive: Int, totalImpacted: Int, maxDepth: Int): Int {
        // Deterministic scoring: 0..100
        var score = 0
        score += (direct * 15).coerceAtMost(40)
        score += (transitive * 8).coerceAtMost(30)
        score += (totalImpacted * 2).coerceAtMost(20)
        score += (maxDepth * 2).coerceAtMost(10)
        return score.coerceIn(0, 100)
    }
    
    private fun buildSummary(
        changed: Set<String>,
        direct: Set<String>,
        transitive: Set<String>,
        riskScore: Int
    ): String {
        return buildString {
            appendLine("## Impact Analysis")
            appendLine("- **Changed files:** ${changed.size}")
            appendLine("- **Direct callers:** ${direct.size}")
            appendLine("- **Transitive dependents:** ${transitive.size}")
            appendLine("- **Risk score:** $riskScore/100")
            if (direct.isNotEmpty()) {
                appendLine("- **Top direct callers:** ${direct.sorted().take(5).joinToString(", ")}")
            }
            if (transitive.isNotEmpty()) {
                appendLine("- **Top transitive:** ${transitive.sorted().take(5).joinToString(", ")}")
            }
        }
    }
}
