package com.suarez.coder.context

import java.io.File
import java.security.MessageDigest
import kotlin.math.min

/**
 * Understand-Anything-style Lightweight Codebase Knowledge Graph:
 * maintains `file:<path>` and `symbol:<path>:<name>` nodes plus `DEFINES`, `IMPORTS`, and `REFERENCES` edges.
 *
 * Incremental refresh is keyed by `gitHash` so unchanged files skip disk reads and re-parsing completely.
 * Exposes fast top-K neighborhood retrieval and compact context rendering for NPU/VPS job start selection.
 */
class RepoKnowledgeGraph {
    enum class NodeKind {
        FILE,
        SYMBOL,
    }

    enum class EdgeKind {
        DEFINES,
        IMPORTS,
        REFERENCES,
    }

    data class GraphNode(
        val id: String,
        val kind: NodeKind,
        val path: String,
        val name: String,
        val symbolKind: String = "",
        val line: Int = 1,
    )

    data class GraphEdge(
        val fromId: String,
        val toId: String,
        val kind: EdgeKind,
        val line: Int = 0,
    )

    data class FileInput(
        val path: String,
        val gitHash: String,
        val contentProvider: () -> String,
    )

    data class RefreshStats(
        val totalFiles: Int,
        val indexedFiles: Int,
        val skippedUnchangedFiles: Int,
        val removedFiles: Int,
        val nodeCount: Int,
        val edgeCount: Int,
    )

    data class NeighborhoodHit(
        val path: String,
        val score: Double,
        val matchedSymbols: List<String>,
        val connectedFiles: List<String>,
        val reasons: List<String>,
    )

    private data class ParsedFile(
        val path: String,
        val gitHash: String,
        val pkg: String,
        val imports: List<String>,
        val symbols: List<RepoDependencyGraph.Symbol>,
        val callIdentifiers: Set<String>,
        val wordIdentifiers: Set<String>,
    )

    private val lock = Any()
    private val parsedByPath = LinkedHashMap<String, ParsedFile>()
    private val nodesById = LinkedHashMap<String, GraphNode>()
    private val outgoingEdges = LinkedHashMap<String, MutableList<GraphEdge>>()
    private val incomingEdges = LinkedHashMap<String, MutableList<GraphEdge>>()
    private var totalEdgeCount = 0

    fun hasIndex(): Boolean = synchronized(lock) { parsedByPath.isNotEmpty() }

    fun fileHash(path: String): String? = synchronized(lock) { parsedByPath[normalizePath(path)]?.gitHash }

    fun node(id: String): GraphNode? = synchronized(lock) { nodesById[id] }

    fun nodes(): Collection<GraphNode> = synchronized(lock) { nodesById.values.toList() }

    fun edgesFrom(nodeId: String): List<GraphEdge> = synchronized(lock) { outgoingEdges[nodeId].orEmpty().toList() }

    fun edgesTo(nodeId: String): List<GraphEdge> = synchronized(lock) { incomingEdges[nodeId].orEmpty().toList() }

    /**
     * Incrementally refreshes the knowledge graph from [files].
     * Files whose [FileInput.gitHash] matches the cached entry skip [FileInput.contentProvider] completely.
     */
    fun refresh(files: List<FileInput>): RefreshStats =
        synchronized(lock) {
            val normalizedInputs = LinkedHashMap<String, FileInput>(files.size)
            for (input in files) {
                val clean = normalizePath(input.path)
                if (clean.isNotBlank()) normalizedInputs[clean] = input
            }

            val currentKeys = parsedByPath.keys.toSet()
            val toRemove = currentKeys - normalizedInputs.keys
            for (stale in toRemove) {
                parsedByPath.remove(stale)
            }

            var indexed = 0
            var skipped = 0
            for ((path, input) in normalizedInputs) {
                val existing = parsedByPath[path]
                if (existing != null && existing.gitHash == input.gitHash) {
                    skipped++
                    continue
                }
                val text = input.contentProvider()
                parsedByPath[path] = parseFile(path, input.gitHash, text)
                indexed++
            }

            if (indexed > 0 || toRemove.isNotEmpty() || (nodesById.isEmpty() && parsedByPath.isNotEmpty())) {
                rebuildGraphLocked()
            }

            RefreshStats(
                totalFiles = parsedByPath.size,
                indexedFiles = indexed,
                skippedUnchangedFiles = skipped,
                removedFiles = toRemove.size,
                nodeCount = nodesById.size,
                edgeCount = totalEdgeCount,
            )
        }

