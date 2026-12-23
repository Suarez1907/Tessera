package com.suarez.coder.mcp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the pages of MCP servers tell people to copy. */
@RunWith(RobolectricTestRunner::class)
class McpPasteTest {
    private fun one(text: String) = McpPaste.parse(text).single()

    @Test
    fun theBlockForOtherAppsIsReadAsItIs() {
        val found =
            McpPaste.parse(
                """
                ```json
                {"mcpServers": {
                  "GitHub Tools": {"command": "npx", "args": ["-y", "@modelcontextprotocol/server-github"], "env": {"GITHUB_TOKEN": "<YOUR_TOKEN>"}},
                  "docs": {"type": "http", "url": "https://docs.example.com/mcp", "headers": {"Authorization": "Bearer k", "X-Team": "7"}}
                }}
                ```
                """.trimIndent(),
            )
        assertEquals(listOf("GitHub-Tools", "docs"), found.map { it.name })
        assertEquals("npx" to listOf("-y", "@modelcontextprotocol/server-github"), found[0].stdioCommand to found[0].stdioArgs)
        assertEquals(mapOf("GITHUB_TOKEN" to "<YOUR_TOKEN>"), found[0].env)
        assertEquals("Bearer k", found[1].authHeader)
        assertEquals(mapOf("X-Team" to "7"), found[1].headers)
        assertEquals("a saved one comes back whole", found, McpRegistry.serversFromJson(McpRegistry.serversToJson(found)))
    }

    @Test
    fun partsOfTheBlockWorkToo() {
        assertEquals("git", one(""""git": {"command": "uvx", "args": ["mcp-server-git"]}""").name)
        assertEquals("git", one("""{"command": "uvx", "args": ["mcp-server-git"]}""").name)
        assertEquals("linear", one("""{"servers": {"linear": {"url": "https://mcp.linear.app/mcp"}}}""").name)
    }

    @Test
    fun anAddressGetsANameFromItsHost() {
        assertEquals("deepwiki", one("https://mcp.deepwiki.com/mcp").name)
        assertEquals("grep", one(" https://mcp.grep.app ").name)
    }

    @Test
    fun aCommandIsTakenApart() {
        val found = one("KEY=abc npx -y \"@upstash/context7-mcp@latest\" --port 1")
        assertEquals("context7", found.name)
        assertEquals("npx -y @upstash/context7-mcp@latest --port 1", (listOf(found.stdioCommand) + found.stdioArgs).joinToString(" "))
        assertEquals(mapOf("KEY" to "abc"), found.env)
        val added = one("claude mcp add playwright -- npx @playwright/mcp@latest")
        assertEquals("playwright: npx @playwright/mcp@latest", "${added.name}: ${added.stdioCommand} ${added.stdioArgs.joinToString(" ")}")
        assertEquals("sentry", one("claude mcp add --transport http sentry https://mcp.sentry.dev/mcp").name)
    }

    @Test
    fun whatIsNoServerGivesNone() {
        for (text in listOf("", "merhaba", "ls -la x", "{", "{\"a\": 1}", "https://")) assertEquals(text, emptyList<McpServerConfig>(), McpPaste.parse(text))
    }
}
