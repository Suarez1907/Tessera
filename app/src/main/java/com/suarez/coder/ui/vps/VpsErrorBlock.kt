@file:Suppress("ktlint:standard:function-naming")

package com.suarez.coder.ui.vps

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.components.DisclosureSection

/**
 * Ham VPS hatasını tek satır Türkçe özet + kapalı "Teknik Detay" olarak gösterir.
 * Ham iz hiçbir zaman birincil yüzeyde görünmez; yalnızca açıldığında okunur.
 */
@Composable
fun VpsErrorBlock(
    rawError: String,
    stateKey: String,
    modifier: Modifier = Modifier,
) {
    val formatted = remember(rawError) { VpsErrorFormatter.format(rawError) } ?: return
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            formatted.summary,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.error,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        if (formatted.hasTechnicalDetail) {
            DisclosureSection(title = "Teknik Detay", stateKey = "vps_error_$stateKey") {
                Text(
                    formatted.technical,
                    style = Mono.micro,
                    color = coder.muted,
                )
            }
        }
    }
}
