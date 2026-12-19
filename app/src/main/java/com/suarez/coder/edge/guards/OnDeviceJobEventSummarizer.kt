package com.suarez.coder.edge.guards

enum class TestStatus(val labelTr: String) {
    PASSED("geçti"),
    FAILED("başarısız"),
    UNKNOWN("bilinmiyor"),
}

/**
 * Structured result of summarizing a job event stream. [lines] renders it as 1 to 3 Turkish status lines.
 * Fields are null or [TestStatus.UNKNOWN] when the log does not show them.
 */
data class JobDigest(
    val phase: String?,
    val modifiedFiles: Int?,
    val testStatus: TestStatus,
    val rootCause: String?,
    val errorLocation: String?,
) {
    fun lines(): List<String> {
        val status = listOfNotNull(
            phase?.let { "Aşama: $it" },
            modifiedFiles?.let { "$it dosya değiştirildi" },
            testStatus.takeIf { it != TestStatus.UNKNOWN }?.let { "testler ${it.labelTr}" },
        )
        val out = mutableListOf<String>()
        out += if (status.isEmpty()) "Henüz durum bilgisi yok." else status.joinToString(" · ")
        rootCause?.let { out += "Kök neden: $it" }
        errorLocation?.let { out += "Konum: $it" }
        return out
    }
}

/**
 * Turns a verbose VPS job event stream or error trace into a short Turkish digest. It is a pure function of the
 * input text: it makes no network or cloud LLM call, so each summary costs $0.
 *
 * Heuristics, in order: the phase comes from the last line that names a stage. The file count comes from a
 * "N files changed" summary, else from distinct file paths on edit lines. The test status comes from the last line
 * that reports test outcomes. The root cause is the deepest "Caused by:" line, else the first compiler or exception
 * line.
 */
class OnDeviceJobEventSummarizer {

    fun summarize(rawEvents: String): JobDigest {
        val lines = rawEvents.lineSequence().map(::cleanLine).filter { it.isNotBlank() }.toList()
        val causeLine = rootCauseLine(lines)
        return JobDigest(
            phase = detectPhase(lines),
            modifiedFiles = countModifiedFiles(lines),
            testStatus = detectTestStatus(lines),
            rootCause = causeLine?.let(::cleanCause),
            errorLocation = causeLine?.let { LOCATION.find(it)?.let { m -> "${m.groupValues[1]}:${m.groupValues[2]}" } },
        )
    }

    private fun detectPhase(lines: List<String>): String? {
        for (line in lines.asReversed()) {
            if (OUTCOME.containsMatchIn(line)) continue
            PHASES.firstOrNull { (regex, _) -> regex.containsMatchIn(line) }?.let { return it.second }
        }
        return null
    }

