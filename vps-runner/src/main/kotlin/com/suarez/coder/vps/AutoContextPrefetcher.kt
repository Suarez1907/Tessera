package com.suarez.coder.vps

import java.io.File

/**
 * P15A: Prompt'ta anılan dosyaları ve sembolleri repo kökünden otomatik bulup
 * sınırlı, satır numaralı kod parçacıkları halinde `<auto_prefetched_context>` bloğu
 * olarak döndüren, tamamen self-contained (sıfır bağımlılık) ön-getirici.
 *
 * Tasarım ilkeleri:
 * - Sadece `java.io.File`, `kotlin.io`, `kotlin.text` kullanır; başka runner sınıflarına
 *   bağımlılık yoktur (paralel merge güvenliği).
 * - Path traversal (`..`, mutlak yol) reddedilir; `.git/`, `build/`, `target/`,
 *   `node_modules/`, ikili dosyalar ve hassas dosyalar (`.env`, `*.pem`, `*.keystore`)
 *   atlanır.
 * - Çıktı `maxFiles`, `maxLinesPerFile` ve `maxTotalChars` ile kesin sınırlıdır.
 */
data class PrefetchConfig(
    val maxFiles: Int = 5,
    val maxTotalChars: Int = 6000,
    val maxLinesPerFile: Int = 80,
)

enum class PrefetchReason { EXPLICIT_PATH, SYMBOL_MATCH }

data class PrefetchedFile(
    val relativePath: String,
    val language: String,
    val reason: PrefetchReason,
    val snippet: String,
    val totalLines: Int,
    val includedLines: Int,
    val truncated: Boolean,
)

data class PrefetchResult(
    val files: List<PrefetchedFile>,
    val renderedBlock: String,
    val totalChars: Int,
)

object AutoContextPrefetcher {
    private val SOURCE_EXTENSIONS =
        setOf(
            "kt",
            "kts",
            "java",
            "ts",
            "tsx",
            "js",
            "jsx",
            "rs",
            "py",
            "go",
            "rb",
            "c",
            "h",
            "cpp",
            "hpp",
            "cs",
        )

    private val SENSITIVE_NAMES = setOf(".env", ".env.local", ".env.production")
    private val SENSITIVE_EXTENSIONS = setOf("pem", "keystore", "jks", "p12", "pfx", "key")

    private val SKIPPED_DIRECTORIES = setOf(".git", "build", "target", "node_modules", ".gradle", "dist", "out")

    private val PATH_REGEX =
        Regex(
            """(?:^|[\s`"'(\[<])((?:[A-Za-z0-9_.\-]+/)*[A-Za-z0-9_.\-]+\.[A-Za-z0-9]{1,8})(?=$|[\s`"')\]>,;:])""",
        )

    private val SYMBOL_REGEX = Regex("""\b([A-Z][A-Za-z0-9]{2,})\b""")

    private val SYMBOL_STOP_WORDS =
        setOf(
            "TODO",
            "FIXME",
            "NOTE",
            "OK",
            "PR",
            "CI",
            "CD",
            "API",
            "JSON",
            "HTTP",
            "HTTPS",
            "URL",
            "URI",
            "IDE",
            "JVM",
            "SDK",
            "NPU",
            "GPU",
            "CPU",
            "LLM",
            "VPS",
            "P15A",
            "P1",
            "P2",
            "P3",
            "P4",
            "P5",
            "P6",
            "P7",
            "P8",
            "P9",
            "P10",
            "P11",
            "P12",
            "P13",
            "P14",
            "P15",
            "P16",
            "P17",
            "P18",
            "P19",
            "P20",
            "L1",
            "L2",
            "L3",
            "A",
            "I",
            "The",
            "This",
            "That",
            "Given",
            "When",
            "Then",
            "Implement",
            "Create",
            "Update",
            "Remove",
            "Fix",
            "Add",
            "Use",
            "Make",
            "Ensure",
            "Verify",
            "Test",
            "Plan",
            "Task",
            "Kotlin",
            "Java",
            "Rust",
            "TypeScript",
            "JavaScript",
            "Python",
            "Gradle",
            "Android",
            "GitHub",
            "Main",
            "README",
            "LICENSE",
            "Docker",
            "Yaml",
            "Html",
            "Css",
            "Sql",
            "Xml",
            "Csv",
            "Md",
            "Refactor",
            "Harden",
            "Tune",
            "Inspect",
            "Resolve",
            "Locate",
            "Search",
            "Replace",
            "Delete",
            "Debug",
            "Review",
            "Check",
            "Analyze",
            "Optimize",
            "Refactoring",
            "Investigate",
            "Support",
            "Handle",
            "Cover",
            "Extend",
            "Split",
            "Merge",
            "Rebase",
            "Deploy",
            "Release",
            "Document",
        )

