package com.suarez.coder.vps.graph

import java.io.File

data class ImpactReport(
    val changedFiles: List<String>,
    val directCallers: List<String>,
    val transitiveDependents: List<String>,
    val impactedSymbols: List<String>,
    val riskScore: Int,
    val summaryMarkdown: String
)

object CallGraphImpactAnalyzer {
    private val SKIP_DIRS = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    private data class Symbol(
        val name: String,
        val file: String,
        val type: SymbolType
    )
    
    private enum class SymbolType {
        CLASS, OBJECT, INTERFACE, FUN, FN, STRUCT, ENUM, TRAIT
    }
    
    fun analyzeImpact(
        repoRoot: File,
        changedFiles: List<String>,
        maxDepth: Int = 2
    ): ImpactReport {
        val repoRootPath = repoRoot.absolutePath
        val allFiles = scanFiles(repoRoot)
        
        // Build symbol declarations: symbol name -> list of files declaring it
        val symbolDeclarations = mutableMapOf<String, MutableSet<String>>()
        // Build file -> symbols declared in it
        val fileToSymbols = mutableMapOf<String, MutableSet<String>>()
        // Build file -> set of symbol names it references
        val fileToReferences = mutableMapOf<String, MutableSet<String>>()
        
        // Extract declarations and references
        for (file in allFiles) {
            val content = try {
                file.readText()
            } catch (e: Exception) {
                ""
            }
            val relativePath = file.relativeTo(repoRoot).path.replace(File.separatorChar, '/')
            
            val symbols = extractDeclarations(content, relativePath)
            if (symbols.isNotEmpty()) {
                fileToSymbols[relativePath] = symbols.map { it.name }.toMutableSet()
                for (sym in symbols) {
                    symbolDeclarations.getOrPut(sym.name) { mutableSetOf() }.add(relativePath)
                }
            }
            
            val refs = extractReferences(content)
            if (refs.isNotEmpty()) {
                fileToReferences[relativePath] = refs
            }
        }
        
        // Find impacted symbols from changed files
        val impactedSymbolsSet = mutableSetOf<String>()
        for (changed in changedFiles) {
            val normalized = changed.replace(File.separatorChar, '/')
            fileToSymbols[normalized]?.let { impactedSymbolsSet.addAll(it) }
        }
        val impactedSymbols = impactedSymbolsSet.toList().sorted()
        
        // Find direct callers (1-hop): files that reference any impacted symbol
        val directCallersSet = mutableSetOf<String>()
        for ((file, refs) in fileToReferences) {
            // Skip if it's a changed file itself
            if (changedFiles.any { it.replace(File.separatorChar, '/') == file }) continue
            // Check if any ref matches impacted symbol
            for (ref in refs) {
                if (impactedSymbolsSet.contains(ref)) {
                    directCallersSet.add(file)
                    break
                }
            }
        }
        val directCallers = directCallersSet.toList().sorted()
        
        // Find transitive dependents up to maxDepth
        val transitiveSet = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>() // file, depth
        // Start with direct callers at depth 1
        for (caller in directCallers) {
            if (!visited.contains(caller)) {
                visited.add(caller)
                if (maxDepth >= 1) {
                    transitiveSet.add(caller)
                }
                if (maxDepth > 1) {
                    queue.add(Pair(caller, 1))
                }
            }
        }
        
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (depth >= maxDepth) continue
            // Find who calls current? Or who current references? 
            // Wait - "transitiveDependents" means files that depend on changed files, transitively.
            // If A changes, B calls A (direct). C calls B (transitive dependent of A).
            // So dependents go up the call chain: callers of callers.
            val currentRefs = fileToReferences[current] ?: emptySet()
            // Find files that reference symbols that current defines? No easier way.
            // Or look for files that call current's symbols? Maybe better: 
            // Find all files that reference any symbol declared in current (or in any file that is a dependent)
            // But simpler: for each file X != current, if X references any symbol declared in current, then X depends on current
            // And transitively, dependents of X are dependents of current.
            for ((otherFile, refs) in fileToReferences) {
                if (otherFile == current) continue
                if (changedFiles.any { it.replace(File.separatorChar, '/') == otherFile }) continue
                if (directCallersSet.contains(otherFile)) continue // already counted
                if (transitiveSet.contains(otherFile)) continue
                
                // Check if otherFile references any symbol declared in current
                val currentSymbols = fileToSymbols[current] ?: emptySet()
                for (ref in refs) {
                    if (currentSymbols.contains(ref)) {
                        transitiveSet.add(otherFile)
                        if (depth + 1 < maxDepth) {
                            queue.add(Pair(otherFile, depth + 1))
                        }
                        break
                    }
                }
            }
        }
        val transitiveDependents = transitiveSet.toList().sorted()
        
