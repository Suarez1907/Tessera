package com.suarez.coder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.execution.RunnerAbilities.LibrarySkill
import java.util.Locale

/** The skills on the server that Tessera looks through by itself for every request, for people who want to look too. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SkillLibrarySection(
    size: Int,
    /** Null until they are here. */
    skills: List<LibrarySkill>?,
    onOpen: () -> Unit,
    onTryInChat: (String) -> Unit,
) {
    var isOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var group by remember { mutableStateOf<String?>(null) }
    var shown by remember(query, group) { mutableStateOf(PAGE) }
    Group {
        Title("Beceri kitaplığı")
        Text(
            "Sunucuda $size beceri daha hazır duruyor. Her isteğinde Tessera içlerinden uyanı kendisi arar ve okur, senin bir şey yapman gerekmez.",
            style = MaterialTheme.typography.bodyMedium,
            color = coder.muted,
        )
        if (!isOpen) {
            TextButton(onClick = {
                isOpen = true
                onOpen()
            }) { Text("Kitaplığa göz at") }
            return@Group
        }
        if (skills == null) {
            CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
            return@Group
        }
        OutlinedTextField(
            query,
            { query = it },
            label = { Text("Ara (İngilizce)") },
            placeholder = { Text("landing page, pdf, godot…") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("library_search"),
        )
        val groups = remember(skills) { skills.groupingBy { it.group }.eachCount().entries.sortedByDescending { it.value } }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((name, count) in groups) FilterChip(selected = group == name, onClick = { group = name.takeIf { it != group } }, label = { Text("$name · $count") })
        }
        if (query.isBlank() && group == null && skills.isNotEmpty()) return@Group
        val found = remember(skills, query, group) { librarySearch(skills, query, group) }
        if (found.isEmpty()) Text(if (skills.isEmpty()) "Kitaplığa şu an ulaşılamıyor." else "Buna uyan beceri yok.", style = MaterialTheme.typography.bodyMedium, color = coder.muted)
        found.take(shown).forEachIndexed { i, skill ->
            if (i > 0) HorizontalDivider(color = coder.border)
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onTryInChat("${skill.name} becerisini kullanarak şunu yap: ") }.padding(vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(skill.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(skill.about, style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                Text("${skill.group} · ${skill.source}", style = Plain.tiny, color = coder.muted)
            }
        }
        if (found.size > shown) TextButton(onClick = { shown += PAGE }) { Text("${found.size - shown} beceri daha") }
        if (found.isNotEmpty()) Text("Birine dokunursan sohbete yazılır.", style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
}

/** The skills of [group] with every word of [query], those that have it in their name first. */
internal fun librarySearch(
    skills: List<LibrarySkill>,
    query: String,
    group: String?,
): List<LibrarySkill> {
    val words = query.lowercase(Locale.ROOT).split(' ', '-', ',').filter { it.isNotBlank() }
    return skills
        .filter { skill -> (group == null || skill.group == group) && "${skill.name} ${skill.about}".lowercase(Locale.ROOT).let { text -> words.all { it in text } } }
        .sortedByDescending { skill -> words.count { it in skill.name } }
}

private const val PAGE = 12
