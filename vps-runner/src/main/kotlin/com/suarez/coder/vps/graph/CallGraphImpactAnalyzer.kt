package com.suarez.coder.vps.graph

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

data class ImpactReport(
    val changedFiles: List<String>,
    val directCallers: List<String>,
    val transitiveDependents: List<String>,
    val impactedSymbols: List<String>,
    val riskScore: Int,
    val summaryMarkdown: String,
)

/**
 * A lightweight, deterministic source-level dependency graph for planner context.
 *
 * This is intentionally not a compiler: a reference is a whole-word use of a symbol declared in
 * another Kotlin or Rust source file. Imports and `use` declarations therefore need no special
 * parsing, while both direct calls and type references are covered.
 */
object CallGraphImpactAnalyzer {
    private val ignoredDirectories = setOf("build", "target", ".git", "node_modules", ".gradle")

    private val kotlinTypePattern =
        Regex(
            "^(?:(?:public|private|internal|protected|abstract|final|open|sealed|data|value|inline)\\s+)*" +
                "(?:enum\\s+class|annotation\\s+class|class|object|interface)\\s+" +
                "([A-Za-z_][A-Za-z0-9_]*)",
        )
    private val kotlinFunctionPattern =
        Regex(
            "^(?:(?:public|private|internal|protected|abstract|final|open|inline|infix|operator|" +
                "suspend|tailrec|external)\\s+)*fun\\s+(?:<[^>]+>\\s+)?" +
                "(?:[A-Za-z_][A-Za-z0-9_.]*\\.)?([A-Za-z_][A-Za-z0-9_]*)",
        )
    private val rustTypePattern =
        Regex(
            "^(?:pub(?:\\([^)]*\\))?\\s+)?(struct|enum|trait)\\s+" +
                "([A-Za-z_][A-Za-z0-9_]*)",
        )
    private val rustFunctionPattern =
        Regex(
            "^(?:pub(?:\\([^)]*\\))?\\s+)?(?:(?:const|async|unsafe|extern)\\s+)*" +
                "fn\\s+([A-Za-z_][A-Za-z0-9_]*)",
        )

    private data class SourceFile(
        val path: String,
        val content: String,
        val symbols: Set<String>,
    )

    fun analyzeImpact(
        repoRoot: File,
        changedFiles: List<String>,
        maxDepth: Int = 2,
    ): ImpactReport {
        val root = repoRoot.toPath().toAbsolutePath().normalize()
        val normalizedChanges = changedFiles.map { normalizeChangedPath(root, it) }.distinct().sorted()
        if (!Files.isDirectory(root)) {
            return report(normalizedChanges, emptySet(), emptyList(), emptyList())
        }

        val sources = scanSources(root)
        val changedSet = normalizedChanges.toSet()
        val changedSymbols = sources.filter { it.path in changedSet }.flatMap { it.symbols }.toSet()
        val declarationsBySymbol = mutableMapOf<String, MutableSet<String>>()
        sources.forEach { source ->
            source.symbols.forEach { symbol ->
                declarationsBySymbol.getOrPut(symbol) { mutableSetOf() }.add(source.path)
            }
        }

        // Edge key depends on edge value: caller/importer -> file declaring the used symbol.
        val dependents = mutableMapOf<String, MutableSet<String>>()
        sources.forEach { source ->
            val referencedFiles = mutableSetOf<String>()
            declarationsBySymbol.forEach { (symbol, declaringFiles) ->
                if (containsWholeWord(source.content, symbol)) {
                    declaringFiles.filterTo(referencedFiles) { it != source.path }
                }
            }
            referencedFiles.forEach { declaringFile ->
                dependents.getOrPut(declaringFile) { mutableSetOf() }.add(source.path)
            }
        }

        val direct = dependentsFor(changedSet, dependents) - changedSet
        val visited = changedSet.toMutableSet()
        var frontier = changedSet
        val transitive = mutableSetOf<String>()
        repeat(maxDepth.coerceAtLeast(0)) { depth ->
            if (frontier.isEmpty()) return@repeat
            val next = dependentsFor(frontier, dependents) - visited
            visited.addAll(next)
            if (depth > 0) transitive.addAll(next)
            frontier = next
        }
        transitive.removeAll(changedSet)
        transitive.removeAll(direct)

        return report(normalizedChanges, changedSymbols, direct.sorted(), transitive.sorted())
    }