        // Compute risk score (deterministic 0..100)
        val totalImpacted = (directCallers.size + transitiveDependents.size).coerceAtLeast(0)
        val fanOut = totalImpacted
        var risk = (fanOut * 15 + directCallers.size * 5 + maxDepth * 3)
        if (impactedSymbols.isNotEmpty()) risk += 10
        if (totalImpacted > 10) risk += 20
        risk = risk.coerceIn(0, 100)
        val riskScore = risk
        
        // Build summary markdown
        val summaryMarkdown = buildString {
            append("## Impact Analysis\n\n")
            append("- **Changed files:** ${changedFiles.size}\n")
            append("- **Direct callers:** ${directCallers.size}\n")
            append("- **Transitive dependents (up to depth $maxDepth):** ${transitiveDependents.size}\n")
            append("- **Impacted symbols:** ${impactedSymbols.size}\n")
            append("- **Risk score:** $riskScore/100\n")
            if (directCallers.isNotEmpty()) {
                append("\n### Direct callers\n")
                directCallers.take(10).forEach { append("- $it\n") }
                if (directCallers.size > 10) append("- ... and ${directCallers.size - 10} more\n")
            }
        }
        
        return ImpactReport(
            changedFiles = changedFiles.map { it.replace(File.separatorChar, '/') },
            directCallers = directCallers,
            transitiveDependents = transitiveDependents,
            impactedSymbols = impactedSymbols,
            riskScore = riskScore,
            summaryMarkdown = summaryMarkdown
        )
    }
    
    private fun scanFiles(repoRoot: File): List<File> {
        val result = mutableListOf<File>()
        repoRoot.walkTopDown()
            .filter { it.isFile }
            .filter { !shouldSkip(it, repoRoot) }
            .filter { it.extension == "kt" || it.extension == "rs" }
            .forEach { result.add(it) }
        return result
    }
    
    private fun shouldSkip(file: File, repoRoot: File): Boolean {
        val relative = file.relativeTo(repoRoot).path
        val parts = relative.split(File.separatorChar)
        for (part in parts) {
            if (SKIP_DIRS.contains(part)) return true
        }
        return false
    }
    
    private fun extractDeclarations(content: String, filePath: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        // Kotlin patterns
        val ktClass = Regex("""^\s*(?:data\s+)?class\s+(\w+)""", RegexOption.MULTILINE)
        val ktObject = Regex("""^\s*object\s+(\w+)""", RegexOption.MULTILINE)
        val ktInterface = Regex("""^\s*interface\s+(\w+)""", RegexOption.MULTILINE)
        val ktFun = Regex("""^\s*(?:inline|suspend|tailrec|operator|override|private|internal|public|protected)?\s*fun\s+(\w+)""", RegexOption.MULTILINE)
        
        ktClass.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.CLASS)) }
        ktObject.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.OBJECT)) }
        ktInterface.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.INTERFACE)) }
        ktFun.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.FUN)) }
        
        // Rust patterns
        val rsFn = Regex("""^\s*fn\s+(\w+)""", RegexOption.MULTILINE)
        val rsStruct = Regex("""^\s*(?:pub\s+)?struct\s+(\w+)""", RegexOption.MULTILINE)
        val rsEnum = Regex("""^\s*(?:pub\s+)?enum\s+(\w+)""", RegexOption.MULTILINE)
        val rsTrait = Regex("""^\s*(?:pub\s+)?trait\s+(\w+)""", RegexOption.MULTILINE)
        
        rsFn.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.FN)) }
        rsStruct.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.STRUCT)) }
        rsEnum.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.ENUM)) }
        rsTrait.findAll(content).forEach { symbols.add(Symbol(it.groupValues[1], filePath, SymbolType.TRAIT)) }
        
        return symbols
    }
    
    private fun extractReferences(content: String): Set<String> {
        val refs = mutableSetOf<String>()
        // Simple identifier pattern - word characters
        val idPattern = Regex("""\b([A-Z][A-Za-z0-9_]*)\b""")
        idPattern.findAll(content).forEach { 
            val name = it.groupValues[1]
            // Filter out common types/literals? Keep as is for simplicity
            refs.add(name)
        }
        // Also lowercase function calls
        val fnPattern = Regex("""\b([a-z][A-Za-z0-9_]*)\s*\(""")
        fnPattern.findAll(content).forEach {
            refs.add(it.groupValues[1])
        }
        return refs
    }
}
