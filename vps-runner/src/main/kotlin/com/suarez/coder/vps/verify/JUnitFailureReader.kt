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
    ) {
        fun toJson(): JSONObject = JSONObject().put("class", testClass).put("test", test).put("message", message)
    }

    const val MAX_FAILURES = 10
    const val MAX_MESSAGE_CHARS = 300
    private const val MAX_REPORT_BYTES = 5L * 1024 * 1024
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
                )
            if (out.size >= MAX_FAILURES) return
        }
    }
}
