package com.suarez.coder.vps.tools

import java.io.File
import java.io.IOException

/**
 * P29b: shrinks a long log or tool output before it goes into an LLM prompt.
 *
 * When the flag is on, the tool first tries an external prompt compressor CLI from the LLMLingua family (MIT). The CLI is
 * looked up on `PATH` under each name in [executables], in order. A name that cannot be started moves on to the next
 * name. A CLI that starts and then fails (non-zero exit, timeout, empty output) ends the external attempt.
 *
 * When no external CLI answers, the built-in deterministic compressor runs and the result reports
 * `engine = "builtin_fallback"`. It strips ANSI escape codes, cuts runs of more than [FRAMES_KEPT] JVM stack frames,
 * merges consecutive identical lines into one line with an `[xN]` count, and trims the middle of the text. The head and
 * the tail stay. Error lines from the middle stay while the budget allows. Lines longer than a third of the budget are
 * cut so a single long line still leaves some content.
 *
 * Off unless `TESSERA_PROMPT_COMPRESSOR_TOOL` is truthy (`1`, `true`, `yes`, `on`). When off, [compress] returns the input
 * unchanged with `ok = false`. Fail-open: [compress] never throws. Callers use [Result.compressedText] when [Result.ok] is
 * true and keep their original text otherwise.
 *
 * External CLI contract assumed by this tool: `<name> --target-chars <N> <inputFile>` writes the compressed text to stdout
 * and exits 0. The input goes to a temporary file that is deleted after the run. The LLMLingua project documents a Python
 * API, not a command-line interface, so an operator must install a wrapper with this contract on `PATH`.
 *
 * @param processRunner runs the CLI. Replaceable in tests.
 * @param envProvider reads the feature flag. Replaceable in tests.
 * @param executables CLI names to try, in order. Looked up on `PATH` when they have no directory part.
 * @param timeoutMillis time limit for one CLI run.
 */