    private fun countModifiedFiles(lines: List<String>): Int? {
        lines.asReversed().firstNotNullOfOrNull { FILES_CHANGED.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?.let { return it }
        val paths = lines.filter { EDIT_LINE.containsMatchIn(it) }
            .flatMap { PATH.findAll(it).map { m -> m.value } }
            .toSet()
        return paths.size.takeIf { it > 0 }
    }

    private fun detectTestStatus(lines: List<String>): TestStatus {
        for (line in lines.asReversed()) {
            if (BUILD_OUTCOME.containsMatchIn(line)) continue
            if (TEST_FAIL.containsMatchIn(line)) return TestStatus.FAILED
            if (TEST_PASS.containsMatchIn(line)) return TestStatus.PASSED
        }
        return TestStatus.UNKNOWN
    }

    private fun rootCauseLine(lines: List<String>): String? =
        lines.lastOrNull { it.startsWith("Caused by:") }
            ?: lines.firstOrNull { COMPILE_ERROR.containsMatchIn(it) }
            ?: lines.firstOrNull { EXCEPTION.containsMatchIn(it) }
            ?: lines.firstOrNull { ERROR_WORD.containsMatchIn(it) }

    private fun cleanLine(raw: String): String =
        raw.replace(ANSI, "").replace(TIMESTAMP, "").trim()

    private fun cleanCause(line: String): String {
        var s = line.removePrefix("Caused by:")
        s = s.replace(FILE_URI, " ")
        s = s.replace(COMPILE_PREFIX, "")
        s = s.replace(PACKAGE_PREFIX, "")
        s = s.replace(WHITESPACE, " ").trim().trimEnd('.')
        return if (s.length > MAX_CAUSE) s.take(MAX_CAUSE - 1).trimEnd() + "…" else s
    }

    companion object {
        private const val MAX_CAUSE = 160

        private val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]")
        private val TIMESTAMP = Regex("""^(?:\d{4}-\d{2}-\d{2}[T ])?\d{2}:\d{2}:\d{2}(?:[.,]\d+)?Z?\s*|^\[\d{2}:\d{2}:\d{2}]\s*""")
        private val WHITESPACE = Regex("\\s+")

        // "BUILD SUCCESSFUL", "tests completed, 2 failed" and similar outcome lines. They report a result, not a stage.
        private val OUTCOME = Regex("""BUILD (?:SUCCESSFUL|FAILED)|tests? completed|\b\d+ tests? (?:passed|failed)""")
        private val BUILD_OUTCOME = Regex("""BUILD (?:SUCCESSFUL|FAILED)""")

        private val PHASES: List<Pair<Regex, String>> = listOf(
            Regex("""(?i)\bgit (?:clone|fetch)\b|\bcloning\b""") to "Depo klonlanıyor",
            Regex("""(?i)\bgit (?:commit|push)\b|\bcommitted\b|\bpushed\b""") to "Commit/push",
            Regex("""(?i)\bgh api\b|pull request|\bcreate[ds]? (?:a )?PR\b""") to "PR açılıyor",
            Regex("""(?i)\b(?:gradlew|gradle)\b.*\btest|\btests? (?:running|started)\b|\brunning tests?\b|\bjunit\b|\bTest\b\s*>""") to "Testler çalışıyor",
            Regex("""(?i)\bcompil\w*|\bkotlinc\b|\bassemble\w*|\bbuild\b""") to "Derleniyor",
            Regex("""(?i)\b(?:edit|edited|apply|applied|patch|patched|wrote|writing|modified)\b""") to "Kod düzenleniyor",
            Regex("""(?i)\bplan(?:ning)?\b""") to "Plan hazırlanıyor",
        )

        private val FILES_CHANGED = Regex("""(\d+) files? changed""")
        private val EDIT_LINE = Regex("""(?i)\b(?:edit|edited|apply|applied|patch|patched|wrote|writing|modified|created|changed)\b""")
        private val PATH = Regex("""(?:[\w.-]+/)*[\w.-]+\.(?:kt|kts|java|xml|gradle|md|json|ya?ml|tsx?|jsx?|py|sh|toml|properties)\b""")

        private val TEST_FAIL = Regex("""\b[1-9]\d* (?:tests? )?failed\b|\btests? failed\b|\bFAILED\b|AssertionError""")
        private val TEST_PASS = Regex("""\b\d+ tests? passed\b|\bPASSED\b|\b0 failed\b|\btests? succeeded\b""")

        private val COMPILE_ERROR = Regex("""^[eE]: """)
        private val EXCEPTION = Regex("""^(?:[\w$]+\.)*[\w$]*(?:Exception|Error|Throwable)\b""")
        private val ERROR_WORD = Regex("""(?i)\berror\b|\bFAILED\b|exit code [1-9]""")
        private val LOCATION = Regex("""((?:[\w.-]+/)*[\w.-]+\.(?:kt|kts|java|xml|gradle|tsx?|jsx?|py))(?::(\d+))""")
        private val FILE_URI = Regex("""file://\S*""")
        private val COMPILE_PREFIX = Regex("""^[eEwW]: """)
        private val PACKAGE_PREFIX = Regex("""(?:\b[a-z_]\w*\.)+(?=[A-Z])""")
    }
}
