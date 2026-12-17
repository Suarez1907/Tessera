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
    
    private val kotlinDeclPattern = Pattern.compile(
        """^(?:public\s+|internal\s+|private\s+|protected\s+)?(?:abstract\s+|open\s+|sealed\s+|data\s+|enum\s+|annotation\s+)?(?:class|object|interface|fun)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        Pattern.MULTILINE
    )
    
    private val rustDeclPattern = Pattern.compile(
        """^(?:pub\s+)?(?:unsafe\s+)?(?:async\s+)?(?:const\s+)?(?:extern\s+)?(?:fn|struct|enum|trait)\s+([A-Za-z_][A-Za-z0-9_]*)""",
        Pattern.MULTILINE
    )
    
    private val ignoredDirs = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val allFiles = scanFiles(repoRoot)
        val fileToSymbols = mutableMapOf<String, Set<String>>()
        val symbolToFiles = mutableMapOf<String, MutableSet<String>>()
        
        // Extract declarations
        for (file in allFiles) {
            val symbols = extractDeclarations(file, repoRoot)
            if (symbols.isNotEmpty()) {
                val relPath = getRelativePath(file, repoRoot)
                fileToSymbols[relPath] = symbols.toSet()
                for (sym in symbols) {
                    symbolToFiles.getOrPut(sym) { mutableSetOf() }.add(relPath)
                }
            }
        }
        
        // Find impacted symbols from changed files
        val impactedSymbols = mutableSetOf<String>()
        for (changed in changedFiles) {
            fileToSymbols[changed]?.let { impactedSymbols.addAll(it) }
        }
        
        // Find direct callers (1-hop)
        val directCallers = mutableSetOf<String>()
        for (file in allFiles) {
            val relPath = getRelativePath(file, repoRoot)
            if (changedFiles.contains(relPath)) continue
            val content = file.readText()
            for (sym in impactedSymbols) {
                if (content.contains(sym) && !isDeclaration(content, sym)) {
                    directCallers.add(relPath)
                    break
                }
            }
        }
        
        // Find transitive dependents up to maxDepth
        val transitiveDependents = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = mutableListOf<Pair<String, Int>>()
        directCallers.forEach { queue.add(it to 1) }
        visited.addAll(directCallers)
        
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeAt(0)
            if (depth < maxDepth) {
                for (file in allFiles) {
                    val relPath = getRelativePath(file, repoRoot)
                    if (changedFiles.contains(relPath) || directCallers.contains(relPath) || visited.contains(relPath)) continue
                    val content = file.readText()
                    // Check if this file references any symbol from current file
                    fileToSymbols[current]?.let { syms ->
                        for (sym in syms) {
                            if (content.contains(sym)) {
                                transitiveDependents.add(relPath)
                                visited.add(relPath)
                                queue.add(relPath to depth + 1)
                                break
                            }
                        }
                    }
                }
            }
        }
        
        val allImpacted = (directCallers + transitiveDependents).toList().distinct()
        val riskScore = calculateRiskScore(directCallers.size, transitiveDependents.size, maxDepth)
        
        val summaryMarkdown = buildSummary(changedFiles, directCallers.toList(), transitiveDependents.toList(), riskScore)
        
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
        scanRecursive(repoRoot, result)
        return result
    }
    
    private fun scanRecursive(dir: File, result: MutableList<File>) {
        if (dir.name in ignoredDirs) return
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { file ->
            if (file.isDirectory) {
                scanRecursive(file, result)
            } else if (file.extension == "kt" || file.extension == "rs") {
                result.add(file)
            }
        }
    }
    
    private fun extractDeclarations(file: File, repoRoot: File): List<String> {
        val content = file.readText()
        val symbols = mutableListOf<String>()
        if (file.extension == "kt") {
            val matcher = kotlinDeclPattern.matcher(content)
            while (matcher.find()) {
                symbols.add(matcher.group(1))
            }
        } else if (file.extension == "rs") {
            val matcher = rustDeclPattern.matcher(content)
            while (matcher.find()) {
                symbols.add(matcher.group(1))
            }
        }
        return symbols.distinct()
    }
    
    private fun isDeclaration(content: String, symbol: String): Boolean {
        // Simple heuristic: if it appears after class/fun/struct etc in declaration
        return kotlinDeclPattern.matcher(content).find() { it.group(1) == symbol } ||
               rustDeclPattern.matcher(content).find() { it.group(1) == symbol }
    }
    
    private fun getRelativePath(file: File, repoRoot: File): String {
        return file.relativeTo(repoRoot).path.replace(File.separatorChar, '/')
    }
    
    private fun calculateRiskScore(directCount: Int, transitiveCount: Int, maxDepth: Int): Int {
        val total = directCount + transitiveCount
        val score = (total * 10 + directCount * 5 + maxDepth * 2).coerceAtMost(100)
        return if (score == 0) 0 else score.coerceIn(1, 100)
    }
    
    private fun buildSummary(
        changedFiles: List<String>,
        directCallers: List<String>,
        transitiveDependents: List<String>,
        riskScore: Int
    ): String {
        val sb = StringBuilder()
        sb.append("## Impact Analysis\n\n")
        sb.append("**Changed files:** ${changedFiles.size}\n")
        if (changedFiles.isNotEmpty()) {
            changedFiles.forEach { sb.append("- $it\n") }
        }
        sb.append("\n**Direct callers:** ${directCallers.size}\n")
        if (directCallers.isNotEmpty()) {
            directCallers.take(10).forEach { sb.append("- $it\n") }
            if (directCallers.size > 10) sb.append("- ... and ${directCallers.size - 10} more\n")
        }
        sb.append("\n**Transitive dependents:** ${transitiveDependents.size}\n")
        if (transitiveDependents.isNotEmpty()) {
            transitiveDependents.take(10).forEach { sb.append("- $it\n") }
            if (transitiveDependents.size > 10) sb.append("- ... and ${transitiveDependents.size - 10} more\n")
        }
        sb.append("\n**Risk score:** $riskScore/100\n")
        return sb.toString()
    }
}