    /**
     * Prompt'ta anılan dosya ve sembolleri çözümler, sınırlı bir `<auto_prefetched_context>`
     * bloğu üretir. Hiçbir eşleşme yoksa boş `files` ve başlıksız blok döner.
     */
    fun prefetch(
        repoRoot: File,
        prompt: String,
        config: PrefetchConfig = PrefetchConfig(),
    ): PrefetchResult {
        val root = repoRoot.absoluteFile.canonicalFile
        if (!root.isDirectory) {
            return PrefetchResult(emptyList(), "", 0)
        }

        val explicitPaths = extractExplicitPaths(prompt)
        val symbols = extractSymbols(prompt)

        val ordered = LinkedHashMap<String, PrefetchReason>()
        for (rel in explicitPaths) {
            val resolved = resolveExplicit(root, rel) ?: continue
            ordered[resolved] = PrefetchReason.EXPLICIT_PATH
        }
        val coveredNames = ordered.keys.map { File(it).name }.toSet()
        for (symbol in symbols) {
            if (symbol in coveredNames) continue
            val resolved = resolveSymbol(root, symbol) ?: continue
            if (ordered.size >= config.maxFiles) break
            ordered.putIfAbsent(resolved, PrefetchReason.SYMBOL_MATCH)
        }

        val files = ArrayList<PrefetchedFile>()
        var budget = config.maxTotalChars
        for ((absPath, reason) in ordered) {
            if (files.size >= config.maxFiles) break
            if (budget <= 0) break
            val file = File(absPath)
            if (!isReadableSource(file)) continue
            val lines =
                try {
                    file.readLines()
                } catch (_: Exception) {
                    continue
                }
            val included = lines.take(config.maxLinesPerFile)
            val truncated = lines.size > included.size
            val snippet = renderSnippet(included)
            val rel = relativize(absPath, root)
            val entryChars = snippet.length + rel.length + 64
            if (files.isNotEmpty() && entryChars > budget) break
            val rendered = renderEntry(rel, reason, included.size, lines.size, truncated, snippet)
            if (files.isNotEmpty() && rendered.length > budget) break
            files +=
                PrefetchedFile(
                    relativePath = rel,
                    language = languageOf(file.name),
                    reason = reason,
                    snippet = snippet,
                    totalLines = lines.size,
                    includedLines = included.size,
                    truncated = truncated,
                )
            budget -= rendered.length
        }

        val renderedBlock = renderBlock(files)
        // Kesin üst sınır: blok, maxTotalChars'i aşamaz; aşarsa sondaki dosya girdileri
        // bütçeye sığana kadar atılır ve blok yeniden render edilir.
        val bounded =
            if (renderedBlock.length <= config.maxTotalChars) {
                renderedBlock
            } else {
                trimBlockToBudget(files, config.maxTotalChars)
            }
        return PrefetchResult(files = files, renderedBlock = bounded, totalChars = bounded.length)
    }

    private fun trimBlockToBudget(
        files: List<PrefetchedFile>,
        maxTotalChars: Int,
    ): String {
        var kept = files
        while (kept.isNotEmpty()) {
            val block = renderBlock(kept)
            if (block.length <= maxTotalChars) return block
            kept = kept.dropLast(1)
        }
        return ""
    }

    // ---------------------------------------------------------------- extraction

    internal fun extractExplicitPaths(prompt: String): List<String> {
        val out = LinkedHashSet<String>()
        for (match in PATH_REGEX.findAll(prompt)) {
            val raw = match.groupValues[1].trimEnd('.', ';', ',')
            if (raw.isBlank()) continue
            val ext = raw.substringAfterLast('.', "")
            if (ext.lowercase() !in SOURCE_EXTENSIONS) continue
            out += normalizeRelative(raw)
        }
        return out.toList()
    }

    internal fun extractSymbols(prompt: String): List<String> {
        val out = LinkedHashSet<String>()
        for (match in SYMBOL_REGEX.findAll(prompt)) {
            val symbol = match.groupValues[1]
            if (symbol in SYMBOL_STOP_WORDS) continue
            if (!isPascalCase(symbol)) continue
            out += symbol
        }
        return out.toList()
    }

    private fun isPascalCase(symbol: String): Boolean {
        if (symbol.length < 3) return false
        if (!symbol.first().isUpperCase()) return false
        // En az bir küçük harf ve bir küçük-büyük geçişi (ör. "FooBar", "ToolLatencySummary").
        if (symbol.none { it.isLowerCase() }) return false
        return true
    }

    private fun normalizeRelative(raw: String): String {
        var value = raw.replace('\\', '/')
        while (value.startsWith("./")) value = value.removePrefix("./")
        while (value.startsWith("/")) value = value.removePrefix("/")
        return value
    }

    // ---------------------------------------------------------------- resolution

    private fun resolveExplicit(
        root: File,
        relativePath: String,
    ): String? {
        val normalized = normalizeRelative(relativePath)
        if (normalized.isBlank()) return null
        val candidate = File(root, normalized)
        if (!isInsideRoot(root, candidate)) return null
        if (!isAllowedPath(root, candidate)) return null
        if (!candidate.isFile) return null
        if (!isReadableSource(candidate)) return null
        return candidate.absoluteFile.canonicalFile.path
    }

