package com.suarez.coder.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraRadius
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSurfaces

/**
 * What the composer shows for a given draft and run state. Pure data, so the rules can be unit tested
 * without rendering.
 *
 * - [sendEnabled]: the idle send button. Needs a non-blank draft or at least one attachment, and no run in progress.
 * - [showStop]: a run is in progress, so the stop button replaces send.
 * - [showRedirect]: a run is in progress and the draft is non-blank. The arrow sends the draft as a live redirect.
 * - [attachmentsEnabled]: image, document, and voice buttons. They are locked during a run.
 */
data class ChatComposerState(
    val sendEnabled: Boolean,
    val showStop: Boolean,
    val showRedirect: Boolean,
    val attachmentsEnabled: Boolean,
)

fun chatComposerState(text: String, hasAttachments: Boolean, running: Boolean): ChatComposerState {
    val hasDraft = text.isNotBlank()
    return ChatComposerState(
        sendEnabled = !running && (hasDraft || hasAttachments),
        showStop = running,
        showRedirect = running && hasDraft,
        attachmentsEnabled = !running,
    )
}

/**
 * Pill-shaped chat composer. The text field grows from one line to six. Quick actions (image, document, voice)
 * sit on the bottom row next to the send button. During a run the bottom row shows stop, and a redirect arrow
 * when the draft is not blank.
 */
@Composable
fun ChatComposerBar(
    text: String,
    running: Boolean,
    hasAttachments: Boolean,
    onChange: (String) -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onPickImage: () -> Unit,
    onPickDocument: () -> Unit,
    onMic: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = chatComposerState(text, hasAttachments, running)
    val isDark = LocalIsDark.current

    Surface(
        shape = TesseraRadius.PillShape,
        color = TesseraSurfaces.elevated(isDark),
        border = BorderStroke(0.5.dp, TesseraSurfaces.hairline(isDark)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(start = 18.dp, end = 8.dp, top = 8.dp, bottom = 6.dp),
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = onChange,
                modifier = Modifier.fillMaxWidth().testTag("chat_input_field"),
                placeholder = {
                    Text(
                        "Ne yapmamı istersin?",
                        style = MaterialTheme.typography.bodyLarge,
                        color = coder.muted,
                    )
                },
                textStyle = MaterialTheme.typography.bodyLarge,
                minLines = 1,
                maxLines = 6,
                colors =
                    OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.Transparent,
                        unfocusedBorderColor = Color.Transparent,
                        disabledBorderColor = Color.Transparent,
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                    ),
            )
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                QuickActionButton(
                    icon = Icons.Outlined.Image,
                    description = "Görsel ekle",
                    enabled = state.attachmentsEnabled,
                    onClick = onPickImage,
                )
                QuickActionButton(
                    icon = Icons.Outlined.AttachFile,
                    description = "Dosya ekle",
                    enabled = state.attachmentsEnabled,
                    onClick = onPickDocument,
                )
                QuickActionButton(
                    icon = Icons.Outlined.Mic,
                    description = "Sesle yaz",
                    enabled = state.attachmentsEnabled,
                    onClick = onMic,
                )
                Spacer(Modifier.weight(1f))
                ComposerActionButtons(state = state, isDark = isDark, onSend = onSend, onStop = onStop)
            }
        }
    }
}

@Composable
private fun QuickActionButton(
    icon: ImageVector,
    description: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(36.dp).pressScale(enabled = enabled, hapticOnPress = false),
    ) {
        Icon(icon, contentDescription = description, tint = coder.muted, modifier = Modifier.size(19.dp))
    }
}

@Composable
private fun ComposerActionButtons(
    state: ChatComposerState,
    isDark: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
) {
    if (state.showStop) {
        if (state.showRedirect) {
            FilledIconButton(
                onClick = onSend,
                shape = CircleShape,
                colors = sendColors(isDark),
                modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false),
            ) {
                Icon(Icons.Rounded.ArrowUpward, "Canlı yönlendir", modifier = Modifier.size(19.dp))
            }
            Spacer(Modifier.width(4.dp))
        }
        FilledIconButton(
            onClick = onStop,
            shape = CircleShape,
            colors =
                IconButtonDefaults.filledIconButtonColors(
                    containerColor = coder.warn.copy(alpha = 0.22f),
                    contentColor = coder.warn,
                ),
            modifier = Modifier.size(36.dp).pressScale(hapticOnPress = false).testTag("chat_stop_button"),
        ) {
            Icon(Icons.Rounded.Stop, "Durdur", modifier = Modifier.size(19.dp))
        }
    } else {
        FilledIconButton(
            onClick = onSend,
            enabled = state.sendEnabled,
            shape = CircleShape,
            colors = sendColors(isDark),
            modifier = Modifier.size(36.dp).pressScale(enabled = state.sendEnabled, hapticOnPress = false).testTag("chat_send_button"),
        ) {
            Icon(Icons.Rounded.ArrowUpward, "Gönder", modifier = Modifier.size(19.dp))
        }
    }
}

@Composable
private fun sendColors(isDark: Boolean) =
    IconButtonDefaults.filledIconButtonColors(
        containerColor = if (isDark) SapphirePalette.SapphireAccent else TesseraSpatialPalette.PrimaryBlue,
        contentColor = if (isDark) SapphirePalette.Obsidian else Color.White,
        disabledContainerColor = if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.RecessedSurface,
        disabledContentColor = coder.muted,
    )
