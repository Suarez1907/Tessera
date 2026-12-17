package com.suarez.coder.vps.graph

import java.io.File
import java.util.Locale
import java.util.regex.Pattern

data class ImpactReport(
    val changedFiles: List<String>,
    val directCallers: List<String>,
    val transitiveDependents: List<String>,
    val impactedSymbols: List<String>,
    val riskScore: Int,
    val summaryMarkdown: String,
)

object CallGraphImpactAnalyzer {
    private val ktDeclPattern = Pattern.compile(
        """^\s*(?:public|internal|protected|private|sealed|open|abstract|data|enum|annotation|inner|final|const|suspend|inline|external|operator|infix|tailrec|crossinline|noinline)?\s*(class|object|interface|fun|typealias|enum)\b""",
        Pattern.MULTILINE,
    )
    private val rsDeclPattern = Pattern.compile(
        """^\s*(?:pub(?:\([^)]*\))?\s+)?(fn|struct|enum|trait|type|const|static|mod)\b""",
        Pattern.MULTILINE,
    )

    private val skipDirs = setOf("build", "target", ".git", "node_modules", ".gradle")

    fun analyzeImpact(
        repoRoot: File,
        changedFiles: List<String>,
        maxDepth: Int = 2,
    ): ImpactReport {
        val repo = repoRoot.canonicalFile
        val changed = changedFiles.map { it.normalizePath() }.toSet()

        // Collect all source files
        val allFiles = mutableListOf<File>()
        repo.walkTopDown()
            .onEnter { f -> !skipDirs.contains(f.name) }
            .filter { it.isFile && (it.extension == "kt" || it.extension == "rs") }
            .forEach { allFiles.add(it) }

        // Build maps
        val fileToDecls = mutableMapOf<String, Set<String>>() // path -> symbols declared
        val symbolToFiles = mutableMapOf<String, MutableSet<String>>() // symbol -> files declaring it
        val fileToRefs = mutableMapOf<String, Set<String>>() // path -> symbols referenced

        for (f in allFiles) {
            val path = f.toRelativeString(repo).normalizePath()
            val content = f.readText()
            val ext = f.extension
            val decls = extractDeclarations(content, ext)
            fileToDecls[path] = decls
            for (sym in decls) {
                symbolToFiles.getOrPut(sym) { mutableSetOf() }.add(path)
            }
            fileToRefs[path] = extractReferences(content, ext)
        }

        // Find impacted symbols: symbols declared in changed files
        val impactedSymbolsSet = mutableSetOf<String>()
        for (cf in changed) {
            impactedSymbolsSet.addAll(fileToDecls[cf] ?: emptySet())
        }
        val impactedSymbols = impactedSymbolsSet.sorted()

        // directCallers = files (other than changed) that reference any impacted symbol
        val directCallersSet = mutableSetOf<String>()
        for ((path, refs) in fileToRefs) {
            if (changed.contains(path)) continue
            // check if refs intersect impacted symbols
            for (ref in refs) {
                if (impactedSymbolsSet.contains(ref)) {
                    directCallersSet.add(path)
                    break
                }
            }
        }
        val directCallers = directCallersSet.sorted()

        // transitive dependents up to maxDepth
        val transitiveSet = mutableSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = java.util.ArrayDeque<Pair<String, Int>>()
        for (dc in directCallersSet) {
            if (!visited.contains(dc)) {
                visited.add(dc)
                queue.addLast(dc to 1)
            }
        }
        while (queue.isNotEmpty()) {
            val (cur, depth) = queue.pollFirst()
            if (depth >= maxDepth) {
                transitiveSet.add(cur)
                continue
            }
            // find who calls cur? callers are files referencing symbols declared in cur
            val curDecls = fileToDecls[cur] ?: emptySet()
            for ((path, refs) in fileToRefs) {
                if (changed.contains(path)) continue
                if (path == cur) continue
                if (visited.contains(path) && transitiveSet.contains(path)) continue
                // check intersection
                var isCaller = false
                for (ref in refs) {
                    if (curDecls.contains(ref)) {
                        isCaller = true
                        break
                    }
                }
                if (isCaller) {
                    if (depth + 1 <= maxDepth) {
                        // add as dependent at depth+1
                        if (!visited.contains(path)) {
                            visited.add(path)
                            queue.addLast(path to depth + 1)
                        }
                    }
                    transitiveSet.add(path)
                }
            }
        }
        // also include directCallers in transitive? spec says transitiveDependents up to maxDepth-hop (excluding direct? usually includes; but keep as computed)
        val transitiveDependents = (transitiveSet - directCallersSet).sorted()

        // riskScore: deterministic 0..100 based on fan-out, impacted file count, depth
        val impactedFileCount = (directCallersSet.size + transitiveSet.size).coerceAtLeast(0)
        val fanOut = impactedFileCount.toDouble()
        val depthFactor = (maxDepth.coerceAtLeast(1)).toDouble()
        val changedCount = changed.size.toDouble()
        var score = (fanOut * 10.0 + changedCount * 2.0 + depthFactor * 5.0).toInt()
        if (score > 100) score = 100
        if (score < 0) score = 0

        // summaryMarkdown
        val summary = buildString {
            appendLine("## Call Graph Impact Analysis")
            appendLine()
            appendLine("- **Changed files:** ${changed.size}")
            appendLine("- **Direct callers (1-hop):** ${directCallersSet.size}")
            appendLine("- **Transitive dependents (≤${maxDepth}-hop):** ${transitiveSet.size}")
            appendLine("- **Impacted symbols:** ${impactedSymbols.size}")
            appendLine("- **Risk score:** $score/100")
            if (directCallersSet.isNotEmpty()) {
                appendLine()
                appendLine("### Direct callers")
                directCallersSet.sorted().take(10).forEach { appendLine("- $it") }
                if (directCallersSet.size > 10) appendLine("- ...")
            }
        }

        return ImpactReport(
            changedFiles = changed.sorted(),
            directCallers = directCallers.sorted(),
            transitiveDependents = transitiveDependents,
            impactedSymbols = impactedSymbols,
            riskScore = score,
            summaryMarkdown = summary,
        )
    }

