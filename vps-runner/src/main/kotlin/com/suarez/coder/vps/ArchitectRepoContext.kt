package com.suarez.coder.vps

import com.suarez.coder.wheel.SemanticWheelBus

/**
 * Repository context for the architect after a failure: the worktree diff, source lines around each error
 * location, and the test files the task names. Pure: the caller passes the diff, the error text and a file reader.
 */
object ArchitectRepoContext {
    const val MAX_DIFF_CHARS = 12_000
    const val MAX_SOURCE_CHARS = 12_000
    const val SOURCE_LINES_BEFORE = 15
    const val SOURCE_LINES_AFTER = 14
    const val MAX_SOURCE_BLOCKS = 12
    const val MAX_TEST_PATHS = 8

    const val DIFF_HEADER = "[GIT DIFF (HEAD)]"
    const val TESTS_HEADER = "[HEDEF TEST DOSYALARI]"
    const val SOURCE_HEADER = "[HATA SATIRLARI ÇEVRESİ]"

    private val FILE_LINE_REGEX =
        Regex("""(?:file://)?([^\s'"()]+?\.(?:kt|kts|java|gradle|xml|py|ts|js|go|rs)):(\d+)""")

    /** Older kotlinc format: `Foo.kt: (12, 5): message`. */
    private val KOTLIN_PAREN_REGEX =
        Regex("""(?:file://)?([^\s'"()]+?\.(?:kt|kts|java)): \((\d+), \d+\)""")

    private val TEST_PATH_REGEX = Regex("""[\w./-]+\.(?:kt|java)""")

    /**
     * Builds the context block. [readFile] returns the lines of a file named in an error (as written there, absolute
     * or relative), or null when it cannot be read. Each section stays within its cap.
     */
    fun build(
        diff: String,
        errorText: String,
        readFile: (String) -> List<String>?,
        testPaths: List<String> = emptyList(),
    ): String {
        val parts = ArrayList<String>()
        val cleanDiff = diff.trim().take(MAX_DIFF_CHARS)
        if (cleanDiff.isNotBlank()) parts += "$DIFF_HEADER\n$cleanDiff"
        val tests = testPaths.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(MAX_TEST_PATHS)
        if (tests.isNotEmpty()) parts += "$TESTS_HEADER\n" + tests.joinToString("\n") { "- $it" }
        val source = sourceWindows(errorText, readFile)
        if (source.isNotBlank()) parts += "$SOURCE_HEADER\n$source"
        return parts.joinToString("\n\n")
    }

    /**
     * Test files named in a task: paths ending in `.kt`/`.java` that sit under a test source set or whose name
     * ends in `Test`, `Tests` or `Spec`.
     */
    fun testPathsFromPrompt(prompt: String): List<String> =
        TEST_PATH_REGEX.findAll(prompt)
            .map { it.value.trimStart('.', '/') }
            .filter { path ->
                val name = path.substringAfterLast('/')
                path.contains("src/test") || path.contains("src/androidTest") ||
                    name.endsWith("Test.kt") || name.endsWith("Tests.kt") || name.endsWith("Spec.kt") ||
                    name.endsWith("Test.java")
            }
            .distinct()
            .take(MAX_TEST_PATHS)
            .toList()

    /** File and line pairs named by the failure lines of [errorText], in order of appearance, without duplicates. */
    internal fun errorLocations(errorText: String): List<Pair<String, Int>> {
        val found = LinkedHashSet<Pair<String, Int>>()
        for (line in SemanticWheelBus.parsedErrorLines(errorText)) {
            FILE_LINE_REGEX.findAll(line).forEach { m ->
                val lineNo = m.groupValues[2].toIntOrNull()
                if (lineNo != null && lineNo >= 1) found += m.groupValues[1] to lineNo
            }
            KOTLIN_PAREN_REGEX.findAll(line).forEach { m ->
                val lineNo = m.groupValues[2].toIntOrNull()
                if (lineNo != null && lineNo >= 1) found += m.groupValues[1] to lineNo
            }
        }
        return found.toList()
    }

    /** Numbered windows of [SOURCE_LINES_BEFORE] + [SOURCE_LINES_AFTER] lines around each error location, capped. */
    internal fun sourceWindows(errorText: String, readFile: (String) -> List<String>?): String {
        val out = StringBuilder()
        val cache = HashMap<String, List<String>?>()
        var blocks = 0
        for ((file, line) in errorLocations(errorText)) {
            if (blocks >= MAX_SOURCE_BLOCKS) break
            if (!cache.containsKey(file)) cache[file] = readFile(file)
            val lines = cache[file] ?: continue
            if (line > lines.size) continue
            val from = (line - SOURCE_LINES_BEFORE).coerceAtLeast(1)
            val to = (line + SOURCE_LINES_AFTER).coerceAtMost(lines.size)
            val block = buildString {
                append("--- $file:$line (satır $from-$to)\n")
                for (n in from..to) {
                    val marker = if (n == line) ">" else " "
                    append(marker).append(n.toString().padStart(5)).append(" | ").append(lines[n - 1]).append('\n')
                }
            }
            val separator = if (out.isEmpty()) 0 else 1
            val remaining = MAX_SOURCE_CHARS - out.length - separator
            if (remaining <= 0) break
            if (separator == 1) out.append('\n')
            if (block.length > remaining) {
                out.append(block, 0, remaining)
                break
            }
            out.append(block)
            blocks++
        }
        return out.toString()
    }
}