    private fun scanSources(root: Path): List<SourceFile> {
        val paths = mutableListOf<Path>()
        Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it) }
                .filter { isSource(it) && !isIgnored(root, it) }
                .forEach { paths.add(it) }
        }
        return paths.sortedBy { relativePath(root, it) }.mapNotNull { path ->
            val content =
                try {
                    String(Files.readAllBytes(path), Charsets.UTF_8)
                } catch (_: Exception) {
                    return@mapNotNull null
                }
            val relative = relativePath(root, path)
            SourceFile(relative, content, extractSymbols(relative, content))
        }
    }

    private fun isSource(path: Path): Boolean {
        val name = path.fileName.toString()
        return name.endsWith(".kt") || name.endsWith(".rs")
    }

    private fun isIgnored(
        root: Path,
        path: Path,
    ): Boolean = root.relativize(path).any { it.toString() in ignoredDirectories }

    private fun relativePath(
        root: Path,
        path: Path,
    ): String = root.relativize(path).joinToString("/") { it.toString() }

    private fun normalizeChangedPath(
        root: Path,
        path: String,
    ): String {
        val candidate = Path.of(path)
        val absolute = if (candidate.isAbsolute) candidate.normalize() else root.resolve(path).normalize()
        return if (absolute.startsWith(root)) relativePath(root, absolute) else path.replace('\\', '/').removePrefix("./")
    }

    private fun extractSymbols(
        path: String,
        content: String,
    ): Set<String> {
        val symbols = mutableSetOf<String>()
        content.lineSequence().forEach { line ->
            // Top-level declarations start in column zero; indented members and local functions do not.
            if (line.startsWith(' ') || line.startsWith('\t')) return@forEach
            if (path.endsWith(".kt")) {
                kotlinTypePattern.find(line)?.groupValues?.get(1)?.let(symbols::add)
                kotlinFunctionPattern.find(line)?.groupValues?.get(1)?.let(symbols::add)
            } else {
                rustTypePattern.find(line)?.groupValues?.get(2)?.let(symbols::add)
                rustFunctionPattern.find(line)?.groupValues?.get(1)?.let(symbols::add)
            }
        }
        return symbols
    }

    private fun containsWholeWord(
        content: String,
        symbol: String,
    ): Boolean {
        val match = Regex("(?<![A-Za-z0-9_])${Regex.escape(symbol)}(?![A-Za-z0-9_])").find(content)
        return match != null
    }

    private fun dependentsFor(
        files: Set<String>,
        dependents: Map<String, Set<String>>,
    ): Set<String> = files.flatMapTo(mutableSetOf()) { dependents[it].orEmpty() }

    private fun report(
        changedFiles: List<String>,
        symbols: Set<String>,
        direct: List<String>,
        transitive: List<String>,
    ): ImpactReport {
        val impactedSymbols = symbols.sorted()
        val riskScore = (direct.size * 25 + transitive.size * 10).coerceIn(0, 100)
        val markdown =
            buildString {
                append("## Call-graph impact\n")
                append("- Risk: **").append(riskScore).append("/100**\n")
                append("- Changed: ").append(markdownList(changedFiles)).append('\n')
                append("- Impacted symbols: ").append(markdownList(impactedSymbols)).append('\n')
                append("- Direct callers (1 hop): ").append(markdownList(direct)).append('\n')
                append("- Transitive dependents (2+ hops): ").append(markdownList(transitive))
            }
        return ImpactReport(changedFiles, direct, transitive, impactedSymbols, riskScore, markdown)
    }

    private fun markdownList(values: List<String>): String =
        if (values.isEmpty()) "none" else values.joinToString(", ") { "`$it`" }
}