    /** Convenience indexer for a local repository worktree, using [gitHashes] when available. */
    fun indexWorktree(
        root: File,
        gitHashes: Map<String, String> = emptyMap(),
        maxFiles: Int = DEFAULT_MAX_WORKTREE_FILES,
    ): RefreshStats {
        if (!root.isDirectory) return RefreshStats(0, 0, 0, 0, 0, 0)
        val rootCanonical = root.canonicalFile
        val normHashes = gitHashes.entries.associate { normalizePath(it.key) to it.value }
        val inputs = ArrayList<FileInput>()

        rootCanonical
            .walkTopDown()
            .onEnter { dir -> dir == rootCanonical || dir.name !in SKIPPED_DIRS }
            .filter { f ->
                f.isFile &&
                    f.length() <= MAX_INDEXABLE_FILE_BYTES &&
                    f.extension.lowercase() in SUPPORTED_EXTENSIONS
            }.sortedBy { it.path }
            .take(maxFiles.coerceIn(1, 5_000))
            .forEach { file ->
                val rel =
                    file.canonicalFile.path
                        .removePrefix(rootCanonical.path + File.separator)
                        .replace('\\', '/')
                val knownHash = normHashes[rel]
                val bytes by lazy { runCatching { file.readBytes() }.getOrNull() ?: ByteArray(0) }
                val gitHash = knownHash ?: gitBlobSha1Hex(bytes)
                inputs +=
                    FileInput(
                        path = rel,
                        gitHash = gitHash,
                        contentProvider = { bytes.toString(Charsets.UTF_8) },
                    )
            }
        return refresh(inputs)
    }