    private fun String.normalizePath(): String = replace(File.separatorChar, '/')

    private fun extractDeclarations(content: String, ext: String): Set<String> {
        val decls = mutableSetOf<String>()
        when (ext) {
            "kt" -> {
                ktDeclPattern.matcher(content).results().forEach { m ->
                    val kind = m.group(1)
                    // try to extract name after kind
                    val after = content.substring(m.end())
                    val nameMatch = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)""").find(after)
                    if (nameMatch != null) {
                        decls.add(nameMatch.groupValues[1])
                    }
                }
            }
            "rs" -> {
                rsDeclPattern.matcher(content).results().forEach { m ->
                    val kind = m.group(1)
                    val after = content.substring(m.end())
                    val nameMatch = Regex("""^\s*([A-Za-z_][A-Za-z0-9_]*)""").find(after)
                    if (nameMatch != null) {
                        decls.add(nameMatch.groupValues[1])
                    }
                }
            }
        }
        return decls
    }

    private fun extractReferences(content: String, ext: String): Set<String> {
        val refs = mutableSetOf<String>()
        Regex("""\b([A-Za-z_][A-Za-z0-9_]*)\b""").findAll(content).forEach { m ->
            val id = m.groupValues[1]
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
            "Boolean", "List", "Set", "Map", "Array",
        )
        val rsKeywords = setOf(
            "as", "break", "const", "continue", "crate", "else", "enum", "extern", "false", "fn",
            "for", "if", "impl", "in", "let", "loop", "match", "mod", "move", "mut", "pub", "ref",
            "return", "self", "Self", "static", "struct", "super", "trait", "true", "type", "unsafe",
            "use", "where", "while", "async", "await", "dyn", "abstract", "become", "box", "do",
            "final", "macro", "override", "priv", "typeof", "unsized", "virtual", "yield", "try",
        )
        return when (ext) {
            "kt" -> ktKeywords.contains(id)
            "rs" -> rsKeywords.contains(id)
            else -> false
        }
    }
}
