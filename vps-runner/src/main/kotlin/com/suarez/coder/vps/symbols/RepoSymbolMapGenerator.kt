package com.suarez.coder.vps.symbols

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.regex.Pattern

class RepoSymbolMapGenerator(
    private val rootPath: String = ".",
    private val maxChars: Int = 200_000
) {
    private data class Symbol(
        val path: String,
        val type: String,
        val name: String
    )

    fun generate(): String {
        val root = Paths.get(rootPath).toAbsolutePath().normalize()
        val symbols = mutableListOf<Symbol>()
        Files.walk(root)
            .filter { Files.isRegularFile(it) }
            .filter { !isForbiddenPath(it, root) }
            .filter { isSourceFile(it) }
            .forEach { path ->
                symbols.addAll(extractSymbols(path, root))
            }
        return formatSymbols(symbols, maxChars)
    }

    private fun isForbiddenPath(path: Path, root: Path): Boolean {
        val relative = root.relativize(path).toString()
        val parts = relative.split(File.separatorChar, '/')
        for (part in parts) {
            when (part) {
                ".git", "build", "target", "node_modules" -> return true
            }
        }
        return false
    }

    private fun isSourceFile(path: Path): Boolean {
        val name = path.fileName.toString()
        return name.endsWith(".kt") ||
            name.endsWith(".java") ||
            name.endsWith(".rs") ||
            name.endsWith(".ts") ||
            name.endsWith(".py")
    }

    private fun extractSymbols(path: Path, root: Path): List<Symbol> {
        val relative = root.relativize(path).toString().replace('\\', '/')
        val content = try {
            String(Files.readAllBytes(path), StandardCharsets.UTF_8)
        } catch (e: Exception) {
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

    private fun extractKotlinJava(content: String, relative: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val patterns = listOf(
            Pattern.compile("^\\s*(?:public|internal|private|protected|sealed|abstract|data|open|final|static|const)?\\s*(class|interface|object|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE),
            Pattern.compile("^\\s*(?:public|internal|private|protected|inline|tailrec|operator|suspend|override|abstract|open|final|static|const|external)?\\s*fun\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        )
        for (pattern in patterns) {
            val matcher = pattern.matcher(content)
            while (matcher.find()) {
                val type = when {
                    pattern.pattern().contains("fun") -> "fun"
                    else -> matcher.group(1) ?: continue
                }
                val name = if (type == "fun") matcher.group(1) ?: continue else matcher.group(2) ?: continue
                symbols.add(Symbol(relative, type, name))
            }
        }
        return symbols
    }

    private fun extractRust(content: String, relative: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val structEnumPattern = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?(struct|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        val fnPattern = Pattern.compile("^\\s*(?:pub(?:\\([^)]*\\))?\\s+)?fn\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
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

    private fun extractTypeScript(content: String, relative: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val patterns = listOf(
            Pattern.compile("^\\s*(export\\s+)?(class|interface|enum)\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE),
            Pattern.compile("^\\s*(export\\s+)?function\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE),
            Pattern.compile("^\\s*(export\\s+)?const\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        )
        for (pattern in patterns) {
            val matcher = pattern.matcher(content)
            while (matcher.find()) {
                val type = when {
                    pattern.pattern().contains("function") -> "function"
                    pattern.pattern().contains("class") -> "class"
                    pattern.pattern().contains("interface") -> "interface"
                    pattern.pattern().contains("enum") -> "enum"
                    pattern.pattern().contains("const") -> "const"
                    else -> continue
                }
                val name = when (type) {
                    "function" -> matcher.group(2) ?: continue
                    "const" -> matcher.group(2) ?: continue
                    else -> matcher.group(3) ?: continue
                }
                symbols.add(Symbol(relative, type, name))
            }
        }
        return symbols
    }

    private fun extractPython(content: String, relative: String): List<Symbol> {
        val symbols = mutableListOf<Symbol>()
        val patterns = listOf(
            Pattern.compile("^\\s*class\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE),
            Pattern.compile("^\\s*def\\s+([A-Za-z_][A-Za-z0-9_]*)", Pattern.MULTILINE)
        )
        for (pattern in patterns) {
            val matcher = pattern.matcher(content)
            while (matcher.find()) {
                val type = if (pattern.pattern().contains("def")) "def" else "class"
                val name = matcher.group(1) ?: continue
                symbols.add(Symbol(relative, type, name))
            }
        }
        return symbols
    }

    private fun formatSymbols(symbols: List<Symbol>, maxCharsLimit: Int): String {
        val sb = StringBuilder()
        for (symbol in symbols) {
            val line = "${symbol.path}::${symbol.type} ${symbol.name}\n"
            if (sb.length + line.length > maxCharsLimit) {
                break
            }
            sb.append(line)
        }
        return sb.toString()
    }
}