    /**
     * Queries the top-[topK] relevant files and connected neighborhood within [hops] graph hops.
     * Results are deterministically ordered by descending score, then lexicographical path.
     */
    fun queryNeighborhood(
        query: String,
        seedPaths: Collection<String> = emptyList(),
        topK: Int = DEFAULT_TOP_K,
        hops: Int = DEFAULT_HOPS,
    ): List<NeighborhoodHit> =
        synchronized(lock) {
            if (parsedByPath.isEmpty()) return emptyList()
            val k = topK.coerceIn(1, 32)
            val maxHops = hops.coerceIn(0, 2)
            val queryTerms = tokenizeQuery(query)
            val normalizedSeeds = seedPaths.map { normalizePath(it) }.filter { it.isNotBlank() }.toSet()

            val baseScores = HashMap<String, Double>()
            val reasonsByPath = HashMap<String, LinkedHashSet<String>>()
            val matchedSymbolsByPath = HashMap<String, LinkedHashSet<String>>()

            fun addReason(
                path: String,
                reason: String,
            ) {
                reasonsByPath.getOrPut(path) { LinkedHashSet() } += reason
            }

            fun addSymbolMatch(
                path: String,
                sym: String,
            ) {
                matchedSymbolsByPath.getOrPut(path) { LinkedHashSet() } += sym
            }

            for ((path, parsed) in parsedByPath) {
                var score = 0.0
                if (path in normalizedSeeds) {
                    score += 6.0
                    addReason(path, "seed")
                }
                val lowerPath = path.lowercase()
                val fileStem = lowerPath.substringAfterLast('/').substringBeforeLast('.')
                for (term in queryTerms) {
                    when {
                        fileStem == term -> {
                            score += 5.0
                            addReason(path, "file:$term")
                        }

                        lowerPath.contains(term) -> {
                            score += 2.2
                            addReason(path, "path:$term")
                        }
                    }
                }
                for (sym in parsed.symbols) {
                    val symLower = sym.name.lowercase()
                    for (term in queryTerms) {
                        when {
                            symLower == term -> {
                                score += 4.5
                                addSymbolMatch(path, sym.name)
                                addReason(path, "symbol:${sym.name}")
                            }

                            symLower.contains(term) -> {
                                score += 2.0
                                addSymbolMatch(path, sym.name)
                                addReason(path, "symbol:${sym.name}")
                            }
                        }
                    }
                }
                if (score > 0.0) {
                    baseScores[path] = score
                }
            }

            if (baseScores.isEmpty()) return emptyList()

            val totalScores = HashMap<String, Double>(baseScores)
            val connectedByPath = HashMap<String, LinkedHashSet<String>>()
            var frontier: Map<String, Double> = baseScores

            for (hop in 1..maxHops) {
                val nextFrontier = HashMap<String, Double>()
                for ((srcPath, srcScore) in frontier) {
                    if (srcScore <= 0.0) continue
                    val fileNodeId = fileNodeId(srcPath)
                    val neighborIds = LinkedHashSet<String>()
                    outgoingEdges[fileNodeId]
                        .orEmpty()
                        .filter { it.kind == EdgeKind.IMPORTS || it.kind == EdgeKind.REFERENCES }
                        .forEach { edge -> neighborIds += edge.toId }
                    incomingEdges[fileNodeId]
                        .orEmpty()
                        .filter { it.kind == EdgeKind.IMPORTS || it.kind == EdgeKind.REFERENCES }
                        .forEach { edge -> neighborIds += edge.fromId }
                    // Also propagate through symbols defined in srcPath referenced by other files.
                    for (sym in parsedByPath[srcPath]?.symbols.orEmpty()) {
                        val symId = symbolNodeId(srcPath, sym.name)
                        incomingEdges[symId]
                            .orEmpty()
                            .filter { it.kind == EdgeKind.REFERENCES }
                            .forEach { edge -> neighborIds += edge.fromId }
                    }
                    for (targetNodeId in neighborIds) {
                        val targetPath = nodesById[targetNodeId]?.path ?: continue
                        if (targetPath == srcPath) continue
                        val propagated = srcScore * HOP_DECAY
                        if (propagated < 0.25) continue
                        totalScores[targetPath] = (totalScores[targetPath] ?: 0.0) + propagated
                        nextFrontier[targetPath] = maxOf(nextFrontier[targetPath] ?: 0.0, propagated)
                        connectedByPath.getOrPut(targetPath) { LinkedHashSet() } += srcPath
                        connectedByPath.getOrPut(srcPath) { LinkedHashSet() } += targetPath
                        addReason(targetPath, "neighbor:$srcPath")
                    }
                }
                frontier = nextFrontier
                if (frontier.isEmpty()) break
            }

            return totalScores.entries
                .sortedWith(compareByDescending<Map.Entry<String, Double>> { it.value }.thenBy { it.key })
                .take(k)
                .map { (path, score) ->
                    val definedFallback =
                        parsedByPath[path]
                            ?.symbols
                            ?.take(4)
                            ?.map { it.name }
                            .orEmpty()
                    val syms =
                        matchedSymbolsByPath[path]
                            ?.toList()
                            ?.take(5)
                            ?.ifEmpty { definedFallback }
                            ?: definedFallback
                    NeighborhoodHit(
                        path = path,
                        score = score,
                        matchedSymbols = syms,
                        connectedFiles = connectedByPath[path].orEmpty().sorted().take(4),
                        reasons = reasonsByPath[path].orEmpty().take(4),
                    )
                }
        }

    /** Formats a compact, deterministic context block for NPU/VPS prompts. */
    fun renderCompactNeighborhood(
        hits: List<NeighborhoodHit>,
        maxChars: Int = DEFAULT_RENDER_MAX_CHARS,
    ): String {
        if (hits.isEmpty()) return ""
        return buildString {
            appendLine("[REPO CODE GRAPH — İlgili Sembol & Çağrı Komşuluğu]")
            for (hit in hits) {
                append("- ").append(hit.path)
                if (hit.matchedSymbols.isNotEmpty()) {
                    append(" · symbols=[").append(hit.matchedSymbols.joinToString(", ")).append(']')
                }
                if (hit.connectedFiles.isNotEmpty()) {
                    append(" · links=[").append(hit.connectedFiles.joinToString(", ") { it.substringAfterLast('/') }).append(']')
                }
                appendLine()
                if (length >= maxChars) break
            }
        }.trimEnd().take(maxChars)
    }