    private fun resolveSymbol(
        root: File,
        symbol: String,
    ): String? {
        val candidates = ArrayList<File>()
        collectSourceFiles(root, candidates)
        // Önce tam ad eşleşmesi (`<Symbol>.kt` vb.), sonra dosya gövdesinde tanım taraması.
        for (file in candidates) {
            val base = file.name.substringBeforeLast('.')
            if (base == symbol) return file.absoluteFile.canonicalFile.path
        }
        for (file in candidates) {
            if (containsDefinition(file, symbol)) return file.absoluteFile.canonicalFile.path
        }
        return null
    }

    private fun collectSourceFiles(
        root: File,
        out: MutableList<File>,
    ) {
        val stack = ArrayDeque<File>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val dir = stack.removeLast()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    if (child.name in SKIPPED_DIRECTORIES) continue
                    stack.addLast(child)
                } else if (child.isFile && isReadableSource(child)) {
                    out += child
                }
            }
        }
    }

    private fun containsDefinition(
        file: File,
        symbol: String,
    ): Boolean =
        try {
            val pattern =
                Regex("""\b(class|interface|object|enum class|struct|trait|type|enum|function|fun|def|impl)\b[^{\n(]*\b$symbol\b""")
            file.inputStream().bufferedReader().useLines { lines ->
                lines.any { pattern.containsMatchIn(it) }
            }
        } catch (_: Exception) {
            false
        }

    // ---------------------------------------------------------------- guards

    private fun isInsideRoot(
        root: File,
        candidate: File,
    ): Boolean {
        val normalized = candidate.absoluteFile.normalize().path
        val rootPath = root.path
        return normalized == rootPath || normalized.startsWith(rootPath + File.separator)
    }

    private fun isAllowedPath(
        root: File,
        candidate: File,
    ): Boolean {
        var current = candidate.absoluteFile.normalize()
        val rootPath = root.path
        while (true) {
            val parent = current.parentFile ?: return false
            if (current.name in SKIPPED_DIRECTORIES) return false
            if (current.path == rootPath) return true
            current = parent
        }
    }

    private fun isSensitive(file: File): Boolean {
        val name = file.name
        if (name in SENSITIVE_NAMES) return true
        if (name.startsWith(".env")) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in SENSITIVE_EXTENSIONS) return true
        return false
    }

    private fun isReadableSource(file: File): Boolean {
        if (isSensitive(file)) return false
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext !in SOURCE_EXTENSIONS) return false
        if (!file.isFile || !file.canRead()) return false
        if (file.length() > MAX_FILE_BYTES) return false
        return !looksBinary(file)
    }

    private const val MAX_FILE_BYTES = 512 * 1024

    private fun looksBinary(file: File): Boolean {
        return try {
            val sample = ByteArray(1024)
            val stream = file.inputStream()
            val read = stream.use { it.read(sample) }
            if (read <= 0) return false
            for (i in 0 until read) {
                val b = sample[i].toInt() and 0xFF
                if (b == 0) return true
            }
            false
        } catch (_: Exception) {
            true
        }
    }

    // ---------------------------------------------------------------- rendering

    private fun relativize(
        absPath: String,
        root: File,
    ): String {
        val prefix = root.path + File.separator
        return if (absPath.startsWith(prefix)) absPath.removePrefix(prefix).replace('\\', '/') else absPath.replace('\\', '/')
    }

    private fun languageOf(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return if (ext in SOURCE_EXTENSIONS) ext else "other"
    }

    private fun renderSnippet(lines: List<String>): String {
        val width =
            lines.size
                .toString()
                .length
                .coerceAtLeast(2)
        val sb = StringBuilder()
        lines.forEachIndexed { index, line ->
            val number = (index + 1).toString().padStart(width, ' ')
            sb
                .append(number)
                .append("| ")
                .append(line)
                .append('\n')
        }
        return sb.toString()
    }

    private fun renderEntry(
        relativePath: String,
        reason: PrefetchReason,
        includedLines: Int,
        totalLines: Int,
        truncated: Boolean,
        snippet: String,
    ): String {
        val sb = StringBuilder()
        val suffix = if (truncated) " (truncated, $totalLines lines total)" else ""
        sb
            .append("### ")
            .append(relativePath)
            .append(" [")
            .append(reason.name.lowercase())
            .append(", ")
            .append(includedLines)
            .append("/")
            .append(totalLines)
            .append(" lines")
            .append(suffix)
            .append("]\n")
        sb.append(snippet)
        sb.append('\n')
        return sb.toString()
    }

    private fun renderBlock(files: List<PrefetchedFile>): String {
        if (files.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("<auto_prefetched_context>\n")
        for (file in files) {
            sb.append(renderEntry(file.relativePath, file.reason, file.includedLines, file.totalLines, file.truncated, file.snippet))
        }
        sb.append("</auto_prefetched_context>")
        return sb.toString()
    }
}