class PromptCompressorTool(
    private val processRunner: ProcessRunner = SystemProcessRunner,
    private val envProvider: (String) -> String? = System::getenv,
    private val executables: List<String> = DEFAULT_EXECUTABLES,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) {
    /**
     * Outcome of one compression.
     *
     * @property ok true when [compressedText] is the compressed text to use. False when the tool is off or failed, and
     * [compressedText] then holds the original input.
     * @property compressedText compressed text, at most `targetChars` long when the engine ran.
     * @property originalChars length of the input, in chars.
     * @property compressedChars length of [compressedText], in chars.
     * @property savingsPct share of the input removed, in percent, rounded to one decimal. Zero for empty input.
     * @property engine [ENGINE_BUILTIN], the external CLI name that answered, or [ENGINE_NONE] when the tool did not run.
     * @property fallbackReason why the built-in engine ran instead of the CLI, or why [ok] is false. Null on a CLI success.
     */
    data class Result(
        val ok: Boolean,
        val compressedText: String,
        val originalChars: Int,
        val compressedChars: Int,
        val savingsPct: Double,
        val engine: String,
        val fallbackReason: String? = null,
    )

    /**
     * Compresses [text] to at most [targetChars] chars. Values below 1 are raised to 1. Never throws.
     */
    fun compress(text: String, targetChars: Int = DEFAULT_TARGET_CHARS): Result {
        val target = targetChars.coerceAtLeast(1)
        return try {
            if (isEnabled()) compressEnabled(text, target) else failure(text, REASON_DISABLED)
        } catch (_: Throwable) {
            failure(text, REASON_INTERNAL_ERROR)
        }
    }

    private fun isEnabled(): Boolean =
        try {
            envProvider(FLAG)?.trim()?.lowercase() in TRUTHY
        } catch (_: Throwable) {
            false
        }

    private fun compressEnabled(original: String, target: Int): Result =
        when (val attempt = runExternal(original, target)) {
            is Attempt.Done -> success(original, trimToTarget(attempt.text.split('\n'), target), attempt.engine, null)
            is Attempt.Missed -> success(original, builtinCompress(original, target), ENGINE_BUILTIN, attempt.reason)
        }

    /** Outcome of the external CLI attempt. */
    private sealed interface Attempt {
        data class Done(val engine: String, val text: String) : Attempt

        data class Missed(val reason: String) : Attempt
    }

    private fun runExternal(original: String, target: Int): Attempt {
        val input =
            try {
                File.createTempFile("prompt-compressor-", ".txt").apply { writeText(original, Charsets.UTF_8) }
            } catch (_: IOException) {
                return Attempt.Missed(REASON_IO_ERROR)
            }
        try {
            for (name in executables) {
                val output =
                    try {
                        processRunner.run(
                            listOf(name, "--target-chars", target.toString(), input.path),
                            timeoutMillis,
                            original.length + 1,
                        )
                    } catch (_: Exception) {
                        // The executable could not be started. Try the next name.
                        continue
                    }
                if (output.timedOut) return Attempt.Missed(REASON_CLI_TIMEOUT)
                if (output.exitCode != EXIT_SUCCESS) return Attempt.Missed("$REASON_CLI_EXIT_PREFIX${output.exitCode}")
                val text = output.stdout.trimEnd()
                return if (text.isEmpty()) Attempt.Missed(REASON_EMPTY_OUTPUT) else Attempt.Done(name, text)
            }
            return Attempt.Missed(REASON_CLI_UNAVAILABLE)
        } finally {
            input.delete()
        }
    }

    /** Deterministic compressor. Same input and target always give the same output. */
    private fun builtinCompress(text: String, target: Int): String {
        val plain = ANSI_ESCAPE.replace(text, "").replace("\r\n", "\n").replace('\r', '\n')
        val framed = collapseStackFrames(plain.split('\n'))
        return trimToTarget(collapseDuplicates(framed), target)
    }

    /** Cuts each run of more than [FRAMES_KEPT] consecutive stack frames down to the first [FRAMES_KEPT]. */
    private fun collapseStackFrames(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            if (!STACK_FRAME.matches(lines[i])) {
                out += lines[i]
                i++
                continue
            }
            var end = i
            while (end < lines.size && STACK_FRAME.matches(lines[end])) end++
            val runLength = end - i
            if (runLength <= FRAMES_KEPT) {
                out.addAll(lines.subList(i, end))
            } else {
                out.addAll(lines.subList(i, i + FRAMES_KEPT))
                out += "    ... [${runLength - FRAMES_KEPT} more stack frames]"
            }
            i = end
        }
        return out
    }

    /** Merges each run of identical consecutive non-blank lines into one line with an `[xN]` count. */
    private fun collapseDuplicates(lines: List<String>): List<String> {
        val out = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            var end = i + 1
            if (line.isNotBlank()) {
                while (end < lines.size && lines[end] == line) end++
            }
            val count = end - i
            out += if (count > 1) "$line [x$count]" else line
            i = end
        }
        return out
    }

    /**
     * Keeps the head and the tail, plus error lines from the middle, and drops the rest. The head and the tail each get
     * 40% of [target]. Each omitted span is replaced by an omission marker. The result is at most [target] chars.
     */
    private fun trimToTarget(lines: List<String>, target: Int): String {
        val whole = lines.joinToString("\n")
        if (whole.length <= target) return whole

        val lineCap = (target / 10 * 3).coerceAtLeast(1)
        val capped = lines.map { if (it.length > lineCap) cutLong(it, lineCap) else it }

        val budget = target / 10 * 4
        var headEnd = 0
        var headUsed = 0
        while (headEnd < capped.size && headUsed + cost(capped[headEnd]) <= budget) {
            headUsed += cost(capped[headEnd])
            headEnd++
        }
        var tailStart = capped.size
        var tailUsed = 0
        while (tailStart > headEnd && tailUsed + cost(capped[tailStart - 1]) <= budget) {
            tailUsed += cost(capped[tailStart - 1])
            tailStart--
        }

        val keep = BooleanArray(capped.size)
        for (i in 0 until headEnd) keep[i] = true
        for (i in tailStart until capped.size) keep[i] = true

        // Each kept middle line may open its own omission marker, so every one reserves marker space.
        var remaining = target - headUsed - tailUsed - MARKER_RESERVE_CHARS
        for (i in headEnd until tailStart) {
            if (!ERROR_LINE.containsMatchIn(capped[i])) continue
            val price = cost(capped[i]) + MARKER_RESERVE_CHARS
            if (price <= remaining) {
                keep[i] = true
                remaining -= price
            }
        }
        return render(capped, keep).take(target)
    }

    private fun render(lines: List<String>, keep: BooleanArray): String {
        val out = ArrayList<String>()
        var omitted = 0
        for (i in lines.indices) {
            if (!keep[i]) {
                omitted++
                continue
            }
            if (omitted > 0) {
                out += omissionMarker(omitted)
                omitted = 0
            }
            out += lines[i]
        }
        if (omitted > 0) out += omissionMarker(omitted)
        return out.joinToString("\n")
    }

    private fun omissionMarker(count: Int): String = "... [$count lines omitted] ..."

    /** Chars one line takes in the output, counting its newline. */
    private fun cost(line: String): Int = line.length + 1

    /** Cuts [line] to [cap] chars and appends a note with the number of chars removed. */
    private fun cutLong(line: String, cap: Int): String {
        var end = cap
        if (Character.isHighSurrogate(line[end - 1])) end--
        return line.substring(0, end) + " ... [${line.length - end} chars cut]"
    }

    private fun success(original: String, compressed: String, engine: String, reason: String?): Result =
        Result(
            ok = true,
            compressedText = compressed,
            originalChars = original.length,
            compressedChars = compressed.length,
            savingsPct = savingsPct(original.length, compressed.length),
            engine = engine,
            fallbackReason = reason,
        )

    private fun failure(original: String, reason: String): Result =
        Result(
            ok = false,
            compressedText = original,
            originalChars = original.length,
            compressedChars = original.length,
            savingsPct = 0.0,
            engine = ENGINE_NONE,
            fallbackReason = reason,
        )

    private fun savingsPct(original: Int, compressed: Int): Double =
        if (original == 0) 0.0 else Math.round((original - compressed) * 1000.0 / original) / 10.0

    companion object {
        /** Feature flag. Default off. */
        const val FLAG = "TESSERA_PROMPT_COMPRESSOR_TOOL"

        const val DEFAULT_TARGET_CHARS = 12_000
        const val DEFAULT_TIMEOUT_MILLIS = 60_000L
        val DEFAULT_EXECUTABLES: List<String> = listOf("prompt-compressor", "llmlingua")

        /** Engine name when the built-in compressor produced the text. */
        const val ENGINE_BUILTIN = "builtin_fallback"

        /** Engine name when the tool did not run, because the flag is off or an internal error happened. */
        const val ENGINE_NONE = "none"

        /** Stack frames kept at the start of each run of consecutive frames. */
        const val FRAMES_KEPT = 3

        private const val EXIT_SUCCESS = 0

        /** Chars reserved per omission marker. Covers `... [N lines omitted] ...` with up to 10 digits. */
        private const val MARKER_RESERVE_CHARS = 40

        private val TRUTHY = setOf("1", "true", "yes", "on")

        /** Matches CSI, OSC and two-char Fe escape sequences. */
        private val ANSI_ESCAPE =
            Regex("""\u001B\[[0-?]*[ -/]*[@-~]|\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)|\u001B[@-Z\\-_]""")

        /** JVM stack frame line, for example `\tat com.example.Foo.bar(Foo.kt:12)`. */
        private val STACK_FRAME = Regex("""^\s*at\s+[\w$.<>\[\]/-]+\(.*\)\s*$""")

        private val ERROR_LINE =
            Regex("""(?i)\b(error|exception|fatal|panic|failed|failure|caused by|traceback)\b""")

        const val REASON_DISABLED = "disabled"
        const val REASON_CLI_UNAVAILABLE = "cli_unavailable"
        const val REASON_CLI_TIMEOUT = "cli_timeout"
        const val REASON_CLI_EXIT_PREFIX = "cli_exit_"
        const val REASON_EMPTY_OUTPUT = "cli_empty_output"
        const val REASON_IO_ERROR = "io_error"
        const val REASON_INTERNAL_ERROR = "internal_error"
    }
}
