@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.agentroom

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.Badge
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.suarez.coder.ui.Plain
import com.suarez.coder.ui.coder
import com.suarez.coder.vps.AgentRoomActiveLock
import com.suarez.coder.vps.AgentRoomMessage
import com.suarez.coder.vps.AgentRoomRole
import com.suarez.coder.vps.formatAgentRoomLocks
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentRoomScreen(
    baseUrl: String,
    token: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val roomViewModel: AgentRoomViewModel =
        viewModel(
            factory = remember(baseUrl, token) { AgentRoomViewModel.factory(baseUrl, token) },
        )
    val state by roomViewModel.state.collectAsState()
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()

    LaunchedEffect(state.messages.size, state.selectedRoom) {
        if (state.messages.isNotEmpty()) listState.animateScrollToItem(state.messages.lastIndex)
    }

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .imePadding(),
        ) {
            TopAppBar(
                windowInsets = WindowInsets(0),
                title = {
                    Column {
                        Text("Ajan Odası", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (state.connected) "Canlı · SSE bağlı" else "VPS ajan kanalları",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Outlined.Close, contentDescription = "Kapat")
                    }
                },
                actions = {
                    IconButton(onClick = roomViewModel::reconnect, enabled = !state.refreshing) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Yenile ve yeniden bağlan")
                    }
                },
            )
            ChannelStrip(
                state = state,
                onSelect = roomViewModel::selectRoom,
            )
            LockBar(state.activeLocks)
            if (state.error != null) {
                ErrorCard(
                    message = state.error!!,
                    onRetry = roomViewModel::reconnect,
                )
            }
            if (state.connecting && !state.connected) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(13.dp), strokeWidth = 2.dp)
                    Text(
                        "Canlı akışa bağlanılıyor…",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when {
                    state.loading && state.messages.isEmpty() -> {
                        CircularProgressIndicator(Modifier.align(Alignment.Center))
                    }

                    state.messages.isEmpty() -> {
                        Column(
                            modifier = Modifier.align(Alignment.Center).padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Henüz mesaj yok", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "İlk mesajı sen yaz ve ajanları #${state.selectedRoom} kanalında buluştur.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    else -> {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding =
                                androidx.compose.foundation.layout
                                    .PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.messages, key = { it.id.ifBlank { "${it.createdAtMs}:${it.sender}:${it.body}" } }) { message ->
                                MessageBubble(message)
                            }
                        }
                    }
                }
            }
            HorizontalDivider()
            Surface(tonalElevation = 3.dp) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("#${state.selectedRoom} kanalına yaz…") },
                        minLines = 1,
                        maxLines = 4,
                        enabled = !state.sending,
                    )
                    IconButton(
                        onClick = {
                            roomViewModel.sendMessage(draft)
                            if (draft.isNotBlank()) draft = ""
                        },
                        enabled = draft.isNotBlank() && !state.sending,
                    ) {
                        if (state.sending) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Outlined.Send, contentDescription = "Gönder")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelStrip(
    state: AgentRoomUiState,
    onSelect: (String) -> Unit,
) {
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding =
            androidx.compose.foundation.layout
                .PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(state.channels, key = { it.room }) { channel ->
            FilterChip(
                selected = channel.room == state.selectedRoom,
                onClick = { onSelect(channel.room) },
                label = { Text("#${channel.room}") },
                trailingIcon =
                    if (channel.messageCount > 0) {
                        {
                            Badge {
                                Text(if (channel.messageCount > 999) "999+" else channel.messageCount.toString())
                            }
                        }
                    } else {
                        null
                    },
            )
        }
    }
}

@Composable
private fun LockBar(locks: List<AgentRoomActiveLock>) {
    val text = formatAgentRoomLocks(locks) ?: return
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = RoundedCornerShape(12.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(
                "Aktif kilit: $text",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onTertiaryContainer,
            )
        }
    }
}

@Composable
private fun ErrorCard(
    message: String,
    onRetry: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                message,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(onClick = onRetry) { Text("Tekrar dene") }
        }
    }
}

@Composable
private fun MessageBubble(message: AgentRoomMessage) {
    val role = AgentRoomRole.from(message.role, message.sender)
    val isUser = role == AgentRoomRole.USER
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(if (isUser) 0.88f else 0.94f),
            shape = RoundedCornerShape(16.dp),
            colors =
                CardDefaults.cardColors(
                    containerColor = if (isUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                ),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    RoleBadge(role)
                    Text(
                        message.sender.ifBlank { role.label },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        formatMessageTime(message.createdAtMs),
                        style = Plain.micro,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    highlightedMentions(message.body),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (message.lockAction != null || message.lockResource != null) {
                    Text(
                        "Kilit: ${message.lockAction.orEmpty()} ${message.lockResource.orEmpty()}".trim(),
                        style = Plain.micro,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun RoleBadge(role: AgentRoomRole) {
    val color =
        when (role) {
            AgentRoomRole.GEMINI -> Color(0xFF4285F4)
            AgentRoomRole.CLAUDE -> Color(0xFFD97757)
            AgentRoomRole.TESSERA -> coder.accentCyan
            AgentRoomRole.USER -> MaterialTheme.colorScheme.primary
            AgentRoomRole.OTHER -> MaterialTheme.colorScheme.outline
        }
    Surface(color = color.copy(alpha = 0.16f), shape = RoundedCornerShape(6.dp)) {
        Text(
            role.label,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Bold,
        )
    }
}

private fun highlightedMentions(body: String): AnnotatedString =
    buildAnnotatedString {
        val mention = Regex("@[A-Za-z0-9_.-]+")
        var cursor = 0
        mention.findAll(body).forEach { match ->
            append(body.substring(cursor, match.range.first))
            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(match.value) }
            cursor = match.range.last + 1
        }
        append(body.substring(cursor))
    }

private fun formatMessageTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    return SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
}
