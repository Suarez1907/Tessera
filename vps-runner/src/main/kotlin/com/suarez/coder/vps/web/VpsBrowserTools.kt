package com.suarez.coder.vps.web

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Result of one browser tool call. [error] non-null means the action did not complete; [errorCode] is a short
 * machine-readable reason such as `ssrf_blocked`, `playwright_unavailable` or `timeout`.
 */
data class BrowserResult(
    val operation: String,
    val url: String,
    val finalUrl: String = url,
    val title: String = "",
    val text: String = "",
    val truncated: Boolean = false,
    val screenshotPath: String? = null,
    val screenshotBytes: Long? = null,
    val blockedRequests: Int = 0,
    val errorCode: String? = null,
    val error: String? = null,
)

/** Raw result of one runner process. [stdoutTruncated] is set when stdout passed the byte cap and was cut. */
data class BrowserProcessOutput(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
    val stdoutTruncated: Boolean = false,
)

/**
 * Runs the Node browser script. Tests inject a fake that returns canned output, so no Node or Chromium is needed.
 * [run] throws [IOException] when the executable cannot start.
 */
fun interface BrowserProcessRunner {
    fun run(
        command: List<String>,
        stdin: String,
        timeoutMs: Long,
        maxStdoutBytes: Int,
    ): BrowserProcessOutput
}

/** Production runner: [ProcessBuilder] with an argument list, so no shell parses the model's input. */
object SystemBrowserProcessRunner : BrowserProcessRunner {
    private const val MAX_STDERR_BYTES = 16 * 1024
    private const val JOIN_MS = 5_000L

    override fun run(
        command: List<String>,
        stdin: String,
        timeoutMs: Long,
        maxStdoutBytes: Int,
    ): BrowserProcessOutput {
        val process = ProcessBuilder(command).start()
        val stdoutCapture = BoundedCapture(maxStdoutBytes)
        val stderrCapture = BoundedCapture(MAX_STDERR_BYTES)
        val outReader = thread(isDaemon = true) { process.inputStream.use { stdoutCapture.consume(it) } }
        val errReader = thread(isDaemon = true) { process.errorStream.use { stderrCapture.consume(it) } }
        try {
            process.outputStream.use { it.write(stdin.toByteArray(Charsets.UTF_8)) }
        } catch (_: IOException) {
            // The process exited before reading stdin. Its exit code and stderr explain why.
        }
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            // Chromium runs as a child of node. Kill it too, or it outlives the timed-out action.
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            process.waitFor(JOIN_MS, TimeUnit.MILLISECONDS)
        }
        outReader.join(JOIN_MS)
        errReader.join(JOIN_MS)
        return BrowserProcessOutput(
            exitCode = if (finished) process.exitValue() else -1,
            stdout = stdoutCapture.text(),
            stderr = stderrCapture.text(),
            timedOut = !finished,
            stdoutTruncated = stdoutCapture.truncated,
        )
    }

    private class BoundedCapture(private val maxBytes: Int) {
        private val buffer = ByteArrayOutputStream()

        @Volatile
        var truncated = false
            private set

        fun consume(input: InputStream) {
            val chunk = ByteArray(8192)
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                synchronized(buffer) {
                    val room = (maxBytes - buffer.size()).coerceAtLeast(0)
                    val keep = minOf(n, room)
                    buffer.write(chunk, 0, keep)
                    if (keep < n) truncated = true
                }
            }
        }

        fun text(): String = synchronized(buffer) { buffer.toString(Charsets.UTF_8) }
    }
}

/**
 * Headless Playwright browser tools: `browser_open`, `browser_interact` and `browser_screenshot`.
 *
 * Each call starts one Node process that runs [NODE_RUNNER_SCRIPT] with Playwright and headless Chromium. The
 * model's values go in as JSON on stdin. They never reach a shell or the command line.
 *
 * SSRF: the target URL is checked with [VpsWebTools.assertSafeUrl] before Node starts. The Node script also
 * checks every request the page makes, including redirects, subresources and fetches, and blocks private or
 * loopback targets. DNS is resolved twice (here and in Chromium), so a DNS-rebinding attack could still get past
 * the check. Treat this as defense in depth, not an isolation boundary.
 *
 * Missing Node, Playwright or Chromium returns a structured error instead of throwing.
 */
