package com.suarez.coder.prompt

/**
 * Deterministic, pure-Kotlin 8-stage shell and Gradle output compressor (OmniRoute/RTK-style):
 *
 * `stripAnsi -> replaceNoise -> matchOutput -> dropOrKeepLines -> truncateLineAt -> collapseRepeats -> headTailMaxLines -> onEmpty`
 *
 * Compiler errors, stack trace top frames, Gradle failure summaries, and exit codes are always preserved verbatim,
 * while repetitive progress bars, download chatter, `UP-TO-DATE`/`SKIPPED` tasks, and verbose passing test lines
 * are collapsed to cut prompt token bloat.
 */
object RtkOutputCompressor {
    enum class OutputProfile {
        GRADLE,
        TEST_RUNNER,
        GIT,
        COMPILER,
        GENERIC,
    }

    data class Config(
        val maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
        val maxLines: Int = DEFAULT_MAX_LINES,
        val headLines: Int = DEFAULT_HEAD_LINES,
        val tailLines: Int = DEFAULT_TAIL_LINES,
        val maxStackFrames: Int = DEFAULT_MAX_STACK_FRAMES,
        val onEmpty: String = DEFAULT_ON_EMPTY,
    )

    data class CompressionResult(
        val output: String,
        val originalBytes: Int,
        val compressedBytes: Int,
        val bytesSaved: Int,
        val estimatedTokensSaved: Int,
        val profile: OutputProfile,
        val collapsedLines: Int,
    )

    data class MatchAssessment(
        val profile: OutputProfile,
        val hasFailureSignals: Boolean,
    )

    internal data class DropResult(
        val lines: List<String>,
        val droppedCount: Int,
    )

    const val DEFAULT_MAX_LINE_CHARS = 500
    const val DEFAULT_MAX_LINES = 180
    const val DEFAULT_HEAD_LINES = 60
    const val DEFAULT_TAIL_LINES = 120
    const val DEFAULT_MAX_STACK_FRAMES = 8
    const val DEFAULT_ON_EMPTY = "(empty output)"

    private val ANSI_CSI_REGEX = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private val ANSI_OSC_REGEX = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val ANSI_OTHER_REGEX = Regex("""\u001B[@-Z\\-_]""")
    private val PROGRESS_DOWNLOAD_REGEX =
        Regex(
            """^\s*(?:Downloading|Progress\s*\(\d+\)|Fetching|Resolving|Receiving objects|Resolving deltas|Compressing objects|remote:\s*(?:Counting|Compressing|Enumerating)):?.*$""",
            RegexOption.IGNORE_CASE,
        )
    private val PROGRESS_BAR_REGEX = Regex("""^.*\[[=>#\-\s.]{5,}\].*\d+%.*$""")
    private val GRADLE_PROGRESS_REGEX =
        Regex("""^>\s*(?:IDLE|EXECUTING|CONFIGURING|WAITING|Building)\b.*(?:\d+%|<\s*\d+\s*s).*$""", RegexOption.IGNORE_CASE)
    private val SPINNER_ONLY_REGEX = Regex("""^\s*[|/\\\-⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏]\s*$""")
    private val BLANK_RUN_REGEX = Regex("""\n{3,}""")

    private val EXIT_HEADER_REGEX = Regex("""^exit=\d+\b.*$""")
    private val GRADLE_TASK_NOISE_REGEX =
        Regex("""^>?\s*Task\s+:?\S*\s+(?:UP-TO-DATE|SKIPPED|NO-SOURCE|FROM-CACHE)\b""", RegexOption.IGNORE_CASE)
    private val GRADLE_DAEMON_CHATTER_REGEX =
        Regex(
            """^(?:To honour the JVM settings.*|Starting a Gradle Daemon.*|Daemon will be stopped.*|Download https?://\S+)$""",
            RegexOption.IGNORE_CASE,
        )
    private val PASSING_TEST_LINE_REGEX = Regex("""^(?:.*\s>\s.*\sPASSED|PASSED\s+.*|ok\s+\S+.*|\.\.\.\s*ok)$""")

    private val STACK_FRAME_REGEX = Regex("""^\s+at\s+\S+""")
    private val CAUSED_BY_REGEX = Regex("""^\s*Caused by:\s+.*""")
    private val GRADLE_FAILURE_ANCHOR_REGEX =
        Regex(
            """^(?:FAILURE:\s*Build failed|\*\s*(?:What went wrong|Try):|BUILD FAILED|BUILD SUCCESSFUL|>\s*Task\s+:?\S*\s+FAILED\b|\d+\s+tests completed,\s+\d+\s+failed)""",
            RegexOption.IGNORE_CASE,
        )
    private val COMPILER_ERROR_REGEX =
        Regex(
            """(?:^e:\s+|\berror:\s+|AssertionError|ComparisonFailure|SyntaxError|TypeError|ReferenceError|Unresolved reference|FAILED\b|Exception\b|Traceback\s+\(most recent call last\))""",
        )

