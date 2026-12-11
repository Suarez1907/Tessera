package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.data.Settings
import com.suarez.coder.mcp.McpRegistry
import com.suarez.coder.mcp.McpToolInfo
import com.suarez.coder.tools.ToolRegistry
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * MCP tool discovery: initialize + tools/list on every enabled server, result saved to settings. No model call,
 * only requests to the user's own servers. An unreachable server keeps the tools it had.
 */
class McpController(
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val tools: () -> ToolRegistry,
    private val refreshSettings: () -> Unit,
) {
    var status by mutableStateOf<String?>(null)
        private set

    fun discover() {
        scope.launch(Dispatchers.IO) {
            val registry = tools().mcpRegistry()
            val servers = registry.enabled()
            if (servers.isEmpty()) {
                withContext(Dispatchers.Main) { status = "Etkin MCP sunucusu yok." }
                return@launch
            }
            withContext(Dispatchers.Main) { status = "Araçlar keşfediliyor (${servers.size} sunucu)..." }
            val client = tools().mcpClient()
            val previous = McpRegistry.toolsFromJson(settings.mcpTools)
            val found = ArrayList<McpToolInfo>()
            val lines = ArrayList<String>()
            for (server in servers) {
                runCatchingCancellable { client.discoverTools(server) }
                    .onSuccess { list ->
                        found += list
                        val writes = list.count { it.write }
                        val usable = if (server.readOnly) list.size - writes else list.size
                        lines += "${server.name}: ${list.size} araç ($usable kullanılabilir)"
                    }.onFailure { e ->
                        found += previous.filter { it.server.equals(server.name, true) }
                        lines += "${server.name}: erişilemedi (${e.message?.take(80)})"
                    }
            }
            settings.mcpTools = McpRegistry.toolsToJson(found)
            withContext(Dispatchers.Main) {
                status = lines.joinToString("\n")
                refreshSettings()
            }
        }
    }
}
