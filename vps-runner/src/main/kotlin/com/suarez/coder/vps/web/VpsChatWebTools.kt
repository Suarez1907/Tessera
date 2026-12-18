package com.suarez.coder.vps.web

import com.suarez.coder.vps.chat.ChatSource
import com.suarez.coder.vps.chat.ChatToolCall
import com.suarez.coder.vps.chat.ChatToolExecutor
import com.suarez.coder.vps.chat.ChatToolResult
import org.json.JSONObject
import java.io.File

/**
 * Chat adapters for the web and browser tools: `web_search`, `web_fetch`, `browser_open`, `browser_interact` and
 * `browser_screenshot`. [VpsHttpServer] registers [executors] by default, so chat sessions can search and browse
 * without extra setup. Model arguments are untrusted. Each adapter checks them before it calls a tool.
 */
class VpsChatWebTools(
    private val fetcher: HttpFetcher = DefaultHttpFetcher,
    private val browser: VpsBrowserTools = VpsBrowserTools(),
    private val searchMaxResults: Int = SEARCH_MAX_RESULTS,
) {
    fun executors(): Map<String, ChatToolExecutor> =
        linkedMapOf(
            "web_search" to ChatToolExecutor { call, _ -> webSearch(call) },
            "web_fetch" to ChatToolExecutor { call, _ -> webFetch(call) },
            VpsBrowserTools.TOOL_OPEN to ChatToolExecutor { call, _ -> browserOpen(call) },
            VpsBrowserTools.TOOL_INTERACT to ChatToolExecutor { call, _ -> browserInteract(call) },
            VpsBrowserTools.TOOL_SCREENSHOT to ChatToolExecutor { call, _ -> browserScreenshot(call) },
        )

    private fun webSearch(call: ChatToolCall): ChatToolResult {
        val args = parseArgs(call) ?: return invalidArguments()
        val query = requireString(args, "query", MAX_QUERY_CHARS) ?: return badArgument("query")
        val result = VpsWebTools.webSearch(query, maxResults = searchMaxResults, fetcher = fetcher)
        return ChatToolResult(
            content = result.render(),
            isError = result.error != null,
            sources = result.hits.map { ChatSource(it.title.ifBlank { it.url }, it.url) },
        )
    }

    private fun webFetch(call: ChatToolCall): ChatToolResult {
        val args = parseArgs(call) ?: return invalidArguments()
        val url = requireString(args, "url", VpsBrowserTools.MAX_URL_CHARS) ?: return badArgument("url")
        val result = VpsWebTools.webFetch(url, fetcher = fetcher)
        return ChatToolResult(
            content = result.render(),
            isError = result.error != null,
            sources = if (result.error == null) listOf(ChatSource(result.finalUrl, result.finalUrl)) else emptyList(),
        )
    }

    private fun browserOpen(call: ChatToolCall): ChatToolResult {
        val args = parseArgs(call) ?: return invalidArguments()
        val url = requireString(args, "url", VpsBrowserTools.MAX_URL_CHARS) ?: return badArgument("url")
        return browserResult(browser.open(url))
    }

    private fun browserInteract(call: ChatToolCall): ChatToolResult {
        val args = parseArgs(call) ?: return invalidArguments()
        val url = requireString(args, "url", VpsBrowserTools.MAX_URL_CHARS) ?: return badArgument("url")
        val action = requireString(args, "action", MAX_ACTION_CHARS) ?: return badArgument("action")
        val selector = optionalString(args, "selector")
        val text = optionalString(args, "text")
        return browserResult(browser.interact(url, action, selector, text))
    }

    private fun browserScreenshot(call: ChatToolCall): ChatToolResult {
        val args = parseArgs(call) ?: return invalidArguments()
        val url = requireString(args, "url", VpsBrowserTools.MAX_URL_CHARS) ?: return badArgument("url")
        val outputPath = requireString(args, "outputPath", VpsBrowserTools.MAX_PATH_CHARS) ?: return badArgument("outputPath")
        return browserResult(browser.screenshot(url, outputPath))
    }

    private fun browserResult(result: BrowserResult): ChatToolResult =
        ChatToolResult(
            content = result.render(),
            isError = result.error != null,
            sources =
                if (result.error == null && result.operation != VpsBrowserTools.TOOL_SCREENSHOT) {
                    listOf(ChatSource(result.title.ifBlank { result.finalUrl }, result.finalUrl))
                } else {
                    emptyList()
                },
        )

    private fun parseArgs(call: ChatToolCall): JSONObject? = runCatching { JSONObject(call.argumentsJson) }.getOrNull()

    private fun requireString(
        args: JSONObject,
        key: String,
        maxChars: Int,
    ): String? = optionalString(args, key)?.takeIf { it.isNotBlank() && it.length <= maxChars }?.trim()

    private fun optionalString(
        args: JSONObject,
        key: String,
    ): String? = (args.opt(key) as? String)

    private fun badArgument(name: String) = ChatToolResult("Invalid or missing argument: $name", isError = true)

    private fun invalidArguments() = ChatToolResult("Tool arguments are not a JSON object.", isError = true)

    companion object {
        const val SEARCH_MAX_RESULTS = 5
        private const val MAX_QUERY_CHARS = 300
        private const val MAX_ACTION_CHARS = 20

        /** Executors for the default chat host. Screenshots are written under [screenshotRoot]. */
        fun defaultExecutors(screenshotRoot: File): Map<String, ChatToolExecutor> =
            VpsChatWebTools(browser = VpsBrowserTools(screenshotRoot = screenshotRoot)).executors()
    }
}
