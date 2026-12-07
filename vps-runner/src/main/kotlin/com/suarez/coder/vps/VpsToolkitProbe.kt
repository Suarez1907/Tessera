package com.suarez.coder.vps

import java.io.File

/**
 * Host PATH probe, cached once per process so the KV-cache prefix stays byte-stable across turns.
 * The summary is four deterministic lines and is appended to the Wheel static prefix.
 */
object VpsToolkitProbe {
    val PROBE_ORDER: List<String> =
        listOf(
            "git",
            "gh",
            "rg",
            "fd",
            "sg",
            "jq",
            "yq",
            "ktlint",
            "actionlint",
            "yamllint",
            "gitleaks",
            "playwright",
            "tesseract",
            "ffmpeg",
            "duckdb",
            "hyperfine",
            "uv",
            "ruff",
            "pytest",
            "mypy",
            "node",
            "npm",
            "pnpm",
            "tsc",
            "tsx",
            "bun",
            "go",
            "shellcheck",
            "cloc",
            "ctags",
            "http",
            "sqlite3",
            "pdftotext",
            "convert",
        )

    private val lock = Any()

    @Volatile private var cachedTools: List<String>? = null

    @Volatile private var cachedSummary: String? = null

    /** Probes PATH once and returns the installed names in [PROBE_ORDER]. */
    fun installedTools(lookup: (String) -> Boolean = ::onPath): List<String> {
        if (lookup === ::onPath) {
            cachedTools?.let { return it }
            synchronized(lock) {
                cachedTools?.let { return it }
                val found = PROBE_ORDER.filter { name -> runCatching { lookup(name) }.getOrDefault(false) }
                cachedTools = found
                cachedSummary = render(found)
                return found
            }
        }
        return PROBE_ORDER.filter { name -> runCatching { lookup(name) }.getOrDefault(false) }
    }

    /** Four-line block. Same installed set always yields the same text. */
    fun summaryFor(installed: List<String>): String = render(installed)

    /** Process-wide cached summary. The first PATH probe wins for the life of the JVM. */
    fun cachedSummary(): String {
        installedTools()
        return cachedSummary ?: render(emptyList())
    }

    fun onPath(name: String): Boolean {
        val path = System.getenv("PATH").orEmpty()
        if (path.isBlank() || name.isBlank()) return false
        for (dir in path.split(File.pathSeparatorChar)) {
            if (dir.isBlank()) continue
            val candidate = File(dir, name)
            if (candidate.isFile && candidate.canExecute()) return true
        }
        return false
    }

    private fun render(installed: List<String>): String {
        val set = LinkedHashSet<String>()
        for (name in PROBE_ORDER) if (name in installed) set += name
        for (name in installed) if (name.isNotBlank()) set += name
        val listed = if (set.isEmpty()) "(none)" else set.sorted().joinToString(",")

        fun mark(vararg names: String): String = if (names.any { it in set }) " [installed]" else " [missing]"
        return buildString {
            append("INSTALLED_TOOLKIT_SUMMARY")
            append('\n')
            append("tools: ").append(listed)
            append('\n')
            append("lint/search: ktlint before full Gradle")
            append(mark("ktlint"))
            append("; sg (ast-grep) AST structural search/refactor")
            append(mark("sg"))
            append("; actionlint/yamllint GitHub Actions YAML check before push")
            append(mark("actionlint", "yamllint"))
            append('\n')
            append("verify: gitleaks detect --no-git or staged diff scan before PR")
            append(mark("gitleaks"))
            append("; playwright headless Chromium (PLAYWRIGHT_BROWSERS_PATH) UI/console/screenshot")
            append(mark("playwright"))
            append("; tesseract OCR on screenshots")
            append(mark("tesseract"))
            append("; bun/tsc/uv/ruff/pytest fast JS/TS/Python checks")
            append(mark("bun", "tsc", "uv", "ruff", "pytest"))
            append("; gh GitHub PR/CI inspection")
            append(mark("gh"))
        }
    }
}
