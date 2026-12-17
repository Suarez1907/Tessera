package com.suarez.coder.vps.graph

import java.io.File
import java.util.*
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
    
    private val KOTLIN_CLASS = Pattern.compile("""^\s*(?:public|internal|private|protected|sealed|data|enum|annotation|inline|value|expect|actual|abstract|open|final)?\s*(class|object|interface)\s+([A-Z][A-Za-z0-9_]*)""")
    private val KOTLIN_FUN = Pattern.compile("""^\s*(?:public|internal|private|protected|inline|tailrec|suspend|operator|infix|override|open|final|expect|actual|const|external)?\s*fun\s+(?:[A-Z][A-Za-z0-9_]*(?:\.[A-Z][A-Za-z0-9_]*)*\.|)([a-z][A-Za-z0-9_]*)""")
    
    private val RUST_DECL = Pattern.compile("""^\s*(?:pub(?:\([^)]+\))?\s+)?(fn|struct|enum|trait)\s+([A-Za-z_][A-Za-z0-9_]*)""")
    
    private val KOTLIN_IMPORT = Pattern.compile("""^\s*import\s+([^\s]+)""")
    private val RUST_USE = Pattern.compile("""^\s*use\s+([^\s;]+)""")
    
    private val UPPER_ID = Pattern.compile("""\b([A-Z][A-Za-z0-9_]*)\b""")
    private val LOWER_CALL = Pattern.compile("""\b([a-z_][A-Za-z0-9_]*)\s*\(""")
    
    private val SKIP_DIRS = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val repo = repoRoot.absoluteFile
        val changed = changedFiles.map { normalize(repo, it) }.toSet()
        
        val allFiles = scanFiles(repo)
        val fileDecls = mutableMapOf<String, Set<String>>() // file -> symbols declared
        val symbolDeclFiles = mutableMapOf<String, MutableSet<String>>() // symbol -> files declaring it
        
        for (f in allFiles) {
            val decls = extractDeclarations(File(repo, f))
            if (decls.isNotEmpty()) {
                fileDecls[f] = decls.toSet()
                decls.forEach { sym ->
                    symbolDeclFiles.getOrPut(sym) { mutableSetOf() }.add(f)
                }
            }
        }
        
        val directCallers = mutableSetOf<String>()
        val impactedSymbols = mutableSetOf<String>()
        
        // Find symbols declared in changed files
        changed.forEach { cf ->
            fileDecls[cf]?.forEach { sym -> impactedSymbols.add(sym) }
        }
        
        // Find direct callers: files that reference any symbol declared in changed files
        for (f in allFiles) {
            if (changed.contains(f)) continue
            val refs = extractReferences(File(repo, f))
            var isCaller = false
            for (ref in refs) {
                changed.forEach { cf ->
                    if (fileDecls[cf]?.contains(ref) == true) {
                        isCaller = true
                    }
                }
                if (isCaller) break
            }
            if (isCaller) {
                directCallers.add(f)
            }
        }
        
        // Transitive dependents up to maxDepth
        val transitive = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        visited.addAll(directCallers)
        val queue = ArrayDeque<Pair<String, Int>>()
        directCallers.forEach { queue.addLast(it to 1) }
        
        while (queue.isNotEmpty()) {
            val (cur, depth) = queue.pollFirst()
            if (depth < maxDepth) {
                for (f in allFiles) {
                    if (changed.contains(f) || directCallers.contains(f) || transitive.contains(f) || f == cur) continue
                    val refs = extractReferences(File(repo, f))
                    val curDecls = fileDecls[cur] ?: emptySet()
                    if (refs.any { curDecls.contains(it) }) {
                        if (visited.add(f)) {
                            transitive.add(f)
                            queue.addLast(f to depth + 1)
                        }
                    }
                }
            }
        }
        
        val allDependents = (directCallers + transitive).toList().sorted()
        val risk = computeRiskScore(changed.size, directCallers.size, allDependents.size, maxDepth)
        val summary = buildSummary(changed.toList().sorted(), directCallers.toList().sorted(), allDependents, risk)
        
        return ImpactReport(
            changedFiles = changed.toList().sorted(),
            directCallers = directCallers.toList().sorted(),
            transitiveDependents = transitive.toList().sorted(),
            impactedSymbols = impactedSymbols.toList().sorted(),
            riskScore = risk,
            summaryMarkdown = summary
        )
    }
    
    private fun scanFiles(repo: File): List<String> {
        val result = mutableListOf<String>()
        fun walk(dir: File) {
            if (!dir.exists() || !dir.isDirectory) return
            if (SKIP_DIRS.contains(dir.name)) return
            dir.listFiles()?.forEach { f ->
                if (f.isDirectory) {
                    walk(f)
                } else if (f.isFile) {
                    val name = f.name
                    if (name.endsWith(".kt") || name.endsWith(".rs")) {
                        result.add(relPath(repo, f))
                    }
                }
            }
        }
        walk(repo)
        return result
    }
    
    private fun extractDeclarations(file: File): List<String> {
        if (!file.exists()) return emptyList()
        val content = file.readText()
        val decls = mutableListOf<String>()
        val isRust = file.name.endsWith(".rs")
        
        if (isRust) {
            RUST_DECL.matcher(content).results().forEach { m ->
                m.group(2)?.let { decls.add(it) }
            }
        } else {
            KOTLIN_CLASS.matcher(content).results().forEach { m ->
                m.group(2)?.let { decls.add(it) }
            }
            KOTLIN_FUN.matcher(content).results().forEach { m ->
                m.group(1)?.let { decls.add(it) }
            }
        }
        return decls.distinct()
    }
    
    private fun extractReferences(file: File): Set<String> {
        if (!file.exists()) return emptySet()
        val content = file.readText()
        val refs = mutableSetOf<String>()
        val isRust = file.name.endsWith(".rs")
        
        if (isRust) {
            RUST_USE.matcher(content).results().forEach { r ->
                val path = r.group(1)
                val parts = path.replace("::", "/").split("/")
                if (parts.isNotEmpty()) {
                    val last = parts.last().replace("{", "").replace("}", "").trim()
                    if (last.isNotEmpty() && last != "self" && last != "super" && last != "crate") {
                        refs.add(last)
                    }
                }
            }
        } else {
            KOTLIN_IMPORT.matcher(content).results().forEach { r ->
                val path = r.group(1)
                val last = path.substringAfterLast('.').substringBeforeLast(';').substringBeforeLast(',')
                if (last.isNotEmpty() && last != "*") {
                    refs.add(last)
                }
            }
        }
        
        UPPER_ID.matcher(content).results().forEach { r ->
            refs.add(r.group(1))
        }
        LOWER_CALL.matcher(content).results().forEach { r ->
            refs.add(r.group(1))
        }
        return refs
    }
    
    private fun normalize(repo: File, path: String): String {
        val f = File(path)
        return if (f.isAbsolute) relPath(repo, f) else {
            relPath(repo, File(repo, path))
        }
    }
    
    private fun relPath(repo: File, f: File): String {
        return try {
            repo.toPath().relativize(f.absoluteFile.toPath()).toString().replace(File.separatorChar, '/')
        } catch (e: Exception) {
            f.path.replace(repo.path, "").trimStart('/', File.separatorChar)
        }
    }
    
    private fun computeRiskScore(changed: Int, direct: Int, dependents: Int, maxDepth: Int): Int {
        var score = changed * 2 + direct * 8 + dependents * 5 + maxDepth * 3
        if (score > 100) score = 100
        if (score < 0) score = 0
        return score
    }
    
    private fun buildSummary(changed: List<String>, direct: List<String>, dependents: List<String>, risk: Int): String {
        val sb = StringBuilder()
        sb.append("# Impact Analysis\n\n")
        sb.append("**Risk Score:** $risk/100\n\n")
        sb.append("**Changed Files:** ${changed.size}\n")
        if (changed.isNotEmpty()) {
            changed.take(10).forEach { sb.append("- $it\n") }
            if (changed.size > 10) sb.append("- ... +${changed.size - 10} more\n")
        }
        sb.append("\n**Direct Callers (1-hop):** ${direct.size}\n")
        if (direct.isNotEmpty()) {
            direct.take(10).forEach { sb.append("- $it\n") }
            if (direct.size > 10) sb.append("- ... +${direct.size - 10} more\n")
        }
        sb.append("\n**Transitive Dependents:** ${dependents.size - direct.size}\n")
        sb.append("\n**Total Impacted Files:** ${dependents.size}\n")
        return sb.toString()
    }
}