class VpsBrowserTools(
    private val runner: BrowserProcessRunner = SystemBrowserProcessRunner,
    private val screenshotRoot: File = File(System.getProperty("java.io.tmpdir"), "tessera-browser-screenshots"),
    private val nodeCommand: String = "node",
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val resolver: (String) -> List<InetAddress> = VpsWebTools.SYSTEM_RESOLVER,
) {
    /** Loads [url] in headless Chromium and returns its title and visible text. */
    fun open(
        url: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): BrowserResult = navigate(TOOL_OPEN, url, maxChars, op = "open", extra = emptyMap())

    /** Loads [url], then runs [action]: `click` or `type` on [selector], or `read` a [selector] or the page body. */
    fun interact(
        url: String,
        action: String,
        selector: String? = null,
        text: String? = null,
        maxChars: Int = DEFAULT_MAX_CHARS,
    ): BrowserResult {
        val act = action.trim().lowercase()
        if (act !in INTERACT_ACTIONS) {
            return failure(TOOL_INTERACT, url, "invalid_argument", "action must be one of: click, type, read")
        }
        val sel = selector?.trim()?.takeIf { it.isNotEmpty() }
        if (act != "read" && sel == null) {
            return failure(TOOL_INTERACT, url, "invalid_argument", "selector is required for action '$act'")
        }
        if (sel != null && (sel.length > MAX_SELECTOR_CHARS || sel.any { it.isISOControl() })) {
            return failure(TOOL_INTERACT, url, "invalid_argument", "selector is empty, too long, or has control characters")
        }
        if (act == "type" && text.isNullOrEmpty()) {
            return failure(TOOL_INTERACT, url, "invalid_argument", "text is required for action 'type'")
        }
        if (text != null && text.length > MAX_TEXT_CHARS) {
            return failure(TOOL_INTERACT, url, "invalid_argument", "text is longer than $MAX_TEXT_CHARS characters")
        }
        return navigate(
            TOOL_INTERACT,
            url,
            maxChars,
            op = "interact",
            extra = mapOf("action" to act, "selector" to (sel ?: ""), "text" to (text ?: "")),
        )
    }

    /** Saves a PNG of [url] to [outputPath], a relative `.png` path under the screenshot root. */
    fun screenshot(
        url: String,
        outputPath: String,
    ): BrowserResult {
        val target = resolveScreenshotFile(outputPath)
            ?: return failure(
                TOOL_SCREENSHOT,
                url,
                "invalid_argument",
                "outputPath must be a relative path ending in .png inside the screenshot folder",
            )
        val relative = target.relativeTo(screenshotRoot.canonicalFile).path
        val result = navigate(
            TOOL_SCREENSHOT,
            url,
            DEFAULT_MAX_CHARS,
            op = "screenshot",
            extra = mapOf("outputPath" to target.path),
            beforeRun = { target.parentFile.mkdirs() },
        )
        if (result.error != null) return result
        if (!target.isFile || target.length() == 0L) {
            return failure(TOOL_SCREENSHOT, url, "browser_error", "Playwright reported success but no screenshot was written")
        }
        return result.copy(screenshotPath = relative, screenshotBytes = target.length())
    }

    private fun navigate(
        tool: String,
        url: String,
        maxChars: Int,
        op: String,
        extra: Map<String, String>,
        beforeRun: () -> Unit = {},
    ): BrowserResult {
        val target = url.trim()
        if (target.isEmpty() || target.length > MAX_URL_CHARS) {
            return failure(tool, target, "invalid_argument", "url is empty or longer than $MAX_URL_CHARS characters")
        }
        try {
            VpsWebTools.assertSafeUrl(target, resolver)
        } catch (e: SecurityException) {
            return failure(tool, target, "ssrf_blocked", e.message ?: "URL blocked")
        }
        val limit = maxChars.coerceIn(MIN_MAX_CHARS, MAX_MAX_CHARS)
        val input =
            JSONObject(extra)
                .put("op", op)
                .put("url", target)
                .put("maxChars", limit)
                .put("timeoutMs", (timeoutMs - NODE_TIMEOUT_MARGIN_MS).coerceAtLeast(MIN_NODE_TIMEOUT_MS))
        beforeRun()
        val output =
            try {
                runner.run(listOf(nodeCommand, "-e", NODE_RUNNER_SCRIPT), input.toString(), timeoutMs, MAX_STDOUT_BYTES)
            } catch (e: IOException) {
                return failure(
                    tool,
                    target,
                    "node_unavailable",
                    "Node.js could not start ('$nodeCommand'). The browser tools need Node.js with Playwright installed.",
                )
            }
        return parse(tool, target, output, limit)
    }

    private fun parse(
        tool: String,
        target: String,
        output: BrowserProcessOutput,
        limit: Int,
    ): BrowserResult {
        if (output.timedOut) {
            return failure(tool, target, "timeout", "Browser action timed out after ${timeoutMs / 1000} seconds.")
        }
        if (output.stdoutTruncated) {
            return failure(tool, target, "output_too_large", "Browser output exceeded $MAX_STDOUT_BYTES bytes.")
        }
        val lastLine = output.stdout.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        val json = lastLine?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (json == null) {
            val stderrTail = output.stderr.trim().takeLast(MAX_MESSAGE_CHARS)
            return failure(
                tool,
                target,
                "browser_error",
                "Browser process exited with code ${output.exitCode} without a result. $stderrTail".trim(),
            )
        }
        if (!json.optBoolean("ok", false)) {
            val code = json.optString("code", "browser_error").ifBlank { "browser_error" }
            val message = json.optString("message", "Browser action failed.").take(MAX_MESSAGE_CHARS)
            return failure(tool, target, code, CHROMIUM_HINT.takeIf { code == "chromium_unavailable" } ?: message)
        }
        val rawText = json.optString("text", "")
        val text = if (rawText.length > limit) rawText.take(limit).trimEnd() else rawText
        return BrowserResult(
            operation = tool,
            url = target,
            finalUrl = json.optString("finalUrl", target),
            title = json.optString("title", ""),
            text = text,
            truncated = json.optBoolean("truncated", false) || rawText.length > limit,
            blockedRequests = json.optInt("blockedRequests", 0),
        )
    }

    /**
     * Maps [outputPath] to a file inside [screenshotRoot]. Absolute paths, `..` segments, symlinks that point
     * outside the root, and names that do not end in `.png` are rejected.
     */
    internal fun resolveScreenshotFile(outputPath: String): File? {
        val name = outputPath.trim()
        if (name.isEmpty() || name.length > MAX_PATH_CHARS) return null
        if (!name.endsWith(".png", ignoreCase = true)) return null
        if (File(name).isAbsolute || name.contains('\\') || name.any { it.isISOControl() }) return null
        val root = screenshotRoot.canonicalFile
        val resolved = File(root, name).canonicalFile
        return resolved.takeIf { it.path.startsWith(root.path + File.separator) }
    }

    private fun failure(
        tool: String,
        url: String,
        code: String,
        message: String,
    ) = BrowserResult(operation = tool, url = url, finalUrl = url, errorCode = code, error = message)

    companion object {
        const val TOOL_OPEN = "browser_open"
        const val TOOL_INTERACT = "browser_interact"
        const val TOOL_SCREENSHOT = "browser_screenshot"
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val DEFAULT_MAX_CHARS = 8_000
        const val MIN_MAX_CHARS = 200
        const val MAX_MAX_CHARS = 20_000
        const val MAX_URL_CHARS = 2_048
        const val MAX_SELECTOR_CHARS = 300
        const val MAX_TEXT_CHARS = 1_000
        const val MAX_PATH_CHARS = 200
        const val MAX_STDOUT_BYTES = 256 * 1024
        const val MAX_MESSAGE_CHARS = 300
        const val NODE_TIMEOUT_MARGIN_MS = 10_000L
        const val MIN_NODE_TIMEOUT_MS = 5_000L
        val INTERACT_ACTIONS: Set<String> = setOf("click", "type", "read")

        private const val CHROMIUM_HINT =
            "Chromium for Playwright is not installed. Install it on the VPS with: npx playwright install chromium"

        /**
         * Node script run with `node -e`. It reads one JSON object from stdin and writes one JSON line to stdout.
         * Its SSRF rules mirror [VpsWebTools.isBlockedAddress]. They are a little stricter: all of 224.0.0.0/4 is
         * blocked, not only multicast. The script must not contain a dollar sign, because it is a Kotlin raw string.
         */
        internal val NODE_RUNNER_SCRIPT =
            """
            'use strict';
            const net = require('net');
            const dns = require('dns').promises;

            function emit(obj) {
              process.stdout.write(JSON.stringify(obj) + '\n');
            }

            function firstLine(s) {
              return String(s).split('\n')[0].slice(0, 300);
            }

            class BlockedError extends Error {}

            function blockedIp(ip) {
              const version = net.isIP(ip);
              if (version === 4) {
                const parts = ip.split('.').map(Number);
                const a = parts[0];
                const b = parts[1];
                return a === 0 || a === 10 || a === 127 || a >= 224 ||
                  (a === 100 && b >= 64 && b <= 127) ||
                  (a === 169 && b === 254) ||
                  (a === 172 && b >= 16 && b <= 31) ||
                  (a === 192 && b === 168);
              }
              if (version === 6) {
                const l = ip.toLowerCase();
                if (l.startsWith('::ffff:')) return blockedIp(l.slice(7));
                return l === '::' || l === '::1' || /^f[cd]/.test(l) || /^fe[89a-f]/.test(l) || l.startsWith('ff');
              }
              return true;
            }

            async function assertPublicHost(hostname) {
              let host = hostname.toLowerCase();
              if (host.charAt(0) === '[') host = host.slice(1, -1);
              if (host === 'localhost' || host.endsWith('.localhost')) throw new BlockedError('localhost is blocked');
              if (net.isIP(host)) {
                if (blockedIp(host)) throw new BlockedError('private address is blocked');
                return;
              }
              const addresses = await dns.lookup(host, { all: true });
              if (addresses.length === 0 || addresses.some((a) => blockedIp(a.address))) {
                throw new BlockedError('host resolves to a private address');
              }
            }

            function makeGuard(state) {
              return async (route) => {
                let url;
                try {
                  url = new URL(route.request().url());
                } catch (e) {
                  state.blocked += 1;
                  return route.abort('blockedbyclient');
                }
                if (url.protocol === 'data:' || url.protocol === 'blob:') return route.continue();
                if (url.protocol !== 'http:' && url.protocol !== 'https:') {
                  state.blocked += 1;
                  return route.abort('blockedbyclient');
                }
                try {
                  await assertPublicHost(url.hostname);
                } catch (e) {
                  state.blocked += 1;
                  return route.abort('blockedbyclient');
                }
                return route.continue();
              };
            }

            function loadPlaywright() {
              const candidates = [process.env.TESSERA_PLAYWRIGHT_PATH, 'playwright', 'playwright-core'];
              for (const name of candidates) {
                if (!name) continue;
                try {
                  return require(name);
                } catch (e) {
                  // Try the next candidate.
                }
              }
              return null;
            }

            async function main() {
              const chunks = [];
              process.stdin.setEncoding('utf8');
              for await (const chunk of process.stdin) chunks.push(chunk);
              let input;
              try {
                input = JSON.parse(chunks.join(''));
              } catch (e) {
                return emit({ ok: false, code: 'browser_error', message: 'Runner input is not valid JSON.' });
              }

              const pw = loadPlaywright();
              if (!pw) {
                return emit({
                  ok: false,
                  code: 'playwright_unavailable',
                  message: 'Playwright is not installed for Node. Install it where Node can find it (for example: npm install playwright), or set TESSERA_PLAYWRIGHT_PATH to the package folder.',
                });
              }

              const sandboxArgs = ['--disable-dev-shm-usage'];
              if (typeof process.getuid === 'function' && process.getuid() === 0) sandboxArgs.push('--no-sandbox');

              let browser;
              try {
                browser = await pw.chromium.launch({ headless: true, args: sandboxArgs });
              } catch (e) {
                const full = String((e && e.message) || e);
                if (/Executable doesn't exist|playwright install/i.test(full)) {
                  return emit({
                    ok: false,
                    code: 'chromium_unavailable',
                    message: 'Chromium for Playwright is not installed.',
                  });
                }
                return emit({ ok: false, code: 'browser_error', message: firstLine(full) });
              }

              const state = { blocked: 0 };
              let result;
              try {
                const context = await browser.newContext({
                  viewport: { width: 1280, height: 800 },
                  serviceWorkers: 'block',
                  acceptDownloads: false,
                });
                await context.route('**/*', makeGuard(state));
                const page = await context.newPage();
                page.setDefaultTimeout(input.timeoutMs);
                page.setDefaultNavigationTimeout(input.timeoutMs);

                try {
                  await page.goto(input.url, { waitUntil: 'domcontentloaded' });
                } catch (e) {
                  if (state.blocked > 0) throw new BlockedError('navigation was blocked by the SSRF guard');
                  throw e;
                }
                await page.waitForLoadState('load', { timeout: 5000 }).catch(() => {});

                if (input.op === 'interact') {
                  if (input.action === 'click') await page.click(input.selector);
                  if (input.action === 'type') await page.fill(input.selector, input.text);
                  await page.waitForLoadState('domcontentloaded', { timeout: 5000 }).catch(() => {});
                }
                if (input.op === 'screenshot') {
                  await page.screenshot({ path: input.outputPath, type: 'png' });
                }

                let text;
                if (input.op === 'interact' && input.action === 'read' && input.selector) {
                  text = await page.innerText(input.selector);
                } else {
                  text = await page.evaluate(() => (document.body ? document.body.innerText : ''));
                }
                const full = String(text || '');
                const truncated = full.length > input.maxChars;
                result = {
                  ok: true,
                  op: input.op,
                  finalUrl: page.url(),
                  title: await page.title(),
                  text: truncated ? full.slice(0, input.maxChars) : full,
                  truncated: truncated,
                  blockedRequests: state.blocked,
                };
              } catch (e) {
                if (e instanceof BlockedError) {
                  result = { ok: false, code: 'ssrf_blocked', message: e.message };
                } else {
                  const code = e && e.name === 'TimeoutError' ? 'timeout' : 'browser_error';
                  result = { ok: false, code: code, message: firstLine((e && e.message) || e) };
                }
              } finally {
                await browser.close().catch(() => {});
              }
              emit(result);
            }

            main()
              .then(() => process.exit(0))
              .catch((e) => {
                emit({ ok: false, code: 'browser_error', message: firstLine((e && e.message) || e) });
                process.exit(1);
              });
            """.trimIndent()
    }
}

/** Text the model sees for a successful call. Errors keep the error code so the model can explain them. */
fun BrowserResult.render(): String {
    if (error != null) return "$operation failed ($errorCode): $error"
    val sb = StringBuilder()
    if (operation == VpsBrowserTools.TOOL_SCREENSHOT) {
        sb
            .append("Screenshot of ")
            .append(finalUrl)
            .append(" saved to ")
            .append(screenshotPath)
            .append(" (")
            .append(screenshotBytes)
            .append(" bytes).")
        return sb.toString()
    }
    sb.append("URL: ").append(finalUrl).append('\n')
    if (title.isNotBlank()) sb.append("Title: ").append(title).append('\n')
    if (blockedRequests > 0) sb.append("Blocked requests: ").append(blockedRequests).append('\n')
    sb.append("---\n").append(text)
    if (truncated) sb.append("\n[... content truncated ...]")
    return sb.toString()
}
