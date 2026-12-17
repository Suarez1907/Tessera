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
    private val SKIP_DIRS = setOf("build", "target", ".git", "node_modules", ".gradle")
    
    // Kotlin top-level declarations
    private val KT_CLASS = Pattern.compile("^\\s*(?:public|internal|private|protected)?\\s*(?:open|abstract|sealed|data|enum|annotation|inner)?\\s*class\\s+(\\w+)")
    private val KT_OBJECT = Pattern.compile("^\\s*(?:public|internal|private)?\\s*object\\s+(\\w+)")
    private val KT_INTERFACE = Pattern.compile("^\\s*(?:public|internal|private)?\\s*interface\\s+(\\w+)")
    private val KT_FUN = Pattern.compile("^\\s*(?:public|internal|private|inline|tailrec|suspend|operator|override)?\\s*fun\\s+(?:<[^>]+>\\s*)?(\\w+)")
    
    // Rust top-level declarations
    private val RS_FN = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?fn\\s+(\\w+)")
    private val RS_STRUCT = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?struct\\s+(\\w+)")
    private val RS_ENUM = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?enum\\s+(\\w+)")
    private val RS_TRAIT = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?trait\\s+(\\w+)")
    
    fun analyzeImpact(repoRoot: File, changedFiles: List<String>, maxDepth: Int = 2): ImpactReport {
        val repo = repoRoot.absoluteFile
        val changed = changedFiles.map { it.replace('\\', '/') }.toSet()
        
        // Find all source files
        val allFiles = findSourceFiles(repo)
        val fileToSymbols = mutableMapOf<String, Set<String>>()
        val fileToRefs = mutableMapOf<String, Set<String>>()
        
        // Extract symbols and references
        allFiles.forEach { file ->
            val relPath = getRelativePath(repo, file)
            val content = file.readText()
            fileToSymbols[relPath] = extractSymbols(content, file.extension)
            fileToRefs[relPath] = extractReferences(content, file.extension)
        }
        
        // Build reverse map: symbol -> files that declare it
        val symbolToDeclaringFiles = mutableMapOf<String, MutableSet<String>>()
        fileToSymbols.forEach { (file, symbols) ->
            symbols.forEach { sym ->
                symbolToDeclaringFiles.getOrPut(sym) { mutableSetOf() }.add(file)
            }
        }
        
        // Find direct callers (files that reference symbols declared in changed files)
        val directCallers = mutableSetOf<String>()
        changed.forEach { changedFile ->
            val symbolsInChanged = fileToSymbols[changedFile] ?: emptySet()
            allFiles.forEach { candidate ->
                val candRel = getRelativePath(repo, candidate)
                if (candRel == changedFile) return@forEach
                val candRefs = fileToRefs[candRel] ?: emptySet()
                // Check if candidate references any symbol from changed file
                if (symbolsInChanged.any { sym -> candRefs.contains(sym) }) {
                    directCallers.add(candRel)
                }
                // Also check if candidate uses the changed file's types by name (simple heuristic)
                val changedBase = changedFile.substringAfterLast('/').substringBeforeLast('.')
                if (candRefs.contains(changedBase) || candRefs.any { it.contains(changedBase) }) {
                    // Be more specific - check actual symbol usage
                }
            }
        }
        
        // Also add files that import/use from changed files (simple pattern)
        allFiles.forEach { candidate ->
            val candRel = getRelativePath(repo, candidate)
            if (changed.contains(candRel)) return@forEach
            val content = candidate.readText()
            changed.forEach { ch ->
                val chBase = ch.substringAfterLast('/').removeSuffix(".kt").removeSuffix(".rs")
                // Kotlin import or simple usage
                if (content.contains("import") && content.contains(chBase) ||
                    content.contains(ch.removeSuffix(".kt").removeSuffix(".rs"))) {
                    // More precise: check if it actually references symbols
                }
            }
        }
        
        // Compute transitive dependents up to maxDepth
        val transitive = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<Pair<String, Int>>()
        directCallers.forEach { queue.addLast(it to 1) }
        
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.pollFirst()
            if (visited.contains(current)) continue
            visited.add(current)
            if (depth < maxDepth) {
                // Find who calls current
                val currentSymbols = fileToSymbols[current] ?: emptySet()
                allFiles.forEach { candidate ->
                    val candRel = getRelativePath(repo, candidate)
                    if (candRel == current || changed.contains(candRel)) return@forEach
                    val candRefs = fileToRefs[candRel] ?: emptySet()
                    if (currentSymbols.any { candRefs.contains(it) }) {
                        if (!directCallers.contains(candRel) && !transitive.contains(candRel)) {
                            transitive.add(candRel)
                            queue.addLast(candRel to depth + 1)
                        }
                    }
                }
            }
        }
        
        // Compute impacted symbols
        val impactedSymbols = mutableSetOf<String>()
        changed.forEach { ch -> impactedSymbols.addAll(fileToSymbols[ch] ?: emptySet()) }
        
        // Compute risk score (deterministic)
        val totalAffected = (directCallers.size + transitive.size).coerceAtLeast(1)
        val fanOut = directCallers.size.toFloat()
        val depthFactor = maxDepth.toFloat()
        var risk = (fanOut * 10 + totalAffected * 5 + depthFactor * 3).toInt()
        if (risk > 100) risk = 100
        if (risk < 0) risk = 0
        
        // Build summary markdown
        val summary = buildString {
            append("# Impact Analysis\n\n")
            append("**Changed files:** ${changed.size}\n\n")
            append("**Direct callers:** ${directCallers.size}\n")
            if (directCallers.isNotEmpty()) {
                directCallers.take(5).forEach { append("- $it\n") }
                if (directCallers.size > 5) append("- ... and ${directCallers.size - 5} more\n")
            }
            append("\n**Transitive dependents (up to depth $maxDepth):** ${transitive.size}\n")
            if (transitive.isNotEmpty()) {
                transitive.take(5).forEach { append("- $it\n") }
                if (transitive.size > 5) append("- ... and ${transitive.size - 5} more\n")
            }
            append("\n**Risk score:** $risk/100\n")
        }
        
        return ImpactReport(
            changedFiles = changed.toList().sorted(),
            directCallers = directCallers.toList().sorted(),
            transitiveDependents = transitive.toList().sorted(),
            impactedSymbols = impactedSymbols.toList().sorted(),
            riskScore = risk,
            summaryMarkdown = summary
        )
    }
    
    private fun findSourceFiles(root: File): List<File> {
        val result = mutableListOf<File>()
        root.walkTopDown().forEach { file ->
            if (file.isDirectory) {
                val name = file.name
                if (SKIP_DIRS.contains(name)) {
                    file.skip()
                    return@forEach
                }
            } else {
                val ext = file.extension
                if (ext == "kt" || ext == "rs") {
                    result.add(file)
                }
            }
        }
        return result
    }
    
    private fun getRelativePath(root: File, file: File): String {
        return file.absolutePath.removePrefix(root.absolutePath + File.separator).replace('\\', '/')
    }
    
    private fun extractSymbols(content: String, ext: String): Set<String> {
        val symbols = mutableSetOf<String>()
        when (ext) {
            "kt" -> {
                KT_CLASS.matcher(content).results().forEach { symbols.add(it.group(1)) }
                KT_OBJECT.matcher(content).results().forEach { symbols.add(it.group(1)) }
                KT_INTERFACE.matcher(content).results().forEach { symbols.add(it.group(1)) }
                KT_FUN.matcher(content).results().forEach { symbols.add(it.group(1)) }
            }
            "rs" -> {
                RS_FN.matcher(content).results().forEach { symbols.add(it.group(1)) }
                RS_STRUCT.matcher(content).results().forEach { symbols.add(it.group(1)) }
                RS_ENUM.matcher(content).results().forEach { symbols.add(it.group(1)) }
                RS_TRAIT.matcher(content).results().forEach { symbols.add(it.group(1)) }
            }
        }
        return symbols
    }
    
    private fun extractReferences(content: String, ext: String): Set<String> {
        val refs = mutableSetOf<String>()
        // Simple heuristic: extract identifiers (word chars)
        Regex("\\b([A-Za-z_][A-Za-z0-9_]*)\\b").findAll(content).forEach { m ->
            val id = m.groupValues[1]
            // Filter out keywords
            if (!isKeyword(id, ext)) {
                refs.add(id)
            }
        }
        return refs
    }
    
    private fun isKeyword(id: String, ext: String): Boolean {
        val ktKeywords = setOf(
            "package", "import", "class", "object", "interface", "fun", "val", "var", "if", "else",
            "when", "for", "while", "do", "return", "break", "continue", "try", "catch", "finally",
            "throw", "as", "is", "in", "out", "by", "constructor", "init", "this", "super", "typeof",
            "typealias", "enum", "annotation", "data", "sealed", "open", "abstract", "final",
            "override", "private", "protected", "public", "internal", "const", "lateinit", "vararg",
            "noinline", "crossinline", "suspend", "tailrec", "operator", "infix", "inline", "external",
            "true", "false", "null", "Unit", "Nothing", "Any", "String", "Int", "Long", "Float", "Double",
            "Boolean", "List", "Set", "Map", "Array"
        )
        val rsKeywords = setOf(
            "as", "break", "const", "continue", "crate", "else", "enum", "extern", "false", "fn",
            "for", "if", "impl", "in", "let", "loop", "match", "mod", "move", "mut", "pub", "ref",
            "return", "self", "Self", "static", "struct", "super", "trait", "true", "type", "unsafe",
            "use", "where", "while", "async", "await", "dyn", "abstract", "become", "box", "do",
            "final", "macro", "override", "priv", "typeof", "unsized", "virtual", "yield", "try"
        )
        return when (ext) {
            "kt" -> ktKeywords.contains(id)
            "rs" -> rsKeywords.contains(id)
            else -> false
        }
    }
}