    private fun parseFile(
        path: String,
        gitHash: String,
        text: String,
    ): ParsedFile {
        val pkg = SymbolParse.packageOf(text)
        val ext = path.substringAfterLast('.', "").lowercase()
        val imports = extractImports(text, ext)
        val symbols =
            if (ext in setOf("ts", "tsx", "js", "jsx")) {
                parseTsJsSymbols(text)
            } else {
                SymbolParse.symbols(path, text)
            }
        val calls = LinkedHashSet<String>()
        val words = LinkedHashSet<String>()
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("//") || trimmed.startsWith("#") || trimmed.startsWith("/*") ||
                trimmed.startsWith("*")
            ) {
                continue
            }
            if (trimmed.startsWith("import ") || trimmed.startsWith("package ") || trimmed.startsWith("from ")) {
                continue
            }
            for (m in CALL_IDENT_REGEX.findAll(line)) {
                val ident = m.groupValues[1]
                if (ident.length >= 3 && ident !in KEYWORDS) calls += ident
            }
            for (m in WORD_IDENT_REGEX.findAll(line)) {
                val ident = m.value
                if (ident.length >= 3 && ident !in KEYWORDS) words += ident
            }
        }
        return ParsedFile(
            path = path,
            gitHash = gitHash,
            pkg = pkg,
            imports = imports,
            symbols = symbols,
            callIdentifiers = calls,
            wordIdentifiers = words,
        )
    }

    private fun extractImports(
        text: String,
        ext: String,
    ): List<String> {
        val imports = LinkedHashSet<String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            when {
                ext in setOf("kt", "kts", "java") && line.startsWith("import ") -> {
                    val target =
                        line
                            .removePrefix("import ")
                            .substringBefore(" as ")
                            .substringBefore("//")
                            .trim()
                            .trimEnd(';')
                            .trim()
                    if (target.isNotBlank()) imports += target
                }

                ext == "py" && (line.startsWith("import ") || line.startsWith("from ")) -> {
                    val m = PY_IMPORT_REGEX.find(line)
                    if (m != null) {
                        val mod = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                        if (mod.isNotBlank()) imports += mod
                    }
                }

                ext in setOf("ts", "tsx", "js", "jsx") && line.contains("from ") -> {
                    val m = TS_IMPORT_FROM_REGEX.find(line)
                    if (m != null) imports += m.groupValues[1].trim()
                }

                ext == "gd" && (line.startsWith("extends ") || line.contains("preload(") || line.contains("load(")) -> {
                    val m = GD_PRELOAD_REGEX.find(line)
                    if (m != null) {
                        val target = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                        if (target.isNotBlank()) imports += target
                    }
                }
            }
        }
        return imports.toList()
    }

    private fun parseTsJsSymbols(text: String): List<RepoDependencyGraph.Symbol> {
        val out = ArrayList<RepoDependencyGraph.Symbol>()
        text.lines().forEachIndexed { idx, raw ->
            val t = raw.trim()
            if (t.startsWith("//") || t.startsWith("/*") || t.startsWith("*")) return@forEachIndexed
            val m = TS_DECL_REGEX.find(t)
            if (m != null) {
                out +=
                    RepoDependencyGraph.Symbol(
                        name = m.groupValues[2],
                        kind = m.groupValues[1],
                        line = idx + 1,
                        requiredParams = 0,
                    )
            }
        }
        return out
    }

    private fun rebuildGraphLocked() {
        nodesById.clear()
        outgoingEdges.clear()
        incomingEdges.clear()
        totalEdgeCount = 0

        fun addNode(node: GraphNode) {
            nodesById[node.id] = node
        }

        fun addEdge(edge: GraphEdge) {
            val outList = outgoingEdges.getOrPut(edge.fromId) { ArrayList() }
            if (outList.any { it.toId == edge.toId && it.kind == edge.kind }) return
            outList += edge
            incomingEdges.getOrPut(edge.toId) { ArrayList() } += edge
            totalEdgeCount++
        }

        // Inverted symbol index: symbol name -> defining (path, symbol).
        val bySymbolName = HashMap<String, MutableList<Pair<String, RepoDependencyGraph.Symbol>>>()
        val byFqn = HashMap<String, String>()
        val byStem = HashMap<String, MutableList<String>>()

        for ((path, parsed) in parsedByPath) {
            val fileId = fileNodeId(path)
            val fileName = path.substringAfterLast('/')
            addNode(GraphNode(id = fileId, kind = NodeKind.FILE, path = path, name = fileName))

            val stem = path.substringBeforeLast('.')
            byStem.getOrPut(stem) { ArrayList() } += path
            byStem.getOrPut(fileName.substringBeforeLast('.')) { ArrayList() } += path

            for (sym in parsed.symbols) {
                val symId = symbolNodeId(path, sym.name)
                addNode(GraphNode(id = symId, kind = NodeKind.SYMBOL, path = path, name = sym.name, symbolKind = sym.kind, line = sym.line))
                addEdge(GraphEdge(fromId = fileId, toId = symId, kind = EdgeKind.DEFINES, line = sym.line))
                bySymbolName.getOrPut(sym.name) { ArrayList() } += path to sym
                if (parsed.pkg.isNotBlank()) {
                    byFqn["${parsed.pkg}.${sym.name}"] = path
                }
            }
        }

        for ((path, parsed) in parsedByPath) {
            val fromFileId = fileNodeId(path)
            val importedFiles = LinkedHashSet<String>()
            val importedPackages = LinkedHashSet<String>()

            for (imp in parsed.imports) {
                val exactTarget = byFqn[imp]
                if (exactTarget != null && exactTarget != path) {
                    importedFiles += exactTarget
                    addEdge(GraphEdge(fromId = fromFileId, toId = fileNodeId(exactTarget), kind = EdgeKind.IMPORTS))
                    continue
                }
                if (imp.endsWith(".*")) {
                    importedPackages += imp.removeSuffix(".*")
                }
                val dotStem = imp.replace('.', '/').trimStart('/', '.')
                val normalizedImp = imp.removePrefix("res://").removePrefix("./").removePrefix("../")
                val candidateStem = normalizedImp.substringBeforeLast('.')
                val tailName = imp.substringAfterLast('.').substringAfterLast('/')
                val resolvedTargets = (byStem[dotStem] ?: byStem[candidateStem] ?: byStem[tailName]).orEmpty()
                for (targetPath in resolvedTargets) {
                    if (targetPath != path) {
                        importedFiles += targetPath
                        addEdge(GraphEdge(fromId = fromFileId, toId = fileNodeId(targetPath), kind = EdgeKind.IMPORTS))
                    }
                }
            }

            // Reference edges for function calls and non-trivial type/symbol identifiers.
            val combinedIdents = parsed.callIdentifiers + parsed.wordIdentifiers
            for (ident in combinedIdents) {
                val defs = bySymbolName[ident] ?: continue
                for ((targetPath, sym) in defs) {
                    if (targetPath == path) continue
                    val targetParsed = parsedByPath[targetPath] ?: continue
                    val samePkg = parsed.pkg.isNotBlank() && parsed.pkg == targetParsed.pkg
                    val viaImport = targetPath in importedFiles || targetParsed.pkg in importedPackages
                    val uniqueGlobal = defs.size == 1 && (sym.name.firstOrNull()?.isUpperCase() == true || sym.kind in FUN_KINDS)
                    val isCall = ident in parsed.callIdentifiers
                    val match =
                        when {
                            sym.kind in FUN_KINDS -> isCall && (samePkg || viaImport || uniqueGlobal)
                            else -> samePkg || viaImport || uniqueGlobal
                        }
                    if (match) {
                        addEdge(GraphEdge(fromId = fromFileId, toId = symbolNodeId(targetPath, sym.name), kind = EdgeKind.REFERENCES))
                        addEdge(GraphEdge(fromId = fromFileId, toId = fileNodeId(targetPath), kind = EdgeKind.REFERENCES))
                    }
                }
            }
        }
    }

    private fun tokenizeQuery(query: String): List<String> {
        if (query.isBlank()) return emptyList()
        val rawTokens =
            QUERY_SPLIT_REGEX
                .split(query.trim())
                .flatMap { token ->
                    if (token.isBlank()) emptyList() else CAMEL_SPLIT_REGEX.split(token) + token
                }.map { it.trim().lowercase() }
                .filter { it.length >= 2 && it !in STOP_WORDS }
        return rawTokens.distinct()
    }

    private fun normalizePath(path: String): String = path.trim().replace('\\', '/').removePrefix("./")

    companion object {
        const val DEFAULT_TOP_K = 8
        const val DEFAULT_HOPS = 1
        const val DEFAULT_MAX_WORKTREE_FILES = 1_500
        const val DEFAULT_RENDER_MAX_CHARS = 1_800
        const val MAX_INDEXABLE_FILE_BYTES = 512L * 1024L
        private const val HOP_DECAY = 0.45

        private val SUPPORTED_EXTENSIONS = setOf("kt", "kts", "java", "py", "gd", "ts", "tsx", "js", "jsx")
        private val SKIPPED_DIRS = setOf(".git", "build", ".gradle", "node_modules", ".local", ".idea", ".kotlin")
        private val FUN_KINDS = setOf("fun", "def", "func", "method", "function")
        private val KEYWORDS =
            setOf(
                "if",
                "for",
                "while",
                "when",
                "switch",
                "catch",
                "return",
                "throw",
                "true",
                "false",
                "null",
                "this",
                "super",
                "class",
                "interface",
                "object",
                "fun",
                "val",
                "var",
                "import",
                "package",
                "private",
                "public",
                "internal",
                "protected",
                "override",
                "data",
                "else",
                "print",
                "println",
                "string",
                "int",
                "long",
                "boolean",
                "unit",
                "void",
                "list",
                "map",
            )
        private val STOP_WORDS =
            setOf(
                "the",
                "and",
                "for",
                "with",
                "that",
                "this",
                "from",
                "into",
                "fix",
                "bug",
                "ve",
                "ile",
                "icin",
                "olan",
                "bir",
                "bu",
                "veya",
            )

        private val CALL_IDENT_REGEX = Regex("""\b([A-Za-z_][A-Za-z0-9_]{2,})\s*\(""")
        private val WORD_IDENT_REGEX = Regex("""\b[A-Z][A-Za-z0-9_]{2,}\b""")
        private val QUERY_SPLIT_REGEX = Regex("""[^A-Za-z0-9_]+""")
        private val CAMEL_SPLIT_REGEX = Regex("""(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])|_""")
        private val PY_IMPORT_REGEX = Regex("""^(?:from\s+([A-Za-z0-9_.]+)\s+import|import\s+([A-Za-z0-9_.]+))""")
        private val TS_IMPORT_FROM_REGEX = Regex("""from\s+['"]([^'"]+)['"]""")
        private val GD_PRELOAD_REGEX = Regex("""(?:extends\s+(\S+)|(?:pre)?load\(["']([^"']+)["']\))""")
        private val TS_DECL_REGEX =
            Regex("""^(?:export\s+)?(?:default\s+)?(?:async\s+)?(class|interface|function|const)\s+([A-Za-z_$][A-Za-z0-9_$]*)""")

        fun fileNodeId(path: String): String = "file:${path.trim().replace('\\', '/').removePrefix("./")}"

        fun symbolNodeId(
            path: String,
            symbolName: String,
        ): String = "symbol:${path.trim().replace('\\', '/').removePrefix("./")}:$symbolName"

        /** Computes the standard git blob SHA-1 hash for a UTF-8 byte array (`blob <size>\0<bytes>`). */
        fun gitBlobSha1Hex(bytes: ByteArray): String {
            val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.US_ASCII)
            val md = MessageDigest.getInstance("SHA-1")
            md.update(header)
            md.update(bytes)
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
