package com.suarez.coder.vps.core

import com.suarez.coder.security.UntrustedDataBoundary
import com.suarez.coder.vps.VpsLocalTools
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import kotlin.concurrent.thread

/**
 * Lets the worker look at a page it builds, or at one on the internet: a browser without a window opens it, clicks and types
 * what it is told to, takes a picture and notes what went wrong. When the page needs a server, the server runs only for the
 * look, so none is left behind.
 */
internal class PageView(
    private val worktreeRoot: File,
    private val tools: VpsLocalTools,
    private val startLimitMs: Long = START_LIMIT_MS,
    /** The job may use the internet, so pages and parts of pages can come from there. */
    private val outside: Boolean = false,
) {
    private var looks = 0

    class View(
        val report: String,
        /** The picture as a PNG; null when the page could not be opened. */
        val shot: ByteArray?,
    )

    /**
     * Opens [target], a file of the worktree or an address, in a window [width] wide and does [steps] there. [serve] is the
     * command that starts its server.
     */
    fun open(
        target: String,
        width: Int,
        serve: String = "",
        steps: List<String> = emptyList(),
    ): View {
        if (isElsewhere(target)) {
            if (!outside) return View("ERROR: this job has no internet, so it opens only files of the worktree and addresses of this machine.", null)
            return look(target.trim(), width, steps)
        }
        val address = tools.normalizedVerifyTarget(target)
        if (serve.isBlank()) return look(address, width, steps)
        if (!address.startsWith("http")) return View("ERROR: serve goes with an address such as http://localhost:5173/, not with a file.", null)
        VpsLocalTools.shellBlockReason(serve)?.let { return View("BLOCKED: $it", null) }
        tools.pathBlockReason(serve)?.let { return View("BLOCKED: $it", null) }
        if (isUp(address)) return View("ERROR: something else already answers at $address. Start your server on another port.", null)

        val log = File(worktreeRoot.canonicalFile, "${TreeState.LOG_DIR}/server.log").apply { parentFile.mkdirs() }
        val server = thread(isDaemon = true, name = "page-server") { runCatching { tools.runRawShell("exec > '${log.path}' 2>&1\n$serve", MAX_SERVE_SEC) } }
        try {
            val deadline = System.nanoTime() + startLimitMs * 1_000_000
            while (!isUp(address)) {
                val problem = if (!server.isAlive) "ended" else if (System.nanoTime() > deadline) "did not answer at $address within ${startLimitMs / 1_000} s" else null
                if (problem != null) return View("ERROR: the server $problem. Its output:\n${outputOf(log)}", null)
                Thread.sleep(POLL_MS)
            }
            return look(address, width, steps)
        } finally {
            // Ends the command and everything it started.
            server.interrupt()
            server.join(STOP_LIMIT_MS)
        }
    }

    /** Which data [address], a page of the internet, got and from where. Null when it got none or could not be opened. */
    fun dataOf(address: String): String? {
        if (!outside || !isElsewhere(address)) return null
        val seen =
            try {
                visit(address, DATA_WIDTH, emptyList())
            } catch (_: IOException) {
                return null
            } catch (_: JSONException) {
                return null
            }
        val data = seen.found?.let { dataIn(it, seen.bodies) }?.trim().orEmpty()
        return if (data.isEmpty()) null else tools.redactSensitiveText(UntrustedDataBoundary.wrap(address, data))
    }

    private fun isElsewhere(target: String): Boolean {
        val uri = runCatching { URI(target.trim()) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() in setOf("http", "https") && uri.userInfo == null && uri.host != null && uri.host !in setOf("localhost", "127.0.0.1", "[::1]")
    }

    /** What the browser wrote down. */
    private class Visit(
        /** Null when it wrote nothing. */
        val found: JSONObject?,
        val output: String,
        /** The folder of the answers, from the root of the worktree. */
        val bodies: String,
        val shot: ByteArray?,
    )

    private fun look(
        address: String,
        width: Int,
        steps: List<String>,
    ): View {
        val isElsewhere = isElsewhere(address)
        val seen = visit(address, width, steps)
        val found = seen.found ?: return View("ERROR: the browser did not work: ${seen.output.takeLast(MAX_ERROR_CHARS)}", null)
        val error = found.optString("error")
        if (error.isNotEmpty()) return View("ERROR: ${if (isElsewhere) UntrustedDataBoundary.wrap(address, error) else error}", null)
        val text = told(found, seen.bodies)
        val shown = if (isElsewhere) UntrustedDataBoundary.wrap(found.optString("url"), text + "\n\nText of the page:\n" + textOf(found.optString("text"), seen.bodies)) else text
        return View(tools.redactSensitiveText(shown), seen.shot)
    }

    private fun visit(
        address: String,
        width: Int,
        steps: List<String>,
    ): Visit {
        val dir = Files.createTempDirectory("tessera-page-").toFile()
        val bodies = "${TreeState.LOG_DIR}/page-${++looks}"
        try {
            val script = File(dir, "look.py").apply { writeText(SCRIPT) }
            val shot = File(dir, "shot.png")
            val report = File(dir, "report.json")
            val job =
                JSONObject()
                    .put("target", address)
                    .put("width", width)
                    .put("wait_ms", WAIT_MS)
                    .put("steps", JSONArray(steps))
                    .put("outside", outside)
                    .put("shot", shot.path)
                    .put("report", report.path)
                    .put("bodies", File(worktreeRoot, bodies).path)
            val run = tools.runCommand(listOf("python3", script.path, File(dir, "job.json").apply { writeText(job.toString()) }.path))
            return Visit(report.takeIf { it.isFile }?.let { JSONObject(it.readText()) }, run.output, bodies, shot.takeIf { it.isFile }?.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun told(
        found: JSONObject,
        bodies: String,
    ): String =
        buildString {
            append("PAGE ${found.optString("title")} · ${found.optString("url")}")
            val done = found.optJSONArray("done").texts()
            val failed = found.optString("stepError")
            if (done.isNotEmpty()) append("\nDone: ${done.joinToString("; ")}")
            if (failed.isNotEmpty()) append("\nThis step did not work, so nothing after it was done: $failed")
            val late = found.optInt("late")
            if (late > 0) append("\nThe page still kept the browser waiting after $late s, so this is only what was there until then.")
            val errors = found.optJSONArray("consoleErrors").texts() + found.optJSONArray("pageErrors").texts()
            val failures = found.optJSONArray("httpFailures").objects().map { "${it.optInt("status")} ${it.optString("url")}" }
            val wide = if (found.optBoolean("overflowX")) found.optJSONArray("offenders").texts() else emptyList()
            list("Script errors:", errors.distinct())
            list("Failed requests:", failures.distinct())
            list("Sticks out at the side:", wide)
            list("Not loaded, because it is not public or this job has no internet:", found.optJSONArray("blocked").texts().distinct())
            if (late == 0 && failed.isEmpty() && errors.isEmpty() && failures.isEmpty() && wide.isEmpty()) append("\nNothing went wrong.")
            append(dataIn(found, bodies))
            val (data, others) = callsOf(found)
            if (others.isNotEmpty()) append("\n${others.size} more requests brought no data${if (data.isEmpty()) ": " + others.take(MAX_EMPTY).joinToString("; ") { "${it.optString("method")} ${it.optString("url").take(MAX_EMPTY_CHARS)} ${it.optInt("status")}" } else ""}.")
        }

    private fun StringBuilder.list(
        title: String,
        lines: List<String>,
    ) {
        if (lines.isNotEmpty()) append("\n$title\n").append(lines.take(MAX_LINES).joinToString("\n") { "- $it" })
    }

    /** The requests of a page that brought data, and the others. */
    private fun callsOf(found: JSONObject): Pair<List<JSONObject>, List<JSONObject>> =
        found.optJSONArray("calls").objects().partition { it.has("shape") || (it.optBoolean("open") && it.optString("type") in LIVE) || (it.optInt("bytes") >= MIN_DATA_BYTES && !PARTS.containsMatchIn(it.optString("type"))) }

    private fun dataIn(
        found: JSONObject,
        bodies: String,
    ): String =
        buildString {
            list(
                "Data that the page loaded; the answers are in $bodies/:",
                callsOf(found).first.map { call ->
                    val sent = call.optString("sent").let { if (it.isEmpty()) "" else " · sent $it" }
                    "${call.optString("method")} ${call.optString("url")} ${call.optInt("status")} ${call.optString("type")} ${if (call.optBoolean("open")) "still open when the look ended" else "${call.optInt("bytes")} bytes${contentOf(call)}"}$sent"
                },
            )
            list("Data that came inside the page itself, also in $bodies/:", found.optJSONArray("inside").objects().map { "${it.optString("name")} ${it.optInt("bytes")} bytes${contentOf(it)}" })
        }

    /** Where an answer is kept and what is in it, so that nobody has to feel their way through it field by field. */
    private fun contentOf(data: JSONObject): String {
        val file = data.optString("file").let { if (it.isEmpty()) "" else " → $it" }
        val fields = data.optString("paths").let { if (it.isEmpty()) "" else ", every field with an example in $it" }
        val shape = data.optString("shape").let { if (it.isEmpty()) "" else " · holds $it" }
        return file + fields + shape
    }

    private fun textOf(
        text: String,
        folder: String,
    ): String {
        if (text.length <= MAX_TEXT_CHARS) return text
        val path = "$folder/text.txt"
        File(worktreeRoot, path).apply { parentFile.mkdirs() }.writeText(text)
        return text.take(MAX_TEXT_CHARS) + "\n... [${text.length - MAX_TEXT_CHARS} more characters; all of it is in $path]"
    }

    private fun JSONArray?.texts(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun isUp(address: String): Boolean {
        val port = URI(address).port.let { if (it > 0) it else HTTP_PORT }
        // Some servers listen on only one of the two.
        return listOf("127.0.0.1", "::1").any { host -> runCatching { Socket().use { it.connect(InetSocketAddress(host, port), CONNECT_MS) } }.isSuccess }
    }

    private fun outputOf(log: File): String = if (log.isFile) CoreShell.clip(tools.redactSensitiveText(log.readText().takeLast(MAX_LOG_CHARS))) else ""

    private companion object {
        /** A first start may have to compile the project. */
        const val START_LIMIT_MS = 120_000L
        const val STOP_LIMIT_MS = 5_000L
        const val MAX_SERVE_SEC = 300
        const val POLL_MS = 200L
        const val CONNECT_MS = 500
        const val HTTP_PORT = 80
        const val MAX_LOG_CHARS = 8_000
        const val MAX_ERROR_CHARS = 600
        const val MAX_TEXT_CHARS = 8_000
        const val MAX_LINES = 40
        const val DATA_WIDTH = 1_280

        /** A shorter answer that is no JSON is the receipt of a counter. */
        const val MIN_DATA_BYTES = 200

        /** What a page is made of, and not what it shows. */
        val PARTS = Regex("javascript|css|wasm|font")
        const val MAX_EMPTY = 5
        const val MAX_EMPTY_CHARS = 120

        /** For what a page still does after it has loaded. */
        const val WAIT_MS = 1_200

        /** What a request that stays open may bring data as. */
        private val LIVE = setOf("text/event-stream", "application/json")
        val SCRIPT: String by lazy { PageView::class.java.getResource("/browser/look.py")!!.readText() }
    }
}
