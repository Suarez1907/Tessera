package com.suarez.coder.mesh

/**
 * 8A. FailureRootCauseExtractor.
 *
 * Gradle, Kotlin (`e: file:///...`), Robolectric/JUnit ve Python traceback `stderr` çıktılarını
 * modele ham basmadan önce en fazla 10 satırlık yapılandırılmış kök-neden özetine indirger.
 */
object FailureRootCauseExtractor {

    const val MAX_LINES = 10

    /** Kotlin `Redeclaration:` hatası için modele verilen birebir düzeltme ipucu. */
    const val REDECLARATION_HINT =
        "Aynı pakette zaten tanımlı sınıf/enum adını yeniden tanımlama; mevcut tipi kullan veya benzersiz ad ver."

    private val REDECLARATION_RE = Regex("""\bRedeclaration\b""", RegexOption.IGNORE_CASE)

    data class Digest(
        val location: String,
        val errorType: String,
        val failingTest: String,
        val expectedVsActual: String,
        val summaryLines: List<String>,
    ) {
        fun format(): String = summaryLines.take(MAX_LINES).joinToString("\n")
    }

    fun extract(rawLog: String): String = extractStructured(rawLog).format()

    fun extractStructured(rawLog: String): Digest {
        if (rawLog.isBlank()) {
            return Digest("-", "EmptyError", "-", "", listOf("Hata çıktısı boş."))
        }
        val lines = rawLog.lines()
        val picked = LinkedHashSet<String>()
        var location = "-"
        var errorType = "BuildOrTestFailure"
        var failingTest = "-"
        var expectedActual = ""
        var sawRedeclaration = false

        val ktErr = Regex("""e:\s*file:///([^\s:]+):(\d+):(?:\d+:)?\s*(.+)""")
        val relKtErr = Regex("""([^\s:]+\.(?:kt|java|py)):(\d+):\s*(.+)""")
        val failedTest = Regex("""([A-Za-z0-9_.$]+)\s*>\s*([A-Za-z0-9_ .()]+)\s+FAILED""")
        val pyFile = Regex("""File "([^"]+)", line (\d+)""")
        val expectedRe = Regex("""expected:<([^>]+)>\s*but was:<([^>]+)>""", RegexOption.IGNORE_CASE)

        for (i in lines.indices) {
            val l = lines[i].trim()
            if (l.isEmpty()) continue
            val isRedeclaration = REDECLARATION_RE.containsMatchIn(l)
            if (isRedeclaration) sawRedeclaration = true

            ktErr.find(l)?.let { m ->
                val shortPath = m.groupValues[1].substringAfter("coder/app/", m.groupValues[1])
                if (location == "-") location = "$shortPath:${m.groupValues[2]}"
                if (errorType != "Redeclaration") errorType = if (isRedeclaration) "Redeclaration" else "KotlinCompileError"
                picked += "[Kotlin] $shortPath:${m.groupValues[2]} -> ${m.groupValues[3].take(140)}"
            }

            failedTest.find(l)?.let { m ->
                val testName = "${m.groupValues[1]} > ${m.groupValues[2].trim()}"
                if (failingTest == "-") failingTest = testName
                errorType = "TestFailure"
                val nextLine = lines.getOrNull(i + 1)?.trim().orEmpty()
                picked += "[Test] $testName" + if (nextLine.isNotBlank()) " :: ${nextLine.take(120)}" else ""
            }

            expectedRe.find(l)?.let { m ->
                expectedActual = "expected=${m.groupValues[1]} actual=${m.groupValues[2]}"
                picked += "[Assert] $expectedActual"
            }

            pyFile.find(l)?.let { m ->
                if (location == "-") location = "${m.groupValues[1]}:${m.groupValues[2]}"
                errorType = "PythonError"
                val next = lines.getOrNull(i + 1)?.trim().orEmpty()
                picked += "[Python] ${m.groupValues[1]}:${m.groupValues[2]} $next".take(160)
            }

            if (l.startsWith("Unresolved reference") ||
                l.startsWith("Type mismatch") ||
                l.startsWith("No value passed for parameter") ||
                l.startsWith("Caused by:") ||
                l.startsWith("* What went wrong:") ||
                l.contains("AssertionError")
            ) {
                picked += l.take(160)
            }
            if (location == "-") {
                relKtErr.find(l)?.let { m ->
                    location = "${m.groupValues[1]}:${m.groupValues[2]}"
                    picked += "[Loc] $location -> ${m.groupValues[3].take(120)}"
                }
            }
            if (isRedeclaration && !l.startsWith("e:")) {
                if (errorType == "BuildOrTestFailure") errorType = "Redeclaration"
                picked += l.take(160)
            }
            if (picked.size >= MAX_LINES - 1) break
        }
        // Erken çıkışta kaçırılmış olabilecek Redeclaration satırlarını da yakala.
        if (!sawRedeclaration) {
            lines.firstOrNull { REDECLARATION_RE.containsMatchIn(it) }?.let { line ->
                sawRedeclaration = true
                if (errorType == "BuildOrTestFailure" || errorType == "KotlinCompileError") errorType = "Redeclaration"
                picked += line.trim().take(160)
            }
        }

        if (picked.isEmpty()) {
            lines.asReversed().asSequence().map { it.trim() }.filter { it.isNotBlank() }.take(MAX_LINES).toList().asReversed()
                .forEach { picked += it.take(160) }
        }

        val hintLines = if (sawRedeclaration) 1 else 0
        val finalLines = buildList {
            add("Kök Neden [$errorType] konum=$location test=$failingTest")
            picked.take(MAX_LINES - 1 - hintLines).forEach { add(it) }
            if (sawRedeclaration) add("[Hint] $REDECLARATION_HINT")
        }.take(MAX_LINES)

        return Digest(location, errorType, failingTest, expectedActual, finalLines)
    }
}