    /** Executes the full 8-stage RTK compression pipeline deterministically. */
    fun compress(
        raw: String,
        command: String = "",
        exitCode: Int? = null,
        config: Config = Config(),
    ): CompressionResult {
        val originalBytes = raw.toByteArray(Charsets.UTF_8).size
        val stage1 = stripAnsi(raw)
        val stage2 = replaceNoise(stage1)
        val match = matchOutput(stage2, command)
        val stage4 = dropOrKeepLines(stage2, match, config)
        val stage5 = truncateLineAt(stage4.lines, config.maxLineChars)
        val stage6 = collapseRepeats(stage5)
        val stage7 = headTailMaxLines(stage6, config)
        val finalOutput = onEmpty(stage7.first, exitCode, config.onEmpty)
        val compressedBytes = finalOutput.toByteArray(Charsets.UTF_8).size
        val bytesSaved = (originalBytes - compressedBytes).coerceAtLeast(0)
        val tokensSaved = if (bytesSaved <= 0) 0 else (bytesSaved + 3) / 4
        return CompressionResult(
            output = finalOutput,
            originalBytes = originalBytes,
            compressedBytes = compressedBytes,
            bytesSaved = bytesSaved,
            estimatedTokensSaved = tokensSaved,
            profile = match.profile,
            collapsedLines = stage4.droppedCount + stage7.second,
        )
    }

    /** Stage 1: Strip ANSI escape sequences and resolve carriage-return progress overwrites. */
    fun stripAnsi(raw: String): String {
        if (raw.isEmpty()) return ""
        val noEscapes =
            raw
                .replace(ANSI_OSC_REGEX, "")
                .replace(ANSI_CSI_REGEX, "")
                .replace(ANSI_OTHER_REGEX, "")
                .replace("\r\n", "\n")
        if (!noEscapes.contains('\r')) return noEscapes
        return noEscapes.lineSequence().joinToString("\n") { line ->
            if (!line.contains('\r')) {
                line
            } else {
                val segments = line.split('\r')
                segments.lastOrNull { it.isNotEmpty() } ?: ""
            }
        }
    }

    /** Stage 2: Remove download/transfer progress noise and compress blank line runs. */
    fun replaceNoise(text: String): String {
        if (text.isBlank()) return ""
        val cleaned =
            text
                .lineSequence()
                .filterNot { line ->
                    val t = line.trim()
                    PROGRESS_DOWNLOAD_REGEX.matches(t) ||
                        PROGRESS_BAR_REGEX.matches(t) ||
                        GRADLE_PROGRESS_REGEX.matches(t) ||
                        SPINNER_ONLY_REGEX.matches(t)
                }.joinToString("\n")
        return BLANK_RUN_REGEX.replace(cleaned, "\n\n").trimEnd()
    }

    /** Stage 3: Detect output profile and whether failure anchors exist. */
    fun matchOutput(
        text: String,
        command: String = "",
    ): MatchAssessment {
        val cmdLower = command.lowercase()
        val hasFailure = text.lineSequence().any { isCriticalLine(it) }
        val profile =
            when {
                cmdLower.contains(
                    "gradle",
                ) || text.contains("> Task ") || text.contains("BUILD FAILED") || text.contains("BUILD SUCCESSFUL") -> {
                    OutputProfile.GRADLE
                }

                cmdLower.contains(
                    "pytest",
                ) || cmdLower.contains("junit") || cmdLower.contains("npm test") || text.contains("tests completed") -> {
                    OutputProfile.TEST_RUNNER
                }

                cmdLower.trimStart().startsWith("git ") -> {
                    OutputProfile.GIT
                }

                text.lineSequence().any { COMPILER_ERROR_REGEX.containsMatchIn(it.trimStart()) } -> {
                    OutputProfile.COMPILER
                }

                else -> {
                    OutputProfile.GENERIC
                }
            }
        return MatchAssessment(profile = profile, hasFailureSignals = hasFailure)
    }

