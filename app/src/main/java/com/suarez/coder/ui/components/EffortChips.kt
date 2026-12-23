package com.suarez.coder.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.suarez.coder.llm.ModelPresetRegistry
import com.suarez.coder.ui.Plain

/** How long the model may think: "Oto" leaves it to Tessera, the others are the efforts that [modelId] knows. */
@Composable
internal fun EffortChips(
    selected: String,
    modelId: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    Row(
        modifier = modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        (listOf("auto", "minimal") + ModelPresetRegistry.effortChoices(modelId)).forEach { effort ->
            FilterChip(
                selected = selected == effort,
                onClick = { onSelect(effort) },
                label = { Text(LABELS[effort] ?: effort, style = Plain.micro) },
                modifier = Modifier.testTag("effort_$effort"),
            )
        }
    }
}

private val LABELS = mapOf("auto" to "Oto", "minimal" to "En az", "low" to "Düşük", "medium" to "Orta", "high" to "Yüksek", "xhigh" to "Çok yüksek", "max" to "En çok")
