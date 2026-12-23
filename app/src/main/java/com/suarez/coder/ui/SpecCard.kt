package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.suarez.coder.cost.Pricing
import com.suarez.coder.session.SpecCardModel
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.touchCaustic
import com.suarez.coder.ui.shader.conicAura
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes

/** Compact spec the user can trim before a large task starts. Sapphire Glass + locked architect. */
@Composable
fun SpecCard(card: SpecCardModel, onApprove: (disabled: Set<String>, note: String) -> Unit, onCancel: () -> Unit) {
    var disabled by remember(card) { mutableStateOf(setOf<String>()) }
    var note by remember(card) { mutableStateOf(card.note) }
    val isDark = LocalIsDark.current
    val haptic = LocalHapticFeedback.current
    Surface(
        shape = SapphireShapes.CardShape,
        color = if (isDark) SapphirePalette.Glass.copy(alpha = 0.88f) else androidx.compose.material3.MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.28f)),
        modifier = Modifier
            .fillMaxWidth()
            .clip(SapphireShapes.CardShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 18.dp, refractionPx = 1.1f) else it }
            .conicAura(state = AuraState.ARCHITECT_TAKEOVER, cornerRadius = SapphireShapes.MediumCorner, borderWidth = 1.2.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.ui_spec), style = Mono.small, fontWeight = FontWeight.SemiBold, color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface)
            Text(
                "${card.risk} · ${Pricing.formatUsd(card.costLowUsd)}–${Pricing.formatUsd(card.costHighUsd)} · Mimar kilitli",
                style = Plain.tiny,
                color = coder.muted,
            )
            card.files.take(8).forEach { path ->
                Text(path, style = Mono.tiny.copy(fontFamily = FontFamily.Monospace), color = coder.muted, maxLines = 1)
            }
            card.items.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = item.id !in disabled,
                        onCheckedChange = { on -> disabled = if (on) disabled - item.id else disabled + item.id },
                        colors = CheckboxDefaults.colors(
                            checkedColor = androidx.compose.material3.MaterialTheme.colorScheme.onSurface,
                            uncheckedColor = coder.muted,
                            checkmarkColor = androidx.compose.material3.MaterialTheme.colorScheme.surface,
                        ),
                    )
                    Text(item.title, style = androidx.compose.material3.MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                }
            }
            BasicTextField(
                value = note,
                onValueChange = { note = it.take(200) },
                textStyle = Mono.tiny.copy(color = androidx.compose.material3.MaterialTheme.colorScheme.onSurface),
                cursorBrush = SolidColor(androidx.compose.material3.MaterialTheme.colorScheme.onSurface),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                decorationBox = { inner ->
                    if (note.isEmpty()) Text(stringResource(R.string.ui_tek_satir_not), style = Plain.tiny, color = coder.muted)
                    inner()
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCancel()
                    },
                    modifier = Modifier.touchCaustic(colorA = Color(0xFFFB7185), colorB = Color(0xFFF43F5E)),
                ) { Text(stringResource(R.string.ui_vazgec), style = Mono.small, color = Color(0xFFFB7185)) }
                TextButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        onApprove(disabled, note.lineSequence().firstOrNull().orEmpty())
                    },
                    modifier = Modifier.touchCaustic(colorA = Color(0xFF10B981), colorB = Color(0xFF2DD4BF)),
                ) {
                    Text(stringResource(R.string.ui_onayla_ve_baslat), style = Mono.small, color = Color(0xFF10B981))
                }
            }
        }
    }
}
