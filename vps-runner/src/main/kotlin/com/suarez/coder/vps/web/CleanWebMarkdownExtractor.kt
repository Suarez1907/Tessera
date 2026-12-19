package com.suarez.coder.vps.web

import com.suarez.coder.vps.tools.ProcessRunner
import com.suarez.coder.vps.tools.SystemProcessRunner
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Turns raw HTML into compact Markdown for LLM context.
 *
 * Off unless `TESSERA_CLEAN_WEB_MARKDOWN` is truthy (`1`, `true`, `yes`, `on`). Fail-open: [extract] never throws.
 *
 * Engines, in order:
 * 1. The `trafilatura` CLI with `--output-format markdown`, when it is on `PATH`. The page is written to a temp directory
 *    and passed with `--input-dir`. The [ProcessRunner] seam closes the child's stdin, so the page cannot go through stdin.
 * 2. A built-in deterministic stripper, when trafilatura cannot start, exits non-zero, times out, or prints nothing. Its
 *    engine name is [ENGINE_BUILTIN]. It removes `<script>`, `<style>`, `<nav>`, `<footer>`, `<aside>` and comments. It
 *    keeps headings, links, code blocks, lists and paragraphs. Entities cover `&amp; &lt; &gt; &quot; &apos; &nbsp;` and
 *    numeric references. Other named entities stay as written.
 *
 * The output is capped at `maxOutputChars` without splitting a surrogate pair.
 *
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param maxOutputChars upper bound on returned Markdown, in chars. Values below 1 are raised to 1.
 * @param timeoutMillis time limit for one CLI run.
 * @param executable CLI name or path. Looked up on `PATH` when it has no directory part.
 */
