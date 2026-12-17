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
    
    private val kotlinDeclPatterns = listOf(
        Pattern.compile("^\\s*(class|object|interface)\\s+([A-Za-z0-9_]+)"),
        Pattern.compile("^\\s*fun\\s+([A-Za-z0-9_]+)\\s*\\(")
    )
    
    private val rustDeclPatterns = listOf(
        Pattern.compile("^\\s*(fn|struct|enum|trait)\\s+([A-Za-z0-9_]+)")
    )
    
    private val ignoredDirs = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val allFiles = scanFiles(repoRoot)
        val symbolToFiles = buildSymbolIndex(allFiles, repoRoot)
        val fileToSymbols = buildFileSymbolIndex(allFiles, repoRoot)
        val fileToReferences = buildReferenceIndex(allFiles, repoRoot, symbolToFiles.keys)
        
        val changedFileSet = changedFiles.toSet()
        val impactedSymbols = mutableSetOf<String>()
        changedFileSet.forEach { filePath ->
            impactedSymbols.addAll(fileToSymbols[filePath] ?: emptySet())
        }
        
        // Compute direct callers (1-hop)
        val directCallers = mutableSetOf<String>()
        changedFileSet.forEach { changedFile ->
            val symbols = fileToSymbols[changedFile] ?: emptySet()
            symbols.forEach { symbol ->
                symbolToFiles[symbol]?.forEach { file ->
                    val relPath = getRelativePath(repoRoot, file)
                    if (relPath != changedFile && !changedFileSet.contains(relPath)) {
                        directCallers.add(relPath)
                    }
                }
            }
        }
        
        // Compute transitive dependents up to maxDepth
        val transitiveDependents = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        var currentLevel = directCallers.toSet()
        var depth = 1
        while (depth < maxDepth && currentLevel.isNotEmpty()) {
            val nextLevel = mutableSetOf<String>()
            currentLevel.forEach { filePath ->
                if (visited.add(filePath)) {
                    val symbols = fileToSymbols[filePath] ?: emptySet()
                    symbols.forEach { symbol ->
                        symbolToFiles[symbol]?.forEach { file ->
                            val relPath = getRelativePath(repoRoot, file)
                            if (!changedFileSet.contains(relPath) && 
                                !directCallers.contains(relPath) && 
                                !transitiveDependents.contains(relPath)) {
                                nextLevel.add(relPath)
                            }
                        }
                    }
                }
            }
            transitiveDependents.addAll(nextLevel)
            currentLevel = nextLevel
            depth++
        }
        
        val totalImpacted = directCallers.size + transitiveDependents.size
        val riskScore = computeRiskScore(totalImpacted, directCallers.size, maxDepth)
        
        val summaryMarkdown = buildSummaryMarkdown(
            changedFiles,
            directCallers.toList(),
            transitiveDependents.toList(),
            impactedSymbols.toList(),
            riskScore
        )
        
        return ImpactReport(
            changedFiles = changedFiles,
            directCallers = directCallers.toList().sorted(),
            transitiveDependents = transitiveDependents.toList().sorted(),
            impactedSymbols = impactedSymbols.toList().sorted(),
            riskScore = riskScore,
            summaryMarkdown = summaryMarkdown
        )
    }
    
    private fun scanFiles(repoRoot: File): List<File> {
        val result = mutableListOf<File>()
        scanRecursively(repoRoot, repoRoot, result)
        return result
    }
    
    private fun scanRecursively(root: File, current: File, result: MutableList<File>) {
        if (current.isDirectory) {
            if (current.name in ignoredDirs) return
            current.listFiles()?.forEach { scanRecursively(root, it, result) }
        } else {
            if (current.extension == "kt" || current.extension == "rs") {
                result.add(current)
            }
        }
    }
    
    private fun buildSymbolIndex(files: List<File>, repoRoot: File): Map<String, Set<File>> {
        val index = mutableMapOf<String, MutableSet<File>>()
        files.forEach { file ->
            extractDeclarations(file).forEach { symbol ->
                index.getOrPut(symbol) { mutableSetOf() }.add(file)
            }
        }
        return index
    }
    
    private fun buildFileSymbolIndex(files: List<File>, repoRoot: File): Map<String, Set<String>> {
        val index = mutableMapOf<String, MutableSet<String>>()
        files.forEach { file ->
            val relPath = getRelativePath(repoRoot, file)
            index.getOrPut(relPath) { mutableSetOf() }.addAll(extractDeclarations(file))
        }
        return index
    }
    
    private fun buildReferenceIndex(files: List<File>, repoRoot: File, symbols: Set<String>): Map<String, Set<String>> {
        // Simple reference index - for now just track which files reference which symbols
        return emptyMap()
    }
    
    private fun extractDeclarations(file: File): List<String> {
        val content = file.readText()
        val symbols = mutableSetOf<String>()
        val lines = content.lines()
        
        if (file.extension == "kt") {
            lines.forEach { line ->
                kotlinDeclPatterns.forEach { pattern ->
                    val matcher = pattern.matcher(line)
                    if (matcher.find()) {
                        val symbol = if (matcher.groupCount() >= 2) matcher.group(2) else matcher.group(1)
                        symbols.add(symbol)
                    }
                }
            }
        } else if (file.extension == "rs") {
            lines.forEach { line ->
                rustDeclPatterns.forEach { pattern ->
                    val matcher = pattern.matcher(line)
                    if (matcher.find()) {
                        symbols.add(matcher.group(2))
                    }
                }
            }
        }
        return symbols.toList()
    }
    
    private fun getRelativePath(root: File, file: File): String {
        return root.toPath().relativize(file.toPath()).toString().replace('\\', '/')
    }
    
    private fun computeRiskScore(totalImpacted: Int, directCallers: Int, maxDepth: Int): Int {
        if (totalImpacted == 0) return 0
        val base = (totalImpacted * 15).coerceAtMost(70)
        val depthBonus = (maxDepth * 5).coerceAtMost(20)
        val fanOutBonus = if (directCallers > 3) 10 else 0
        return (base + depthBonus + fanOutBonus).coerceIn(0, 100)
    }
    
    private fun buildSummaryMarkdown(
        changedFiles: List<String>,
        directCallers: List<String>,
        transitiveDependents: List<String>,
        impactedSymbols: List<String>,
        riskScore: Int
    ): String {
        val sb = StringBuilder()
        sb.append("# Impact Analysis\n\n")
        sb.append("**Risk score:** $riskScore/100\n\n")
        sb.append("**Changed files:** ${changedFiles.size}\n")
        changedFiles.forEach { sb.append("- $it\n") }
        sb.append("\n")
        sb.append("**Direct callers:** ${directCallers.size}\n")
        if (directCallers.isNotEmpty()) {
            directCallers.take(10).forEach { sb.append("- $it\n") }
            if (directCallers.size > 10) sb.append("- ... and ${directCallers.size - 10} more\n")
        }
        sb.append("\n")
        sb.append("**Transitive dependents:** ${transitiveDependents.size}\n")
        if (transitiveDependents.isNotEmpty()) {
            transitiveDependents.take(10).forEach { sb.append("- $it\n") }
            if (transitiveDependents.size > 10) sb.append("- ... and ${transitiveDependents.size - 10} more\n")
        }
        sb.append("\n")
        sb.append("**Impacted symbols:** ${impactedSymbols.size}\n")
        if (impactedSymbols.isNotEmpty()) {
            impactedSymbols.take(10).forEach { sb.append("- $it\n") }
            if (impactedSymbols.size > 10) sb.append("- ... and ${impactedSymbols.size - 10} more\n")
        }
        return sb.toString()
    }
}
