package com.suarez.coder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.edge.OnDeviceGuardFlags
import com.suarez.coder.edge.OnDeviceGuardStats
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.theme.TesseraTone

/** The four on-device shields that can be switched on or off from the NPU screen. */
enum class OnDeviceShield(
    val title: String,
    val detail: String,
) {
    SECRET_MASK(
        title = "Gizli anahtarları maskele",
        detail = "Yapay zekâya giden metindeki anahtar ve token'ları gizler.",
    ),
    DUPLICATE(
        title = "Tekrar iş uyarısı",
        detail = "Yeni iş, az önceki bir işle aynıysa haber verir. İşi engellemez.",
    ),
    JOB_DIGEST(
        title = "Süren işi özetle",
        detail = "Sunucudaki işin ne yaptığını birkaç satırda yazar.",
    ),
    INTENT_ROUTE(
        title = "İsteğin türünü telefonda anla",
        detail = "Sohbet mi, kod işi mi, telefonda ayırır. Token harcamaz.",
    ),
    ;

    fun isOn(flags: OnDeviceGuardFlags): Boolean =
        when (this) {
            SECRET_MASK -> flags.secretMask
            DUPLICATE -> flags.duplicateWarning
            JOB_DIGEST -> flags.jobDigest
            INTENT_ROUTE -> flags.intentRouting
        }
}

/**
 * Compact status card for the on-device shields on the NPU screen. It shows one switch per shield and the
 * session counters. The chat screen does not show any of it.
 */
@Composable
fun OnDeviceShieldsCard(
    flags: OnDeviceGuardFlags,
    stats: OnDeviceGuardStats,
    onToggle: (OnDeviceShield, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    TesseraSurfaceCard(modifier = modifier.testTag("npu-device-shields")) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Shield,
                    tone = TesseraTone.NPU,
                    boxSize = 30.dp,
                    iconSize = 16.dp,
                )
                Text(
                    "Telefonun kendi denetimleri",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Text(
                sessionLine(stats),
                style = MaterialTheme.typography.bodySmall,
                color = coder.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            OnDeviceShield.entries.forEach { shield ->
                val on = shield.isOn(flags)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            shield.title,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            shield.detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                        )
                    }
                    TesseraFacetSwitch(
                        checked = on,
                        onCheckedChange = { onToggle(shield, it) },
                        modifier = Modifier.testTag("shield-toggle-${shield.name}"),
                        contentDescription = shield.title,
                    )
                }
            }
            Text(
                "Bir kalkan hata verirse mesaj ve iş değişmeden devam eder.",
                style = Plain.micro,
                color = coder.muted,
            )
        }
    }
}

private fun sessionLine(stats: OnDeviceGuardStats): String {
    if (stats.maskedSecrets == 0 && stats.duplicateWarnings == 0) {
        return "Bu oturumda henüz bir şey yakalanmadı"
    }
    return "Bu oturumda ${stats.maskedSecrets} gizli anahtar maskelendi, ${stats.duplicateWarnings} tekrar yakalandı"
}
