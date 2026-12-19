package com.suarez.coder.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraRadius
import com.suarez.coder.ui.theme.TesseraSurfaces
import com.suarez.coder.ui.theme.TesseraTypographyTokens

/** One tappable starter. [prompt] fills the composer. The user still reviews it and presses send. */
data class ChatStarter(
    val label: String,
    val prompt: String,
)

/** Copy for the empty chat. Kept out of the composable so tests can check it without rendering. */
object ChatEmptyStateContent {
    const val GREETING: String = "Merhaba"
    const val SUBTITLE: String = "Bugün neyi birlikte çözelim? Bir repo, bir hata ya da bir konu seç; aşağıdaki başlıklardan biriyle de başlayabilirsin."

    val starters: List<ChatStarter> = listOf(
        ChatStarter(
            label = "Repoyu analiz et",
            prompt = "Bağlı repoyu incele: yapısını, ana akışı ve riskli noktaları kısaca özetle.",
        ),
        ChatStarter(
            label = "Hata ayıkla",
            prompt = "Son başarısız derlemeyi veya hatayı incele, kök nedenini bul ve düzeltmeyi öner.",
        ),
        ChatStarter(
            label = "İnternette araştır",
            prompt = "Şu konuyu web'de araştır ve kaynaklarıyla birlikte kısa bir özet çıkar: ",
        ),
        ChatStarter(
            label = "PR durumunu özetle",
            prompt = "Açık pull request'lerin durumunu özetle: CI sonuçları, bekleyen onaylar ve engeller.",
        ),
    )
}

/**
 * Empty state shown when a chat has no messages yet: a greeting, a one-line subtitle, and starter chips.
 * Tapping a chip calls [onPickStarter]. It does not send anything.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatEmptyState(
    onPickStarter: (ChatStarter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDark.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 48.dp, start = 8.dp, end = 8.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        Box(
            Modifier
                .size(44.dp)
                .clip(TesseraRadius.LargeShape)
                .background(
                    Brush.linearGradient(
                        listOf(
                            SapphirePalette.SapphireAccent.copy(alpha = 0.22f),
                            SapphirePalette.SapphireIris.copy(alpha = 0.16f),
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Outlined.AutoAwesome,
                contentDescription = null,
                tint = SapphirePalette.SapphireGlow,
                modifier = Modifier.size(22.dp),
            )
        }
        Spacer(Modifier.height(20.dp))
        Text(
            text = ChatEmptyStateContent.GREETING,
            style = TesseraTypographyTokens.Greeting,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.testTag("chat_empty_greeting"),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = ChatEmptyStateContent.SUBTITLE,
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
            modifier = Modifier.widthIn(max = 420.dp),
        )
        Spacer(Modifier.height(32.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ChatEmptyStateContent.starters.forEach { starter ->
                StarterChip(
                    label = starter.label,
                    isDark = isDark,
                    onClick = { onPickStarter(starter) },
                )
            }
        }
    }
}

@Composable
private fun StarterChip(
    label: String,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = TesseraRadius.MediumShape,
        color = TesseraSurfaces.card(isDark),
        border = BorderStroke(0.5.dp, TesseraSurfaces.hairline(isDark)),
        modifier = Modifier.pressScale(hapticOnPress = false),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        )
    }
}