    /** Stage 4: Drop noisy lines while strictly keeping compiler errors, stack traces, failure summaries, and exit codes. */
    internal fun dropOrKeepLines(
        text: String,
        match: MatchAssessment,
        config: Config = Config(),
    ): DropResult {
        if (text.isBlank()) return DropResult(emptyList(), 0)
        val out = ArrayList<String>()
        var droppedNoiseRun = 0
        var totalDropped = 0
        var consecutiveStackFrames = 0
        var omittedStackFrames = 0

        fun flushNoiseRun() {
            if (droppedNoiseRun > 0) {
                out += "[... $droppedNoiseRun repetitive/up-to-date lines collapsed]"
                droppedNoiseRun = 0
            }
        }

        fun flushStackOmission() {
            if (omittedStackFrames > 0) {
                out += "    ... ($omittedStackFrames more stack frames omitted)"
                omittedStackFrames = 0
            }
        }

        val maxFrames = config.maxStackFrames.coerceAtLeast(1)
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (isCriticalLine(line)) {
                flushNoiseRun()
                flushStackOmission()
                consecutiveStackFrames = 0
                out += line
                continue
            }
            if (CAUSED_BY_REGEX.matches(line)) {
                flushNoiseRun()
                flushStackOmission()
                consecutiveStackFrames = 0
                out += line
                continue
            }
            if (STACK_FRAME_REGEX.matches(line)) {
                flushNoiseRun()
                if (consecutiveStackFrames < maxFrames) {
                    consecutiveStackFrames++
                    out += line
                } else {
                    omittedStackFrames++
                    totalDropped++
                }
                continue
            }
            consecutiveStackFrames = 0
            flushStackOmission()

            val isNoise =
                GRADLE_TASK_NOISE_REGEX.matches(trimmed) ||
                    GRADLE_DAEMON_CHATTER_REGEX.matches(trimmed) ||
                    (match.hasFailureSignals && PASSING_TEST_LINE_REGEX.matches(trimmed))
            if (isNoise) {
                droppedNoiseRun++
                totalDropped++
            } else {
                flushNoiseRun()
                out += line
            }
        }
        flushNoiseRun()
        flushStackOmission()
        return DropResult(lines = out, droppedCount = totalDropped)
    }

    /** Stage 5: Truncate excessively long non-critical lines while keeping head and tail context. */
    fun truncateLineAt(
        lines: List<String>,
        maxLineChars: Int = DEFAULT_MAX_LINE_CHARS,
    ): List<String> {
        val cap = maxLineChars.coerceAtLeast(80)
        return lines.map { line ->
            if (line.length <= cap || isCriticalLine(line)) {
                line
            } else {
                val keepHead = (cap * 2) / 3
                val marker = " …[+${line.length - cap} chars]… "
                val keepTail = (cap - keepHead - marker.length).coerceAtLeast(24)
                val adjustedHead = (cap - keepTail - marker.length).coerceAtLeast(24)
                line.take(adjustedHead) + marker + line.takeLast(keepTail)
            }
        }
    }

    /** Stage 6: Collapse identical consecutive lines. */
    fun collapseRepeats(lines: List<String>): List<String> {
        if (lines.size <= 1) return lines
        val out = ArrayList<String>(lines.size)
        var lastLine: String? = null
        var repeatCount = 0

        fun flushRepeat() {
            if (repeatCount > 0) {
                out += "[... repeated $repeatCount more times]"
                repeatCount = 0
            }
        }
        for (line in lines) {
            if (line == lastLine && line.isNotBlank() && !isCriticalLine(line)) {
                repeatCount++
            } else {
                flushRepeat()
                out += line
                lastLine = line
            }
        }
        flushRepeat()
        return out
    }

    /** Stage 7: Keep head + tail within [Config.maxLines] while pinning critical error lines in the middle. */
    internal fun headTailMaxLines(
        lines: List<String>,
        config: Config,
    ): Pair<List<String>, Int> {
        val maxLines = config.maxLines.coerceAtLeast(10)
        if (lines.size <= maxLines) return lines to 0
        val headCount = config.headLines.coerceIn(5, maxLines / 2)
        val tailCount = config.tailLines.coerceIn(5, maxLines - headCount)
        val headSlice = lines.take(headCount)
        val middleStart = headCount
        val middleEnd = (lines.size - tailCount).coerceAtLeast(middleStart)
        val tailSlice = lines.subList(middleEnd, lines.size)

        val pinnedMiddle = ArrayList<String>()
        var omitted = 0
        for (idx in middleStart until middleEnd) {
            val line = lines[idx]
            if (isCriticalLine(line) || CAUSED_BY_REGEX.matches(line)) {
                pinnedMiddle += line
            } else {
                omitted++
            }
        }
        val combined = ArrayList<String>(headSlice.size + pinnedMiddle.size + tailSlice.size + 2)
        combined += headSlice
        if (omitted > 0) {
            combined += "[... $omitted lines omitted by RTK compressor ...]"
        }
        if (pinnedMiddle.isNotEmpty()) {
            val middleCap = (maxLines / 3).coerceAtLeast(10)
            combined += pinnedMiddle.take(middleCap)
            if (pinnedMiddle.size > middleCap) {
                omitted += pinnedMiddle.size - middleCap
            }
        }
        combined += tailSlice
        return combined to omitted
    }

    /** Stage 8: Produce deterministic output when everything was empty. */
    fun onEmpty(
        lines: List<String>,
        exitCode: Int? = null,
        fallback: String = DEFAULT_ON_EMPTY,
    ): String {
        val joined = lines.joinToString("\n").trim()
        if (joined.isNotEmpty()) return joined
        if (fallback.isEmpty()) return ""
        return if (exitCode != null) "exit=$exitCode $fallback" else fallback
    }

    private fun isCriticalLine(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        return EXIT_HEADER_REGEX.matches(trimmed) ||
            GRADLE_FAILURE_ANCHOR_REGEX.containsMatchIn(trimmed) ||
            COMPILER_ERROR_REGEX.containsMatchIn(trimmed)
    }
}
