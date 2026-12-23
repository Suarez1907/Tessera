package com.suarez.coder.vps.core

import com.suarez.coder.vps.VpsLocalTools
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import kotlin.concurrent.thread

/**
 * Lets the worker look at a page it builds: a browser without a window opens it, takes a picture and notes what went wrong.
 * When the page needs a server, the server runs only for the look, so none is left behind.
 */
internal class PageView(
    private val worktreeRoot: File,
    private val tools: VpsLocalTools,
    private val startLimitMs: Long = START_LIMIT_MS,
) {
    class View(
        val report: String,
        /** The picture as a PNG; null when the page could not be opened. */
        val shot: ByteArray?,
    )

    /** Opens [target], a file of the worktree or a local address, in a window [width] wide. [serve] is the command that starts its server. */
    fun open(
        target: String,
        width: Int,
        serve: String = "",
    ): View {
        val address = tools.normalizedVerifyTarget(target)
        if (serve.isBlank()) return look(target, width)
        if (!address.startsWith("http")) return View("ERROR: serve goes with an address such as http://localhost:5173/, not with a file.", null)
        VpsLocalTools.shellBlockReason(serve)?.let { return View("BLOCKED: $it", null) }
        VpsLocalTools.shellWorktreeBlockReason(serve, worktreeRoot)?.let { return View("BLOCKED: $it", null) }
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
            return look(target, width)
        } finally {
            // Ends the command and everything it started.
            server.interrupt()
            server.join(STOP_LIMIT_MS)
        }
    }

    private fun look(
        target: String,
        width: Int,
    ): View {
        var shot: ByteArray? = null
        val report = tools.verifyWebUi(target, width = width) { shot = it }
        return View(report, shot)
    }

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
    }
}
