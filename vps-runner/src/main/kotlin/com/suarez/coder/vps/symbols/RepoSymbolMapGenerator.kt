package com.suarez.coder.vps.symbols

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.regex.Pattern

/**
 * Scans a repository for top-level declarations and produces a compact,
 * token-budgeted symbol map for Turn-1 worker context.
 */
class RepoSymbolMapGenerator(
    private val rootPath: String = ".",
    private val maxChars: Int = DEFAULT_MAX_CHARS,
) {
    companion object {
        const val DEFAULT_MAX_CHARS = 32_000

        fun generate(
            rootPath: String,
            maxChars: Int = DEFAULT_MAX_CHARS,
        ): String = RepoSymbolMapGenerator(rootPath, maxChars).generate()
    }

    private data class Symbol(
        val path: String,
        val type: String,
        val name: String,
    )

    fun generate(): String {
        val root = Paths.get(rootPath).toAbsolutePath().normalize()
        if (!Files.isDirectory(root)) return ""
        val files = mutableListOf<Path>()
        Files.walk(root).use { stream ->
            stream
                .filter { Files.isRegularFile(it) }
                .filter { !isForbiddenPath(it, root) }
                .filter { isSourceFile(it) }
                .forEach { files.add(it) }
        }
        files.sortBy { root.relativize(it).toString().replace('\\', '/') }
        val symbols = files.flatMap { extractSymbols(it, root) }
        return formatSymbols(symbols, maxChars)
    }

    private fun isForbiddenPath(
        path: Path,
        root: Path,
    ): Boolean {
        val relative = root.relativize(path).toString()
        val parts = relative.split(File.separatorChar, '/')
        return parts.any { it == ".git" || it == "build" || it == "target" || it == "node_modules" }
    }

    private fun isSourceFile(path: Path): Boolean {
        val name = path.fileName.toString()
        return name.endsWith(".kt") ||
            name.endsWith(".java") ||
            name.endsWith(".rs") ||
            name.endsWith(".ts") ||
            name.endsWith(".py")
    }

    private fun extractSymbols(
        path: Path,
        root: Path,
    ): List<Symbol> {
        val relative = root.relativize(path).toString().replace('\\', '/')
        val content =
            try {
                String(Files.readAllBytes(path), StandardCharsets.UTF_8)
            } catch (_: Exception) {
                return emptyList()
            }
        return when {
            relative.endsWith(".kt") || relative.endsWith(".java") -> extractKotlinJava(content, relative)
            relative.endsWith(".rs") -> extractRust(content, relative)
            relative.endsWith(".ts") -> extractTypeScript(content, relative)
            relative.endsWith(".py") -> extractPython(content, relative)
            else -> emptyList()
        }
    }

    private fun extractKotlinJava(
        content: String,
        relative: String,
    ): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val typePattern =
            Pattern.compile(
                "^\\s*(?:(?:public|internal|private|protected|sealed|abstract|data|open|final|static|inner)\\s+)*" +
                    "(?:enum\\s+class|class|interface|object|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        val funPattern =
            Pattern.compile(
                "^\\s*(?:(?:public|internal|private|protected|inline|tailrec|operator|suspend|override|abstract|open|final|static)\\s+)*" +
                    "fun\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        val typeMatcher = typePattern.matcher(content)
        while (typeMatcher.find()) {
            val full = typeMatcher.group(0) ?: continue
            val name = typeMatcher.group(1) ?: continue
            val type =
                when {
                    full.contains("enum") -> "enum"
                    full.contains("interface") -> "interface"
                    full.contains("object") -> "object"
                    else -> "class"
                }
            symbols.add(Symbol(relative, type, name))
        }
        val funMatcher = funPattern.matcher(content)
        while (funMatcher.find()) {
            val name = funMatcher.group(1) ?: continue
            symbols.add(Symbol(relative, "fun", name))
        }
        return symbols
    }

    private fun extractRust(
        content: String,
        relative: String,
    ): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val structEnumPattern =
            Pattern.compile(
                "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(struct|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        val fnPattern =
            Pattern.compile(
                "^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(?:async\\s+)?fn\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        var matcher = structEnumPattern.matcher(content)
        while (matcher.find()) {
            val type = matcher.group(1) ?: continue
            val name = matcher.group(2) ?: continue
            symbols.add(Symbol(relative, type, name))
        }
        matcher = fnPattern.matcher(content)
        while (matcher.find()) {
            val name = matcher.group(1) ?: continue
            symbols.add(Symbol(relative, "fn", name))
        }
        return symbols
    }

    private fun extractTypeScript(
        content: String,
        relative: String,
    ): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val typePattern =
            Pattern.compile(
                "^\\s*(?:export\\s+)?(class|interface|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        val fnPattern =
            Pattern.compile(
                "^\\s*(?:export\\s+)?(?:async\\s+)?function\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        val constPattern =
            Pattern.compile(
                "^\\s*(?:export\\s+)?const\\s+([A-Za-z_][A-Za-z0-9_]*)",
                Pattern.MULTILINE,
            )
        var matcher = typePattern.matcher(content)
        while (matcher.find()) {
            val type = matcher.group(1) ?: continue
            val name = matcher.group(2) ?: continue
            symbols.add(Symbol(relative, type, name))
        }
        matcher = fnPattern.matcher(content)
        while (matcher.find()) {
            val name = matcher.group(1) ?: continue
            symbols.add(Symbol(relative, "function", name))
        }
        matcher = constPattern.matcher(content)
        while (matcher.find()) {
            val name = matcher.group(1) ?: continue
            symbols.add(Symbol(relative, "const", name))
        }
        return symbols
    }

    private fun extractPython(
        content: String,
        relative: String,
    ): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val classPattern = Pattern.compile("^class\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        val defPattern = Pattern.compile("^def\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        var matcher = classPattern.matcher(content)
        while (matcher.find()) {
            val name = matcher.group(1) ?: continue
            symbols.add(Symbol(relative, "class", name))
        }
        matcher = defPattern.matcher(content)
        while (matcher.find()) {
            val name = matcher.group(1) ?: continue
            symbols.add(Symbol(relative, "def", name))
        }
        return symbols
    }

    private fun formatSymbols(
        symbols: List<Symbol>,
        maxCharsLimit: Int,
    ): String {
        val sb = StringBuilder()
        for (symbol in symbols) {
            val line = "${symbol.path}::${symbol.type} ${symbol.name}\n"
            if (sb.length + line.length > maxCharsLimit) break
            sb.append(line)
        }
        return sb.toString()
    }
}
