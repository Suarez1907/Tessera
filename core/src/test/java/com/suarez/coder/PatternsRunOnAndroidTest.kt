package com.suarez.coder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Android compiles patterns with ICU, which refuses a closing brace that closes nothing, while Java takes it for the plain
 * character. Such a pattern passes every test on a computer and stops the app on the phone, as `\$\{[^}]+}` did on the
 * Toolbox page. So the sources of the app are read here for braces that are neither escaped nor part of a count.
 */
class PatternsRunOnAndroidTest {
    @Test
    fun aBraceThatClosesNothingIsFound() {
        assertTrue(hasLooseBrace("""<[^>]+>|\$\{[^}]+}"""))
        assertTrue(hasLooseBrace("""\{\s*}"""))
        assertTrue(hasLooseBrace("}"))
        for (fine in listOf("""\{[^}]+\}""", "a{2}b{1,}c{3,40}", """\p{L}+\P{Lu}\x{1F600}""", "[{}]", """[\]}]""", """\Q{}\E""", "[^]}]")) {
            assertTrue(fine, !hasLooseBrace(fine))
        }
    }

    @Test
    fun noPatternOfTheAppHasOne() {
        val sources = listOf(File("src/main/java"), File("../app/src/main/java")).onEach { assertTrue("${it.absolutePath} is not there", it.isDirectory) }
        var read = 0
        val refused =
            sources.flatMap { root ->
                root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
                    val text = file.readText()
                    patternsIn(text)
                        .onEach { read++ }
                        .filter { hasLooseBrace(it.second) }
                        .map { (at, pattern) -> "${file.name}:${text.take(at).count { it == '\n' } + 1} $pattern" }
                }
            }
        assertTrue("only $read patterns were found, so this test looks in the wrong place", read > 500)
        assertEquals("escape the closing brace, Android refuses these patterns", emptyList<String>(), refused)
    }

    /** Where each pattern that is written out in [source] stands, and its text. A value that is put into it counts as a letter. */
    private fun patternsIn(source: String): List<Pair<Int, String>> =
        (CALL.findAll(source).map { it.range.first to it.groupValues[1] } + TO_REGEX.findAll(source).map { it.range.first to it.groupValues[1] })
            .map { (at, texts) -> at to TEXT.findAll(texts).joinToString("") { plain(it.value) } }
            .toList()

    private fun plain(literal: String): String {
        val isRaw = literal.startsWith("\"\"\"")
        val inner = if (isRaw) literal.removeSurrounding("\"\"\"") else literal.removeSurrounding("\"")
        // The dollar sign itself first, so that what follows it is not taken for a value.
        val dollars = if (isRaw) inner.replace("\${'$'}", DOLLAR) else inner.replace("\\$", DOLLAR)
        val filled = VALUE.replace(dollars, "x")
        val read = if (isRaw) filled else ESCAPE.replace(filled) { it.groupValues[1] }
        return read.replace(DOLLAR, "$")
    }

    private fun hasLooseBrace(pattern: String): Boolean {
        var i = 0
        var classDepth = 0
        while (i < pattern.length) {
            val c = pattern[i]
            when {
                pattern.startsWith("\\Q", i) -> i = pattern.indexOf("\\E", i).let { if (it < 0) pattern.length else it + 2 }
                c == '\\' -> i = NAMED.matchAt(pattern, i)?.let { it.range.last + 1 } ?: (i + 2)
                c == '[' -> {
                    classDepth++
                    // A bracket right at the start of a class is one of its characters.
                    i += 1 + (OPENING_BRACKET.matchAt(pattern, i + 1)?.value?.length ?: 0)
                }
                c == ']' && classDepth > 0 -> {
                    classDepth--
                    i++
                }
                classDepth > 0 -> i++
                c == '{' -> i = COUNT.matchAt(pattern, i)?.let { it.range.last + 1 } ?: return true
                c == '}' -> return true
                else -> i++
            }
        }
        return false
    }

    private companion object {
        const val DOLLAR = "\u0000"
        const val LITERAL = "\"\"\"[\\s\\S]*?\"\"\"(?!\")|\"(?:\\\\.|[^\"\\\\\\n])*\""
        val TEXT = Regex(LITERAL)
        val CALL = Regex("(?:\\bRegex\\(|\\bPattern\\.compile\\()\\s*((?:$LITERAL)(?:\\s*\\+\\s*(?:$LITERAL))*)")
        val TO_REGEX = Regex("($LITERAL)\\s*\\.toRegex\\(")
        val VALUE = Regex("\\$\\{[^}]*\\}|\\$[A-Za-z_]\\w*")
        val ESCAPE = Regex("\\\\(.)")
        val NAMED = Regex("\\\\[pPxN]\\{[^}]*\\}")
        val OPENING_BRACKET = Regex("\\^?\\]?")
        val COUNT = Regex("\\{\\d+(?:,\\d*)?\\}")
    }
}
