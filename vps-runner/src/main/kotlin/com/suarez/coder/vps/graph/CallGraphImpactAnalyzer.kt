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
    
    private val KT_DECL_PATTERNS = listOf(
        Regex("""^\s*(?:public|internal|private|protected)?\s*(class|object|interface)\s+([A-Za-z0-9_]+)"""),
        Regex("""^\s*(?:public|internal|private|protected|inline|suspend|tailrec|operator|override|abstract|open|final|const|expect|actual)?\s*fun\s+([A-Za-z0-9_]+)\s*\(""")
    )
    
    private val RS_DECL_PATTERNS = listOf(
        Regex("""^\s*(?:pub\s+)?(fn|struct|enum|trait)\s+([A-Za-z0-9_]+)""")
    )
    
    data class SymbolDecl(
        val symbol: String,
        val file: String,
        val kind: String
    )
    
    data class FileSymbols(
        val file: String,
        val symbols: Set<String>
    )
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val normalizedChanged = changedFiles.map { normalizePath(repoRoot, it) }.toSet()
        val allFiles = findSourceFiles(repoRoot)
        
        // Map file -> declared symbols
        val fileToSymbols = mutableMapOf<String, MutableSet<String>>()
        val symbolToFiles = mutableMapOf<String, MutableSet<String>>()
        
        for (file in allFiles) {
            val relPath = normalizePath(repoRoot, file)
            val symbols = extractDeclarations(file)
            if (symbols.isNotEmpty()) {
                fileToSymbols[relPath] = symbols.toMutableSet()
                for (sym in symbols) {
                    symbolToFiles.getOrPut(sym) { mutableSetOf() }.add(relPath)
                }
            }
        }
        
        // Find symbols declared in changed files
        val changedSymbols = mutableSetOf<String>()
        for (cf in normalizedChanged) {
            fileToSymbols[cf]?.let { changedSymbols.addAll(it) }
        }
        
        // Find direct callers (files that reference changed symbols) - 1-hop
        val directCallers = mutableSetOf<String>()
        for (file in allFiles) {
            val relPath = normalizePath(repoRoot, file)
            if (normalizedChanged.contains(relPath)) continue
            val content = readFileSafe(file) ?: continue
            for (sym in changedSymbols) {
                if (containsSymbolReference(content, sym)) {
                    directCallers.add(relPath)
                    break
                }
            }
        }
        
        // Compute transitive dependents up to maxDepth
        val transitiveDependents = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>() // file, depth
        for (caller in directCallers) {
            if (!visited.contains(caller)) {
                visited.add(caller)
                queue.addLast(Pair(caller, 1))
            }
        }
        
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (depth >= maxDepth) {
                transitiveDependents.add(current)
                continue
            }
            // Find who calls current? Or just stop at maxDepth - collect as dependent at this level
            transitiveDependents.add(current)
            // For simplicity, we treat directCallers as 1-hop and also include them in transitive up to depth
            // But spec says: directCallers = 1-hop, transitiveDependents = up to maxDepth-hop (excluding maybe 1-hop? check naming)
            // "computes 1-hop (directCallers) and up to maxDepth-hop (transitiveDependents) impacted files"
            // Usually transitive includes deeper; but keep as collected
        }
        
        // Better approach: compute all dependents at depths 1..maxDepth
        val allDependentsByDepth = mutableMapOf<Int, Set<String>>()
        val dependentsAtDepth = mutableSetOf<String>()
        // BFS from changed files: depth 1 = direct callers
        val seen = mutableSetOf<String>()
        val q = ArrayDeque<Pair<String, Int>>()
        // Start by exploring from changed? Or find callers of changed (depth 1)
        // We already have directCallers at depth 1
        val resultDeps = mutableSetOf<String>()
        // Recompute properly
        val visited2 = mutableSetOf<String>()
        val queue2 = ArrayDeque<Pair<String, Int>>()
        for (caller in directCallers) {
            if (!visited2.contains(caller)) {
                visited2.add(caller)
                queue2.addLast(Pair(caller, 1))
                if (1 <= maxDepth) {
                    resultDeps.add(caller)
                }
            }
        }
        while (queue2.isNotEmpty()) {
            val (cur, d) = queue2.removeFirst()
            if (d >= maxDepth) continue
            // Find callers of cur? (who depends on cur)
            val curSymbols = fileToSymbols[cur] ?: emptySet()
            for (file in allFiles) {
                val rel = normalizePath(repoRoot, file)
                if (normalizedChanged.contains(rel) || rel == cur || visited2.contains(rel)) continue
                val content = readFileSafe(file) ?: continue
                var refs = false
                for (sym in curSymbols) {
                    if (containsSymbolReference(content, sym)) {
                        refs = true
                        break
                    }
                }
                if (refs) {
                    val nd = d + 1
                    visited2.add(rel)
                    if (nd <= maxDepth) {
                        resultDeps.add(rel)
                    }
                    queue2.addLast(Pair(rel, nd))
                }
            }
        }
        
        val transitiveList = resultDeps.filter { !directCallers.contains(it) }.distinct()
        val directList = directCallers.toList().distinct().sorted()
        val allImpacted = (directList + transitiveList).distinct().sorted()
        
        // impactedSymbols
        val impactedSymbolsSet = changedSymbols.toMutableSet()
        // also symbols in impacted files? keep as changed + symbols referenced? spec says "impactedSymbols: List<String>"
        // "impactedSymbols, etkilenen sembol adlarını içerir" - likely symbols declared in changed or affected
        val impactedSymbolsList = impactedSymbolsSet.toList().sorted()
        
        // riskScore
        val riskScore = computeRiskScore(directList.size, resultDeps.size, maxDepth, allImpacted.size)
        
        // summary
        val summary = buildSummary(normalizedChanged.toList().sorted(), directList, transitiveList, riskScore)
        
        return ImpactReport(
            changedFiles = normalizedChanged.toList().sorted(),
            directCallers = directList,
            transitiveDependents = transitiveList.sorted(),
            impactedSymbols = impactedSymbolsList,
            riskScore = riskScore,
            summaryMarkdown = summary
        )
    }
    
    private fun findSourceFiles(root: File): List<File> {
        val result = mutableListOf<File>()
        fun walk(dir: File) {
            if (!dir.isDirectory) return
            val name = dir.name
            if (name in SKIP_DIRS) return
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isDirectory) {
                    walk(f)
                } else {
                    val ext = f.extension.lowercase()
                    if (ext == "kt" || ext == "rs") {
                        result.add(f)
                    }
                }
            }
        }
        walk(root)
        return result
    }
    
    private fun extractDeclarations(file: File): Set<String> {
        val content = readFileSafe(file) ?: return emptySet()
        val symbols = mutableSetOf<String>()
        val ext = file.extension.lowercase()
        if (ext == "kt") {
            for (pat in KT_DECL_PATTERNS) {
                pat.findAll(content).forEach { m ->
                    val groups = m.groupValues
                    if (groups.size >= 3) {
                        // fun pattern group 1 is name; class/object/interface group 2 is name
                        val name = if (groups[1] == "class" || groups[1] == "object" || groups[1] == "interface") {
                            groups[2]
                        } else {
                            groups[1]
                        }
                        if (name.isNotEmpty()) symbols.add(name)
                    } else if (groups.size == 2) {
                        symbols.add(groups[1])
                    }
                }
            }
        } else if (ext == "rs") {
            for (pat in RS_DECL_PATTERNS) {
                pat.findAll(content).forEach { m ->
                    if (m.groupValues.size >= 3) {
                        symbols.add(m.groupValues[2])
                    }
                }
            }
        }
        return symbols
    }
    
    private fun containsSymbolReference(content: String, symbol: String): Boolean {
        // Simple word boundary check
        val regex = Regex("""\b$symbol\b""")
        return regex.containsMatchIn(content)
    }
    
    private fun readFileSafe(file: File): String? {
        return try {
            file.readText()
        } catch (e: Exception) {
            null
        }
    }
    
    private fun normalizePath(repoRoot: File, path: String): String {
        val f = File(path)
        return if (f.isAbsolute) {
            try {
                f.relativeTo(repoRoot).path.replace(File.separatorChar, '/')
            } catch (e: Exception) {
                path.replace(File.separatorChar, '/')
            }
        } else {
            path.replace(File.separatorChar, '/')
        }
    }
    
    private fun computeRiskScore(direct: Int, transitive: Int, maxDepth: Int, total: Int): Int {
        // Deterministic scoring
        val score = (direct * 15 + transitive * 10 + total * 5 + maxDepth * 3)
        return if (score > 100) 100 else if (score < 0) 0 else score
    }
    
    private fun buildSummary(changed: List<String>, direct: List<String>, transitive: List<String>, risk: Int): String {
        val sb = StringBuilder()
        sb.append("## Impact Analysis\n\n")
        sb.append("- **Changed files:** ${changed.size}\n")
        sb.append("- **Direct callers (1-hop):** ${direct.size}\n")
        sb.append("- **Transitive dependents (up to depth):** ${transitive.size}\n")
        sb.append("- **Risk score:** $risk/100\n\n")
        if (direct.isNotEmpty()) {
            sb.append("### Direct callers\n")
            direct.take(10).forEach { sb.append("- $it\n") }
            if (direct.size > 10) sb.append("- ... and ${direct.size - 10} more\n")
            sb.append("\n")
        }
        if (transitive.isNotEmpty()) {
            sb.append("### Transitive dependents\n")
            transitive.take(10).forEach { sb.append("- $it\n") }
            if (transitive.size > 10) sb.append("- ... and ${transitive.size - 10} more\n")
        }
        return sb.toString()
    }
}
