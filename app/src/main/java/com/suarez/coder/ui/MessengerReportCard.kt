package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class MessengerReportLink(
    val label: String,
    val onClick: () -> Unit,
)

internal data class MessengerReportAction(
    val label: String,
    val onClick: () -> Unit,
    val icon: ImageVector? = null,
    val primary: Boolean = false,
)

/** Compact messenger-style report card shared by completed missions and research reports. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun MessengerReportCard(
    title: String,
    icon: ImageVector,
    metadata: List<String> = emptyList(),
    summary: String,
    findings: List<String> = emptyList(),
    links: List<MessengerReportLink> = emptyList(),
    actions: List<MessengerReportAction> = emptyList(),
    onCardClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val isDark = LocalIsDark.current
    val ink = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val blue = if (isDark) Color(0xFF93C5FD) else Color(0xFF1769AA)
    val cardColor = if (isDark) MaterialTheme.colorScheme.surface else Color.White
    val borderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (isDark) 0.72f else 0.78f)
    val shape = RoundedCornerShape(20.dp)

    Surface(
        shape = shape,
        color = cardColor,
        border = BorderStroke(0.7.dp, borderColor),
        modifier =
            modifier
                .fillMaxWidth()
                .then(if (onCardClick != null) Modifier.clickable(onClick = onCardClick) else Modifier),
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (isDark) MaterialTheme.colorScheme.surfaceVariant else Color(0xFFF1F3F5),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = if (isDark) MaterialTheme.colorScheme.onSurfaceVariant else Color(0xFF414852),
                        modifier = Modifier.padding(7.dp).size(17.dp),
                    )
                }
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }

            if (metadata.isNotEmpty()) {
                Text(
                    metadata.joinToString("  ·  "),
                    style = MaterialTheme.typography.labelMedium,
                    color = muted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    lineHeight = 17.sp,
                )
            }

            Text(
                summary,
                style = MaterialTheme.typography.bodyMedium,
                color = ink,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                lineHeight = 20.sp,
            )

            findings.take(12).filter { it.isNotBlank() }.forEach { finding ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(stringResource(R.string.ui_text_4), style = MaterialTheme.typography.bodySmall, color = muted)
                    Text(
                        finding,
                        style = MaterialTheme.typography.bodySmall,
                        color = muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 18.sp,
                    )
                }
            }

            if (links.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    links.take(3).forEach { link ->
                        Surface(
                            onClick = link.onClick,
                            shape = RoundedCornerShape(50),
                            color = blue.copy(alpha = if (isDark) 0.16f else 0.09f),
                            border = BorderStroke(0.6.dp, blue.copy(alpha = 0.26f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.OpenInNew,
                                    contentDescription = null,
                                    tint = blue,
                                    modifier = Modifier.size(13.dp),
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    link.label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = blue,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }

            if (actions.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    actions.forEach { action ->
                        val actionBg =
                            if (action.primary) {
                                MaterialTheme.colorScheme.inverseSurface
                            } else {
                                if (isDark) MaterialTheme.colorScheme.surfaceVariant else Color(0xFFF0F1F3)
                            }
                        val actionInk =
                            if (action.primary) {
                                MaterialTheme.colorScheme.inverseOnSurface
                            } else {
                                ink
                            }
                        Surface(
                            onClick = action.onClick,
                            shape = RoundedCornerShape(50),
                            color = actionBg,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                action.icon?.let {
                                    Icon(it, contentDescription = null, tint = actionInk, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(
                                    action.label,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = actionInk,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
