package com.suarez.coder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.RunnerAbilities
import com.suarez.coder.mcp.McpPaste
import com.suarez.coder.mcp.McpRegistry
import com.suarez.coder.mcp.McpServerConfig
import com.suarez.coder.ui.components.DisclosureSection
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import java.util.Locale

/** What the server said about the state of things, with a way to ask again. */
@Composable
private fun RunnerState(ctl: AbilitiesController) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            ctl.problem ?: if (ctl.isBusy) "Sunucuya soruluyor…" else "Sunucuyla eşit",
            style = MaterialTheme.typography.bodySmall,
            color = if (ctl.problem != null) coder.warn else coder.muted,
            modifier = Modifier.weight(1f),
        )
        if (ctl.isBusy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        } else {
            IconButton(onClick = { ctl.refresh() }) { Icon(Icons.Outlined.Refresh, "Yenile", tint = coder.muted) }
        }
    }
}

// ---- Araç Kutusu ----

/** The programs that jobs installed on the server for all later jobs. */
@Composable
internal fun ToolboxPage(
    vm: ChatViewModel,
    /** Goes to the chat, where the wish already stands in the message box. */
    onTryInChat: (String) -> Unit,
) {
    val ctl = vm.abilitiesCtl
    LaunchedEffect(Unit) { ctl.refresh() }
    ToolboxContent(ctl.there?.tools, onRemove = { ctl.remove(it) }, onTryInChat = onTryInChat, state = { RunnerState(ctl) })
}

@Composable
internal fun ToolboxContent(
    /** Null while nothing is known. */
    tools: List<RunnerAbilities.Tool>?,
    onRemove: (String) -> Unit,
    onTryInChat: (String) -> Unit,
    state: @Composable () -> Unit = {},
) {
    var leaving by remember { mutableStateOf<RunnerAbilities.Tool?>(null) }
    Text(
        "Sohbette bir aracın adresini ver, Tessera onu sunucuya kursun, denesin ve sonraki işlerde kendiliğinden kullansın. Araçlar projenin içine girmez.",
        style = MaterialTheme.typography.bodyMedium,
        color = coder.muted,
    )
    Group {
        state()
        if (tools.isNullOrEmpty()) {
            Text(if (tools == null) "Kurulu araçlar henüz bilinmiyor." else "Kutu boş.", style = MaterialTheme.typography.bodyLarge)
        }
        tools.orEmpty().forEachIndexed { i, tool ->
            if (i > 0) HorizontalDivider(color = coder.border)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(tool.name, style = MaterialTheme.typography.titleSmall)
                    if (tool.about.isNotBlank()) Text(tool.about, style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    Text(
                        (tool.commands.take(MAX_COMMANDS) + sizeText(tool.bytes)).joinToString(" · "),
                        style = Mono.tiny,
                        color = coder.muted,
                    )
                }
                IconButton(onClick = { leaving = tool }) { Icon(Icons.Outlined.Delete, "${tool.name} aracını sil", tint = coder.muted) }
            }
        }
    }
    Group {
        Title("Bir araç ekle")
        for ((label, wish) in TOOL_WISHES) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable { onTryInChat(wish) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                Text("Sohbete yaz", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
        }
        Text(
            "Araçlar sunucunda tam yetkiyle çalışır. Yalnızca güvendiğin adresleri ver.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
    }
    leaving?.let { tool ->
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text("${tool.name} silinsin mi?") },
            text = { Text("Sunucudan kaldırılır (${sizeText(tool.bytes)}). Gerekirse yeniden kurulabilir.") },
            confirmButton = {
                TextButton(onClick = {
                    onRemove(tool.name)
                    leaving = null
                }) { Text("Sil", color = coder.warn) }
            },
            dismissButton = { TextButton(onClick = { leaving = null }) { Text("Vazgeç") } },
        )
    }
}

private fun sizeText(bytes: Long): String = if (bytes < MB) "${(bytes + KB - 1) / KB} KB" else String.format(Locale.forLanguageTag("tr"), "%.0f MB", bytes.toDouble() / MB)

private const val KB = 1024L
private const val MB = 1024L * 1024
private const val MAX_COMMANDS = 3

private val TOOL_WISHES =
    listOf(
        "Kendi aracım (adresini yaz)" to "Şu aracı araç kutusuna ekle ve bir kez dene: https://",
        "Obscura: ekransız tarayıcı" to "Şu aracı araç kutusuna ekle ve example.com üzerinde bir kez dene: https://github.com/h4ckf0r0day/obscura",
        "ast-grep: kodu yapısına göre arar" to "Şu aracı araç kutusuna ekle ve bir kez dene: https://github.com/ast-grep/ast-grep",
        "yt-dlp: video ve altyazı indirir" to "Şu aracı araç kutusuna ekle ve sürümünü yazdırarak dene: https://github.com/yt-dlp/yt-dlp",
    )

// ---- Bağlı hizmetler (MCP) ----

