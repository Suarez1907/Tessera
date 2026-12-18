package com.suarez.coder.vps.symbols

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Deterministic, token-budgeted, ranked symbol map of a worktree. It is rendered once per job and
 * appended to the immutable (KV-cache friendly) static prefix, so the planner starts with a view of
 * the key files and declarations instead of spending turns exploring.
 *
 * Ranking: a symbol scores by the number of OTHER files that mention its name (document frequency);
 * a file scores by the sum of its symbol scores. Ties break on path/name, so the same tree always
 * yields the same bytes. No timestamps, no map-iteration-order dependence, no I/O-order dependence.
 *
 * Bounds: [MAX_FILES] files, [MAX_FILE_BYTES] per file, [MAX_TOTAL_BYTES] read overall. Anything
 * unreadable or over a bound is skipped; [render] never throws and returns "" when nothing is found.
 */
object RankedRepoMap {
    const val DEFAULT_TOKEN_BUDGET = 1_500
    const val MIN_TOKEN_BUDGET = 200
    const val MAX_TOKEN_BUDGET = 4_000
    const val MAX_FILES = 4_000
    const val MAX_FILE_BYTES = 256 * 1024
    const val MAX_TOTAL_BYTES = 24L * 1024 * 1024
    const val MAX_SYMBOLS_PER_FILE = 8
    const val ENV_ENABLED = "TESSERA_REPO_MAP"
    const val ENV_TOKENS = "TESSERA_REPO_MAP_TOKENS"
    const val HEADER = "REPO_MAP (ranked by cross-file references; read these files first):"

    private val SKIP_DIRS =
        setOf(
            ".git",
            ".gradle",
            ".idea",
            "build",
            "target",
            "node_modules",
            "dist",
            "out",
            "vendor",
            "test",
            "tests",
            "androidTest",
            "__tests__",
            "__pycache__",
            ".venv",
            "venv",
        )
    private val EXTENSIONS = setOf("kt", "java", "rs", "ts", "tsx", "py")
    private val GENERIC = setOf("main", "test", "run", "apply", "invoke", "get", "set", "init", "toString", "equals", "hashCode")
    private val IDENT = Regex("[A-Za-z_][A-Za-z0-9_]{2,}")

    private val KT_TYPE =
        Regex(
            """^[ \t]*(?:(?:public|internal|private|protected|sealed|abstract|data|open|final|static|inner|value|annotation)\s+)*(enum\s+class|class|interface|object|enum)\s+([A-Za-z_]\w*)""",
            RegexOption.MULTILINE,
        )
    private val KT_FUN =
        Regex(
            """^[ \t]*(?:(?:public|internal|private|protected|inline|tailrec|operator|suspend|override|abstract|open|final|static)\s+)*fun\s+(?:<[^>]*>\s*)?(?:[\w.]+\.)?([A-Za-z_]\w*)""",
            RegexOption.MULTILINE,
        )
    private val RS_TYPE = Regex("""^[ \t]*(?:pub(?:\([^)]*\))?\s+)?(struct|enum|trait)\s+([A-Za-z_]\w*)""", RegexOption.MULTILINE)
    private val RS_FN = Regex("""^[ \t]*(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?fn\s+([A-Za-z_]\w*)""", RegexOption.MULTILINE)
    private val TS_TYPE =
        Regex("""^[ \t]*(?:export\s+)?(?:default\s+)?(?:abstract\s+)?(class|interface|enum|type)\s+([A-Za-z_]\w*)""", RegexOption.MULTILINE)
    private val TS_FN = Regex("""^[ \t]*(?:export\s+)?(?:default\s+)?(?:async\s+)?function\s*\*?\s*([A-Za-z_]\w*)""", RegexOption.MULTILINE)
    private val PY_TYPE = Regex("""^(class)\s+([A-Za-z_]\w*)""", RegexOption.MULTILINE)
    private val PY_FN = Regex("""^(?:async\s+)?def\s+([A-Za-z_]\w*)""", RegexOption.MULTILINE)

    data class Symbol(
        val kind: String,
        val name: String,
    )

    private class FileInfo(
        val path: String,
        val symbols: List<Symbol>,
        val idents: Set<String>,
    )

    /** Config: on by default; `0`/`false`/`off`/`no` disables. Token budget is clamped to a safe range. */
    fun isEnabled(env: (String) -> String?): Boolean =
        when (env(ENV_ENABLED)?.trim()?.lowercase()) {
            "0", "false", "off", "no", "disabled" -> false
            else -> true
        }

    fun tokenBudget(env: (String) -> String?): Int =
        (env(ENV_TOKENS)?.trim()?.toIntOrNull() ?: DEFAULT_TOKEN_BUDGET).coerceIn(MIN_TOKEN_BUDGET, MAX_TOKEN_BUDGET)

    /** Cheap, stable token estimate (~4 chars per token, rounded up). */
    fun estimateTokens(text: String): Int = (text.length + 3) / 4