class CleanWebMarkdownExtractor(
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val executable: String = DEFAULT_EXECUTABLE,
) {
    private val maxOutputChars: Int = maxOutputChars.coerceIn(1, Int.MAX_VALUE - 1)

    /**
     * Outcome of one extraction.
     *
     * @property ok true when [markdown] holds non-blank content.
     * @property markdown Markdown text, at most `maxOutputChars` long. Empty on failure.
     * @property engine [ENGINE_TRAFILATURA] or [ENGINE_BUILTIN]. Null when no content was produced.
     * @property originalChars length of the input HTML, in chars.
     * @property extractedChars length of [markdown], in chars. Zero on failure.
     * @property savingsPct share of the input chars removed, in percent with one decimal. Negative when the Markdown is
     *   longer than the input. Zero on failure.
     * @property truncated true when the Markdown was cut to fit `maxOutputChars`.
     * @property fallbackReason why the built-in stripper ran, or why the call failed. Null on a plain trafilatura success.
     */
    data class Result(
        val ok: Boolean,
        val markdown: String,
        val engine: String?,
        val originalChars: Int,
        val extractedChars: Int,
        val savingsPct: Double,
        val truncated: Boolean,
        val fallbackReason: String? = null,
    )

    /** Converts [html] to Markdown. Never throws. */
    fun extract(html: String): Result =
        try {
            if (isEnabled()) extractEnabled(html) else failure(html.length, REASON_DISABLED)
        } catch (_: Throwable) {
            failure(html.length, REASON_INTERNAL_ERROR)
        }

    private fun isEnabled(): Boolean = envProvider(FLAG)?.trim()?.lowercase() in TRUTHY

    private fun extractEnabled(html: String): Result {
        if (html.isBlank()) return failure(html.length, REASON_EMPTY_INPUT)
        val attempt = runTrafilatura(html)
        val markdown = attempt.markdown
        return if (markdown != null) {
            finish(markdown, ENGINE_TRAFILATURA, html.length, fallbackReason = null)
        } else {
            finish(stripToMarkdown(html), ENGINE_BUILTIN, html.length, fallbackReason = attempt.reason)
        }
    }

    /** Runs trafilatura on [html]. The result holds Markdown on success, or the reason it could not produce any. */
    private fun runTrafilatura(html: String): Attempt {
        val dir =
            try {
                Files.createTempDirectory(TEMP_PREFIX).toFile()
            } catch (_: IOException) {
                return Attempt(null, REASON_TEMP_ERROR)
            }
        try {
            File(dir, INPUT_NAME).writeText(html, Charsets.UTF_8)
            val output =
                try {
                    processRunner.run(
                        listOf(executable, "--input-dir", dir.path, "--output-format", "markdown"),
                        timeoutMillis,
                        maxOutputChars + 1,
                    )
                } catch (_: Exception) {
                    return Attempt(null, REASON_TRAFILATURA_UNAVAILABLE)
                }
            return when {
                output.timedOut -> Attempt(null, REASON_TRAFILATURA_TIMEOUT)
                output.exitCode != 0 -> Attempt(null, "$REASON_TRAFILATURA_EXIT_PREFIX${output.exitCode}")
                output.stdout.isBlank() -> Attempt(null, REASON_TRAFILATURA_EMPTY)
                else -> Attempt(output.stdout.trim(), null)
            }
        } catch (_: IOException) {
            return Attempt(null, REASON_TEMP_ERROR)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Trims, caps and measures [raw]. Blank content becomes a failure. */
    private fun finish(raw: String, engine: String, originalChars: Int, fallbackReason: String?): Result {
        val (text, truncated) = clip(raw.trim())
        if (text.isBlank()) return failure(originalChars, REASON_EMPTY_CONTENT)
        return Result(
            ok = true,
            markdown = text,
            engine = engine,
            originalChars = originalChars,
            extractedChars = text.length,
            savingsPct = savingsPct(originalChars, text.length),
            truncated = truncated,
            fallbackReason = fallbackReason,
        )
    }

    /** Cuts [text] to `maxOutputChars`, dropping a trailing high surrogate so no emoji is split in two. */
    private fun clip(text: String): Pair<String, Boolean> {
        if (text.length <= maxOutputChars) return text to false
        var end = maxOutputChars
        if (Character.isHighSurrogate(text[end - 1])) end--
        return text.substring(0, end) to true
    }

    private fun savingsPct(originalChars: Int, extractedChars: Int): Double {
        if (originalChars <= 0) return 0.0
        val pct = (originalChars - extractedChars) * 100.0 / originalChars
        return Math.round(pct * 10) / 10.0
    }

    private fun failure(originalChars: Int, reason: String): Result =
        Result(
            ok = false,
            markdown = "",
            engine = null,
            originalChars = originalChars,
            extractedChars = 0,
            savingsPct = 0.0,
            truncated = false,
            fallbackReason = reason,
        )

    /** Outcome of one trafilatura run. [markdown] is null when the run failed, and [reason] says why. */
    private class Attempt(val markdown: String?, val reason: String?)

    /**
     * Built-in stripper. Regex based, so it runs without a parser dependency. Code blocks are set aside as placeholders
     * while the rest of the text is normalized, so their indentation survives.
     */
    private fun stripToMarkdown(html: String): String {
        val codeBlocks = mutableListOf<String>()
        var text = COMMENT.replace(html, "")
        text = RAW_TEXT_ELEMENT.replace(text, "")
        text = BOILERPLATE_ELEMENT.replace(text, "")
        text =
            PRE_BLOCK.replace(text) { match ->
                val block = preBlock(match.groupValues[1])
                if (block.isEmpty()) {
                    "\n\n"
                } else {
                    codeBlocks += block
                    "\n\n${placeholder(codeBlocks.size - 1)}\n\n"
                }
            }
        text = INLINE_CODE.replace(text) { match -> inlineCode(match.groupValues[1]) }
        text = LINK.replace(text) { match -> link(match.groupValues[1], match.groupValues[2]) }
        text = HEADING.replace(text) { match -> heading(match.groupValues[1].toInt(), match.groupValues[2]) }
        // Close tags first. Their trailing whitespace would otherwise eat the newline that an open tag adds.
        text = LIST_ITEM_CLOSE.replace(text, "")
        text = LIST_ITEM_OPEN.replace(text, "\n- ")
        text = BLOCK_ELEMENT.replace(text, "\n\n")
        text = HORIZONTAL_RULE.replace(text, "\n\n---\n\n")
        text = TABLE_CELL.replace(text, " ")
        text = LINE_BREAK.replace(text, "\n")
        text = ANY_TAG.replace(text, "")
        text = decodeEntities(text)
        text = normalizeWhitespace(text)
        codeBlocks.forEachIndexed { index, block -> text = text.replace(placeholder(index), block) }
        return text
    }

    /** Text of a `<pre>` body as a fenced code block. Empty when the body has no text. */
    private fun preBlock(inner: String): String {
        val withBreaks = LINE_BREAK.replace(inner, "\n")
        val code = decodeEntities(ANY_TAG.replace(withBreaks, "")).replace("\r\n", "\n").trim('\n')
        return if (code.isBlank()) "" else "```\n$code\n```"
    }

    private fun inlineCode(inner: String): String {
        val code = flatten(inner)
        if (code.isEmpty()) return ""
        return if (code.contains('`')) "`` $code ``" else "`$code`"
    }

    private fun link(attributes: String, inner: String): String {
        val text = flatten(inner)
        val href = HREF.find(attributes)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.trim().orEmpty()
        val usable = href.isNotEmpty() && !href.startsWith("javascript:", ignoreCase = true) && !href.startsWith("#")
        return when {
            text.isEmpty() -> ""
            !usable -> text
            else -> {
                val label = text.replace("[", "\\[").replace("]", "\\]")
                val target = href.replace(" ", "%20").replace("(", "%28").replace(")", "%29")
                "[$label]($target)"
            }
        }
    }

    private fun heading(level: Int, inner: String): String {
        val title = flatten(inner)
        return if (title.isEmpty()) "\n\n" else "\n\n${"#".repeat(level)} $title\n\n"
    }

    /** Strips tags from [inner] and collapses its whitespace to single spaces. Entities stay encoded until the end. */
    private fun flatten(inner: String): String {
        val withoutBreaks = LINE_BREAK.replace(inner, " ")
        return WHITESPACE_RUN.replace(ANY_TAG.replace(withoutBreaks, ""), " ").trim()
    }

    private fun decodeEntities(text: String): String =
        ENTITY.replace(text) { match ->
            val body = match.groupValues[1]
            val decoded: String? =
                when {
                    body.startsWith("#x", ignoreCase = true) -> codePointText(body.substring(2), 16)
                    body.startsWith("#") -> codePointText(body.substring(1), 10)
                    else -> NAMED_ENTITIES[body]
                }
            decoded ?: match.value
        }

    private fun codePointText(digits: String, radix: Int): String? {
        val codePoint = digits.toIntOrNull(radix) ?: return null
        return if (codePoint in 1..MAX_CODE_POINT && codePoint !in SURROGATES) {
            String(Character.toChars(codePoint))
        } else {
            null
        }
    }

    /** Collapses runs of spaces, trims every line, and keeps at most one blank line in a row. */
    private fun normalizeWhitespace(text: String): String {
        val lines =
            text.replace("\r\n", "\n").replace('\r', '\n').split('\n').map { WHITESPACE_RUN.replace(it, " ").trim() }
        return lines.joinToString("\n").replace(BLANK_LINE_RUN, "\n\n").trim()
    }

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_CLEAN_WEB_MARKDOWN"

        const val DEFAULT_MAX_OUTPUT_CHARS = 30_000
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        const val DEFAULT_EXECUTABLE = "trafilatura"

        const val ENGINE_TRAFILATURA = "trafilatura"
        const val ENGINE_BUILTIN = "builtin_fallback"

        const val REASON_DISABLED = "disabled"
        const val REASON_EMPTY_INPUT = "empty_input"
        const val REASON_EMPTY_CONTENT = "empty_content"
        const val REASON_TRAFILATURA_UNAVAILABLE = "trafilatura_unavailable"
        const val REASON_TRAFILATURA_TIMEOUT = "trafilatura_timeout"
        const val REASON_TRAFILATURA_EMPTY = "trafilatura_empty"
        const val REASON_TRAFILATURA_EXIT_PREFIX = "trafilatura_exit_"
        const val REASON_TEMP_ERROR = "temp_file_error"
        const val REASON_INTERNAL_ERROR = "internal_error"

        private const val TEMP_PREFIX = "clean-web-markdown-"
        private const val INPUT_NAME = "page.html"
        private const val MAX_CODE_POINT = 0x10FFFF

        private val TRUTHY = setOf("1", "true", "yes", "on")
        private val SURROGATES = 0xD800..0xDFFF
        private val NAMED_ENTITIES =
            mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ")

        private val COMMENT = Regex("<!--.*?(?:-->|\\z)", RegexOption.DOT_MATCHES_ALL)

        // An unclosed script or style runs to the end of the document, as it does in a browser.
        private val RAW_TEXT_ELEMENT =
            Regex("<(script|style)\\b[^>]*>.*?(?:</\\1\\s*>|\\z)", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val BOILERPLATE_ELEMENT =
            Regex("<(nav|footer|aside)\\b[^>]*>.*?</\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val PRE_BLOCK = Regex("<pre\\b[^>]*>(.*?)</pre\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val INLINE_CODE = Regex("<code\\b[^>]*>(.*?)</code\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val LINK = Regex("<a\\b([^>]*)>(.*?)</a\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val HREF = Regex("(?:^|\\s)href\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))", RegexOption.IGNORE_CASE)
        private val HEADING = Regex("<h([1-6])\\b[^>]*>(.*?)</h\\1\\s*>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        private val LIST_ITEM_OPEN = Regex("<li\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val LIST_ITEM_CLOSE = Regex("</li\\s*>\\s*", RegexOption.IGNORE_CASE)
        private val BLOCK_ELEMENT =
            Regex(
                "</?(?:p|div|section|article|main|header|blockquote|table|thead|tbody|tfoot|tr|ul|ol|figure|figcaption|dl|dt|dd|h[1-6])\\b[^>]*>",
                RegexOption.IGNORE_CASE,
            )
        private val HORIZONTAL_RULE = Regex("<hr\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val TABLE_CELL = Regex("</?t[dh]\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val LINE_BREAK = Regex("<br\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val ANY_TAG = Regex("</?[A-Za-z][^<>]*>|<![^<>]*>")
        private val ENTITY = Regex("&(#[xX][0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
        private val WHITESPACE_RUN = Regex("[ \\t\\u000B\\f\\u00A0]+")
        private val BLANK_LINE_RUN = Regex("\n{3,}")

        /** Stand-in for a code block while the rest of the text is normalized. Private-use chars never occur in HTML text. */
        private fun placeholder(index: Int): String = "\uE000$index\uE001"
    }
}