/** The MCP servers of the user. Those kept here run on the server, for every job. */
@Composable
internal fun ServicesPage(vm: ChatViewModel) {
    val s = vm.settings
    val ctl = vm.abilitiesCtl
    var servers by remember { mutableStateOf(McpRegistry.serversFromJson(s.mcpServers)) }
    LaunchedEffect(Unit) { ctl.refresh() }

    fun keep(next: List<McpServerConfig>) {
        servers = next
        s.mcpServers = McpRegistry.serversToJson(next)
        vm.refreshSettings()
        ctl.changed()
        // The loop on the phone asks the servers itself.
        if (!vm.talksOnRunner()) vm.discoverMcpTools()
    }

    ServicesContent(
        servers = servers,
        there = ctl.there?.services?.associateBy { it.name }.orEmpty(),
        onKeep = ::keep,
        onAskAgain = { ctl.askAgain(it) },
        state = { RunnerState(ctl) },
    )
    DisclosureSection("Telefon modunda belge araması") {
        Text(
            "Bu iki ayar yalnızca Tessera sunucu olmadan, telefonda çalışırken kullanılır.",
            style = MaterialTheme.typography.bodySmall,
            color = coder.muted,
        )
        TextSetting("Context7 anahtarı (isteğe bağlı)", s.context7Key, secret = true) { s.context7Key = it }
        TextSetting("llms.txt veya belge adresi", s.docsLlmsUrl, mono = true, placeholder = "https://…") { s.docsLlmsUrl = it }
        TextButton(onClick = { vm.clearDocsCache() }) { Text("Belge önbelleğini temizle") }
        vm.mcpDiscoveryStatus?.let { Text(it, style = Mono.tiny, color = coder.muted) }
    }
}