    /** Static-prefix block ("\n"-led, "\n"-terminated) or "" when disabled/empty/failed. */
    fun prefixBlock(
        root: File,
        env: (String) -> String?,
    ): String {
        if (!isEnabled(env)) return ""
        val body = render(root, tokenBudget(env))
        return if (body.isBlank()) "" else "\n$body"
    }

    fun render(
        root: File,
        tokenBudget: Int = DEFAULT_TOKEN_BUDGET,
    ): String =
        try {
            renderUnsafe(root, tokenBudget.coerceIn(MIN_TOKEN_BUDGET, MAX_TOKEN_BUDGET))
        } catch (_: Exception) {
            ""
        }

    fun extract(
        relativePath: String,
        content: String,
    ): List<Symbol> {
        val out = ArrayList<Symbol>()

        fun add(
            regex: Regex,
            kindGroup: Int?,
            nameGroup: Int,
            fixedKind: String = "",
        ) {
            for (m in regex.findAll(content)) {
                val kind = if (kindGroup != null) m.groupValues[kindGroup].replace(Regex("\\s+"), " ") else fixedKind
                out.add(Symbol(kind, m.groupValues[nameGroup]))
            }
        }
        when (relativePath.substringAfterLast('.')) {
            "kt", "java" -> {
                add(KT_TYPE, 1, 2)
                add(KT_FUN, null, 1, "fun")
            }
            "rs" -> {
                add(RS_TYPE, 1, 2)
                add(RS_FN, null, 1, "fn")
            }
            "ts", "tsx" -> {
                add(TS_TYPE, 1, 2)
                add(TS_FN, null, 1, "function")
            }
            "py" -> {
                add(PY_TYPE, 1, 2)
                add(PY_FN, null, 1, "def")
            }
        }
        return out.distinct()
    }

    private fun renderUnsafe(
        root: File,
        tokenBudget: Int,
    ): String {
        val base = root.toPath().toAbsolutePath().normalize()
        if (!Files.isDirectory(base)) return ""
        val paths = collect(base)
        if (paths.isEmpty()) return ""

        val infos = ArrayList<FileInfo>()
        var total = 0L
        for ((rel, p) in paths) {
            val size = runCatching { Files.size(p) }.getOrDefault(Long.MAX_VALUE)
            if (size > MAX_FILE_BYTES || total + size > MAX_TOTAL_BYTES) continue
            val text =
                runCatching { String(Files.readAllBytes(p), StandardCharsets.UTF_8) }.getOrNull() ?: continue
            total += size
            val symbols = extract(rel, text)
            if (symbols.isEmpty() && text.isEmpty()) continue
            infos.add(FileInfo(rel, symbols, IDENT.findAll(text).map { it.value }.toHashSet()))
        }

        val df = HashMap<String, Int>()
        for (f in infos) for (id in f.idents) df.merge(id, 1, Int::plus)

        fun score(s: Symbol): Int = if (s.name in GENERIC) 0 else (df[s.name] ?: 1) - 1

        val ranked =
            infos
                .filter { it.symbols.isNotEmpty() }
                .map { f ->
                    val syms =
                        f.symbols
                            .sortedWith(compareByDescending<Symbol> { score(it) }.thenBy { it.name }.thenBy { it.kind })
                            .take(MAX_SYMBOLS_PER_FILE)
                    Triple(f, syms, syms.sumOf { score(it) })
                }.sortedWith(compareByDescending<Triple<FileInfo, List<Symbol>, Int>> { it.third }.thenBy { it.first.path })
        if (ranked.isEmpty()) return ""

        val sb = StringBuilder(HEADER).append('\n')
        var used = estimateTokens(sb.toString())
        var shown = 0
        for ((f, syms, _) in ranked) {
            val line = f.path + ": " + syms.joinToString(", ") { "${it.kind} ${it.name}" } + "\n"
            val cost = estimateTokens(line)
            if (used + cost > tokenBudget) break
            sb.append(line)
            used += cost
            shown++
        }
        if (shown == 0) return ""
        return sb.toString()
    }

    private fun collect(base: Path): List<Pair<String, Path>> {
        val found = ArrayList<Pair<String, Path>>()
        Files.walk(base).use { stream ->
            stream.forEach { p ->
                if (!Files.isRegularFile(p)) return@forEach
                val rel = base.relativize(p).toString().replace('\\', '/')
                val parts = rel.split('/')
                if (parts.dropLast(1).any { it in SKIP_DIRS || it.startsWith('.') }) return@forEach
                val name = parts.last()
                if (name.substringAfterLast('.', "") !in EXTENSIONS) return@forEach
                if (name.endsWith("Test.kt") ||
                    name.endsWith("Test.java") ||
                    name.endsWith(".test.ts") ||
                    name.endsWith(".spec.ts")
                ) {
                    return@forEach
                }
                found.add(rel to p)
            }
        }
        found.sortBy { it.first }
        return if (found.size > MAX_FILES) found.subList(0, MAX_FILES).toList() else found
    }
}
