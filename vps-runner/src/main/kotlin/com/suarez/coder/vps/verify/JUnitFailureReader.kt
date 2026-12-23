package com.suarez.coder.vps.verify

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Reads the JUnit XML reports a verify run wrote and returns the failing tests with their first message line.
 *
 * Gradle prints only "N tests completed, M failed" without names, so an evaluation run could not say which hidden
 * test failed or why. Only reports written at or after [sinceMs] count, so stale reports from earlier runs are
 * ignored. Never throws: an unreadable report is skipped.
 */
object JUnitFailureReader {
    data class Failure(
        val testClass: String,
        val test: String,
        val message: String,
        /** The project's own stack frames, innermost first, as `File.kt:12`. */
        val frames: List<String> = emptyList(),
    ) {
        fun toJson(): JSONObject = JSONObject().put("class", testClass).put("test", test).put("message", message)
    }

    /** The report of one test class. */
    data class Suite(
        val testClass: String,
        /** The Gradle task that ran it, such as `:app:testDebugUnitTest`. */
        val task: String,
        val tests: Int,
        val failed: Int,
    )

    const val MAX_FAILURES = 10
    const val MAX_MESSAGE_CHARS = 300
    private const val MAX_REPORT_BYTES = 5L * 1024 * 1024
    private const val MAX_FRAMES = 4
    private const val HEADER_CHARS = 2_000
    private val FRAME = Regex("""^\s*at\s+(?:[\w.@-]+/+)*([\w.$<>-]+)\(([\w$-]+\.(?:kt|java)):(\d+)\)""")
    private val LIBRARY =
        Regex("""^(?:java|javax|jdk|sun|com\.sun|kotlin|kotlinx|org\.junit|junit|org\.gradle|org\.hamcrest|org\.mockito|io\.mockk|org\.robolectric|android|androidx|com\.google\.common)\.""")
    private val SUITE = Regex("""<testsuite\s[^>]*>""")
    private val SUITE_NAME = Regex("""\sname="([^"]*)"""")
    private val SUITE_TESTS = Regex("""\stests="(\d+)"""")
    private val SUITE_FAILED = Regex("""\s(?:failures|errors)="(\d+)"""")
    private val SKIPPED_DIRS = setOf(".git", ".gradle", "node_modules", ".idea")

    fun read(
        root: File,
        sinceMs: Long,
    ): List<Failure> {
        val out = ArrayList<Failure>()
        for (report in reports(root, sinceMs)) {
            runCatching { parse(report, out) }
            if (out.size >= MAX_FAILURES) break
        }
        return out.take(MAX_FAILURES)
    }

    /** The test classes that ran since [sinceMs]. */
    fun suites(
        root: File,
        sinceMs: Long,
    ): List<Suite> =
        reports(root, sinceMs).mapNotNull { report ->
            val header = runCatching { report.bufferedReader().use { r -> CharArray(HEADER_CHARS).let { String(it, 0, r.read(it).coerceAtLeast(0)) } } }.getOrDefault("")
            val suite = SUITE.find(header)?.value ?: return@mapNotNull null
            // <module>/build/test-results/<task>/TEST-<class>.xml
            val module = report.parentFile.parentFile.parentFile?.parentFile?.relativeToOrNull(root)?.path.orEmpty()
            Suite(
                testClass = SUITE_NAME.find(suite)?.groupValues?.get(1) ?: report.name.removePrefix("TEST-").removeSuffix(".xml"),
                task = (if (module.isEmpty()) "" else ":" + module.replace(File.separatorChar, ':')) + ":" + report.parentFile.name,
                tests = SUITE_TESTS.find(suite)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null,
                failed = SUITE_FAILED.findAll(suite).sumOf { it.groupValues[1].toInt() },
            )
        }

    fun toJson(failures: List<Failure>): JSONArray = JSONArray().apply { failures.forEach { put(it.toJson()) } }

    private fun reports(
        root: File,
        sinceMs: Long,
    ): List<File> =
        runCatching {
            root
                .walkTopDown()
                .onEnter { it.name !in SKIPPED_DIRS }
                .filter { f ->
                    f.isFile &&
                        f.name.startsWith("TEST-") &&
                        f.name.endsWith(".xml") &&
                        f.parentFile?.parentFile?.name == "test-results" &&
                        f.length() in 1..MAX_REPORT_BYTES &&
                        f.lastModified() >= sinceMs
                }.sortedBy { it.path }
                .toList()
        }.getOrDefault(emptyList())

    private fun parse(
        report: File,
        out: MutableList<Failure>,
    ) {
        val factory = DocumentBuilderFactory.newInstance()
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        factory.isExpandEntityReferences = false
        val doc = factory.newDocumentBuilder().parse(report)
        val cases = doc.getElementsByTagName("testcase")
        for (i in 0 until cases.length) {
            val case = cases.item(i) as? Element ?: continue
            val problem =
                (case.getElementsByTagName("failure").item(0) ?: case.getElementsByTagName("error").item(0)) as? Element
                    ?: continue
            val raw = problem.getAttribute("message").ifBlank { problem.textContent.orEmpty() }
            val firstLine =
                raw
                    .lineSequence()
                    .map { it.trim() }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
            out +=
                Failure(
                    testClass = case.getAttribute("classname"),
                    test = case.getAttribute("name"),
                    message = firstLine.take(MAX_MESSAGE_CHARS),
                    frames = projectFrames(problem.textContent.orEmpty()).take(MAX_FRAMES),
                )
            if (out.size >= MAX_FAILURES) return
        }
    }

    /** The project's own lines in a stack trace or thread dump, innermost first, as `File.kt:12`. */
    fun projectFrames(trace: String): List<String> =
        trace
            .lineSequence()
            .mapNotNull { FRAME.find(it) }
            .filterNot { LIBRARY.containsMatchIn(it.groupValues[1]) }
            .map { "${it.groupValues[2]}:${it.groupValues[3]}" }
            .distinct()
            .toList()
}