@Composable
internal fun ServicesContent(
    servers: List<McpServerConfig>,
    /** What the server knows, by name. */
    there: Map<String, RunnerAbilities.Service>,
    onKeep: (List<McpServerConfig>) -> Unit,
    onAskAgain: (String) -> Unit,
    state: @Composable () -> Unit = {},
) {
    Text(
        "Tessera'nın işlerde kullanabileceği dış hizmetler: belgeler, kod arama, takvim, veritabanı… Çoğu sitede \"MCP\" adıyla geçer.",
        style = MaterialTheme.typography.bodyMedium,
        color = coder.muted,
    )
    if (servers.isNotEmpty()) {
        Group {
            state()
            servers.sortedBy { it.name.lowercase() }.forEachIndexed { i, server ->
                if (i > 0) HorizontalDivider(color = coder.border)
                ServiceRow(
                    server,
                    there[McpPaste.nameOf(server.name)],
                    onChange = { next -> onKeep(servers.map { if (it.name == server.name) next else it }) },
                    onRemove = { onKeep(servers.filterNot { it.name == server.name }) },
                    onAskAgain = { onAskAgain(McpPaste.nameOf(server.name)) },
                )
            }
        }
    }
    AddService { found -> onKeep(servers.filterNot { old -> found.any { it.name.equals(old.name, true) } } + found) }
    val more = SUGGESTIONS.filter { idea -> servers.none { it.endpointUrl == idea.url } }
    if (more.isNotEmpty()) {
        Group {
            Title("Anahtarsız hazır hizmetler")
            for (idea in more) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(idea.name, style = MaterialTheme.typography.bodyLarge)
                        Text(idea.about, style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    }
                    IconButton(onClick = { onKeep(servers + McpServerConfig(McpPaste.nameOf(idea.name), idea.url, readOnly = false)) }) {
                        Icon(Icons.Outlined.Add, "${idea.name} ekle", tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun ServiceRow(
    server: McpServerConfig,
    known: RunnerAbilities.Service?,
    onChange: (McpServerConfig) -> Unit,
    onRemove: () -> Unit,
    onAskAgain: () -> Unit,
) {
    var isOpen by remember(server.name) { mutableStateOf(server.lacksKey()) }
    val (text, color) =
        when {
            !server.enabled -> "Kapalı" to coder.muted
            server.lacksKey() -> "Anahtarını bekliyor" to coder.warn
            known == null -> "Sunucu henüz bağlanmadı" to coder.muted
            known.error.isNotBlank() -> "Bağlanamadı" to coder.warn
            known.tools.isEmpty() && known.withheld > 0 -> "Araçları değişiklik izni bekliyor" to coder.warn
            else -> "${known.tools.size} araç hazır" to TesseraSpatialPalette.SuccessEmerald
        }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(10.dp)).clickable { isOpen = !isOpen }.testTag("service_${server.name}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(color))
            Column(Modifier.weight(1f)) {
                Text(server.name, style = MaterialTheme.typography.titleSmall)
                Text(text, style = MaterialTheme.typography.bodySmall, color = if (color == coder.warn) color else coder.muted)
            }
            Text(if (isOpen) "Kapat" else "Ayarla", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        if (!isOpen) return@Column
        Text(
            server.endpointUrl.ifBlank { (listOf(server.stdioCommand) + server.stdioArgs).joinToString(" ") },
            style = Mono.tiny,
            color = coder.muted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (known != null && known.error.isNotBlank()) Text(known.error, style = MaterialTheme.typography.bodySmall, color = coder.warn)
        if (known != null && known.tools.isNotEmpty()) Text(known.tools.joinToString(", "), style = Mono.tiny, color = coder.muted, maxLines = 6, overflow = TextOverflow.Ellipsis)
        for ((key, value) in server.env) SecretSetting(key, value) { onChange(server.copy(env = server.env + (key to it.trim()))) }
        for ((key, value) in server.headers) SecretSetting(key, value) { onChange(server.copy(headers = server.headers + (key to it.trim()))) }
        if (server.endpointUrl.isNotBlank()) {
            TextSetting("Authorization başlığı (gerekiyorsa)", server.authHeader.orEmpty(), secret = true, placeholder = "Bearer …") {
                onChange(server.copy(authHeader = it.trim().ifBlank { null }))
            }
        }
        SwitchSetting("Açık", "Kapalıyken işler bu hizmeti görmez", server.enabled) { onChange(server.copy(enabled = it)) }
        SwitchSetting(
            "Değişiklik yapabilsin",
            when (val held = known?.withheld ?: 0) {
                0 -> "Sormadan kayıt açma, gönderme ve silme gibi araçları da kullanır"
                else -> "$held araç buna bağlı. Açarsan Tessera onları sormadan kullanır"
            },
            !server.readOnly,
        ) { onChange(server.copy(readOnly = !it)) }
        Row {
            TextButton(onClick = onAskAgain, enabled = server.enabled) { Text("Yeniden bağlan") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRemove) { Text("Sil", color = coder.warn) }
        }
    }
}

/** A key; what the copied settings only hold a place for shows as a hint in an empty field. */
@Composable
private fun SecretSetting(
    name: String,
    value: String,
    onSave: (String) -> Unit,
) {
    val isMissing = PLACEHOLDER.containsMatchIn(value)
    TextSetting(name, if (isMissing) "" else value, secret = true, placeholder = value.takeIf { isMissing } ?: "Anahtarı buraya yapıştır", onSave = onSave)
}

/** A key that the copied settings leave to the reader, such as `<YOUR_TOKEN>` or an empty text. */
private fun McpServerConfig.lacksKey(): Boolean = (env.values + headers.values + listOfNotNull(authHeader)).any { it.isBlank() || PLACEHOLDER.containsMatchIn(it) }

private val PLACEHOLDER = Regex("<[^>]+>|\\$\\{[^}]+}|(?i)\\byour[-_ ]")

@Composable
private fun AddService(onAdd: (List<McpServerConfig>) -> Unit) {
    var text by remember { mutableStateOf("") }
    val found = remember(text) { McpPaste.parse(text) }
    Group {
        Title("Hizmet ekle")
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text("Adres, komut veya JSON yapıştır") },
            supportingText = {
                Text(
                    when {
                        text.isBlank() -> "Hizmetin sayfasındaki \"mcpServers\" bölümünü olduğu gibi yapıştırabilirsin."
                        found.isEmpty() -> "Burada bir hizmet bulamadım. Adres https:// ile, komut npx veya uvx ile başlar."
                        else -> found.joinToString(", ") { it.name } + " bulundu"
                    },
                    color = if (text.isNotBlank() && found.isEmpty()) coder.warn else coder.muted,
                )
            },
            textStyle = Mono.body,
            minLines = 2,
            maxLines = 8,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth().testTag("service_paste"),
        )
        Button(
            onClick = {
                onAdd(found)
                text = ""
            },
            enabled = found.isNotEmpty(),
        ) { Text(if (found.size > 1) "${found.size} hizmeti ekle" else "Ekle") }
    }
}

private class Suggestion(
    val name: String,
    val about: String,
    val url: String,
)

/** They answer without a key and change nothing. */
private val SUGGESTIONS =
    listOf(
        Suggestion("Context7", "Kütüphanelerin güncel belgeleri ve örnekleri", "https://mcp.context7.com/mcp"),
        Suggestion("DeepWiki", "Herkese açık bir GitHub deposuna soru sorar", "https://mcp.deepwiki.com/mcp"),
        Suggestion("Grep", "Bir milyondan fazla açık depoda kod arar", "https://mcp.grep.app"),
        Suggestion("AWS", "AWS ve Bedrock belgeleri", "https://knowledge-mcp.global.api.aws"),
        Suggestion("Cloudflare", "Cloudflare belgeleri", "https://docs.mcp.cloudflare.com/mcp"),
        Suggestion("Microsoft Learn", "Microsoft ve Azure belgeleri", "https://learn.microsoft.com/api/mcp"),
    )
