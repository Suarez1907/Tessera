package com.suarez.coder.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Create
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.R
import com.suarez.coder.cloudtools.CloudToolRunner
import com.suarez.coder.cloudtools.CloudWorkflowTemplates
import com.suarez.coder.skills.RankedSkill
import com.suarez.coder.skills.Skill
import com.suarez.coder.skills.SkillCategorizer
import com.suarez.coder.skills.SkillCategory
import com.suarez.coder.skills.SkillImporter
import com.suarez.coder.skills.SkillRanker
import com.suarez.coder.skills.SkillSafety
import com.suarez.coder.ui.components.TesseraFacetSwitch
import java.io.File

/** Outlined "extension" (puzzle piece); drawn here because material-icons-core does not ship it. */
val ExtensionOutlined: ImageVector by lazy {
    ImageVector.Builder("ExtensionOutlined", 24.dp, 24.dp, 24f, 24f).addPath(
        addPathNodes(
            "M10.5,4.5c0.28,0 0.5,0.22 0.5,0.5v2h6v6h2c0.28,0 0.5,0.22 0.5,0.5s-0.22,0.5 -0.5,0.5h-2v6h-2.12c-0.68,-1.75 -2.39,-3 -4.38,-3s-3.7,1.25 -4.38,3H4v-2.12c1.75,-0.68 3,-2.39 3,-4.38S5.76,9.2 4.01,8.52L4,6.4h6V5C10,4.72 10.22,4.5 10.5,4.5M10.5,2.5C9.12,2.5 8,3.62 8,5H4c-1.1,0 -1.99,0.9 -1.99,2v3.8h0.29c1.49,0 2.7,1.21 2.7,2.7s-1.21,2.7 -2.7,2.7H2V20c0,1.1 0.9,2 2,2h3.8v-0.3c0,-1.49 1.21,-2.7 2.7,-2.7s2.7,1.21 2.7,2.7V22H17c1.1,0 2,-0.9 2,-2v-4c1.38,0 2.5,-1.12 2.5,-2.5S20.38,11 19,11V7c0,-1.1 -0.9,-2 -2,-2h-4C13,3.62 11.88,2.5 10.5,2.5L10.5,2.5z",
        ),
        fill = SolidColor(Color.Black),
    ).build()
}

private val strong @Composable get() = MaterialTheme.colorScheme.onSurface
private val weak @Composable get() = MaterialTheme.colorScheme.onSurfaceVariant
private val line @Composable get() = MaterialTheme.colorScheme.outlineVariant

@Composable
private fun MonoCard(content: @Composable () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface, border = BorderStroke(1.dp, line),
        modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

private const val NEW_SKILL = "---\nname: yeni-beceri\ndescription: Ne zaman ve ne için kullanılacağı, tek satır\ntriggers: [anahtar, kelime]\n---\n\n# Talimatlar\n\n1. ...\n"

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SkillsPage(
    vm: ChatViewModel,
    /** Goes to the chat, where the wish already stands in the message box. */
    onTryInChat: (String) -> Unit = {},
) {
    val onServer = vm.abilitiesCtl
    LaunchedEffect(Unit) {
        onServer.refresh()
        vm.refreshSkills(fetchRepo = true)
        vm.refreshCloudTools()
    }
    var editing by remember { mutableStateOf<Pair<String, String>?>(null) } // (markdown, fallback name)
    var deleting by remember { mutableStateOf<Skill?>(null) }
    var importing by remember { mutableStateOf(false) }
    var warnings by remember { mutableStateOf<Pair<String, List<SkillSafety.Finding>>?>(null) }
    var category by remember { mutableStateOf<SkillCategory?>(null) }
    val ranked =
        remember(vm.skills, vm.settings.defaultRepo, vm.settings.contextFiles) {
            SkillRanker.rank(vm.skills, repoCategories = SkillCategorizer.inferRepoCategories(repoName = vm.settings.defaultRepo, files = vm.settings.contextFiles))
        }
    Text(
        "Beceri, Tessera'ya bir işi senin istediğin gibi yapmayı öğreten kısa bir yazıdır. Uygun işte kendiliğinden kullanılır, sohbette /ad yazarak da çağırırsın.",
        style = MaterialTheme.typography.bodyMedium,
        color = weak,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { editing = NEW_SKILL to "" }) { Text("Yeni beceri") }
        OutlinedButton(onClick = { importing = true }) { Text("GitHub'dan al") }
    }
    Group {
        if (ranked.isEmpty()) Text("Henüz beceri yok.", style = MaterialTheme.typography.bodyMedium, color = weak)
        if (ranked.size > ENOUGH_TO_FILTER) CategoryChips(ranked, category) { category = it }
        ranked.filter { category == null || it.category == category }.forEachIndexed { i, r ->
            if (i > 0) HorizontalDivider(color = line)
            SkillRow(
                r,
                onSwitch = { vm.setSkillEnabled(r.skill.name, it) },
                onEdit = { editing = r.skill.toMarkdown() to r.skill.name },
                onDelete = { deleting = r.skill },
                onUpdate = { vm.updateSkill(r.skill.name) },
                onWarnings = { warnings = r.skill.name to it },
            )
        }
    }
    Text(
        "Açık becerileri sunucudaki işler de kullanır. Bir depoya özel beceri için depoya .coder/skills/<ad>/SKILL.md dosyası ekle; aynı addaki genel becerinin yerine geçer.",
        style = MaterialTheme.typography.bodySmall,
        color = weak,
    )
    onServer.there?.librarySize?.takeIf { it > 0 }?.let { SkillLibrarySection(it, onServer.library, onOpen = onServer::openLibrary, onTryInChat = onTryInChat) }
    CloudTools(vm)

    editing?.let { (md, fallback) ->
        var text by remember(md) { mutableStateOf(md) }
        var error by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { editing = null },
            icon = { Icon(Icons.Outlined.Create, null) },
            title = { Text(stringResource(R.string.ui_skill_md)) },
            text = {
                Column {
                    OutlinedTextField(text, { text = it; error = null }, textStyle = Mono.small, minLines = 10,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp))
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(onClick = { error = vm.saveSkill(text, fallback); if (error == null) editing = null }) { Text(stringResource(R.string.ui_kaydet)) } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
    if (importing) ImportDialog(vm) { importing = false; vm.clearCandidates() }
    warnings?.let { (name, list) ->
        AlertDialog(
            onDismissRequest = { warnings = null },
            title = { Text(stringResource(R.string.uif_guvenlik_uyarilari, name)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ui_bu_yetenek_ajana_talimat_olarak_verilir),
                        style = MaterialTheme.typography.bodySmall, color = weak)
                    list.forEach { f ->
                        Text("${f.file}${if (f.line > 0) ":" + f.line else ""} · ${f.reason}", style = Mono.small, color = strong)
                        if (f.excerpt.isNotBlank()) Text(f.excerpt, style = Mono.tiny, color = weak)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { warnings = null }) { Text(stringResource(R.string.ui_kapat)) } },
        )
    }
    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.uif_silinsin_mi, s.name)) },
            text = { Text(if (s.source == Skill.Source.BUILTIN) "Tessera ile gelen bu beceri silinir. Yalnızca kullanılmasın istiyorsan anahtarından kapat." else "Bu beceri bütün işlerden silinir.") },
            confirmButton = { TextButton(onClick = { vm.deleteSkill(s.name); deleting = null }) { Text(stringResource(R.string.ui_sil)) } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.ui_vazgec)) } },
        )
    }
}

@Composable
private fun CategoryChips(
    all: List<RankedSkill>,
    selected: SkillCategory?,
    onSelect: (SkillCategory?) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        FilterChip(selected = selected == null, onClick = { onSelect(null) }, label = { Text("Tümü") })
        for (c in SkillCategory.entries) {
            if (all.any { it.category == c }) FilterChip(selected = selected == c, onClick = { onSelect(c.takeIf { it != selected }) }, label = { Text(c.label) })
        }
    }
}

/** The name, what it is for and its switch. Everything else is one tap away. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SkillRow(
    ranked: RankedSkill,
    onSwitch: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onUpdate: () -> Unit,
    onWarnings: (List<SkillSafety.Finding>) -> Unit,
) {
    val s = ranked.skill
    val findings = remember(s) { if (s.origin != null) SkillSafety.scan(s) else emptyList() }
    var isOpen by remember(s.name) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(
            Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clickable(onClickLabel = if (isOpen) "Kapat" else "Ayrıntılar") { isOpen = !isOpen }
                .testTag("skill_${s.name}"),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(s.name, style = MaterialTheme.typography.titleSmall, color = strong)
            Text(
                if (isOpen) s.description else ranked.summary,
                style = MaterialTheme.typography.bodySmall,
                color = weak,
                maxLines = if (isOpen) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            s.needsAttention(findings)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = coder.warn) }
        }
        TesseraFacetSwitch(
            checked = s.enabled,
            onCheckedChange = onSwitch,
            contentDescription = s.name,
        )
    }
    if (!isOpen) return
    Text(s.facts(ranked.category), style = MaterialTheme.typography.bodySmall, color = weak)
    s.reviewNote?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = weak) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (findings.isNotEmpty()) TextButton(onClick = { onWarnings(findings) }) { Text("Uyarıları oku") }
        if (s.source != Skill.Source.REPO) TextButton(onClick = onEdit) { Text("Düzenle") }
        if (s.origin != null && !s.origin.startsWith(FROM_EVOLUTION)) TextButton(onClick = onUpdate) { Text("Kaynağından güncelle") }
        if (s.source != Skill.Source.REPO) TextButton(onClick = onDelete) { Text(stringResource(R.string.ui_sil), color = coder.warn) }
    }
}

/** What the user has to look at before trusting this one; null when there is nothing. */
private fun Skill.needsAttention(findings: List<SkillSafety.Finding>): String? =
    when {
        findings.isNotEmpty() -> "${findings.size} satırı gözden geçir"
        status == Skill.Status.REVIEW_REQUIRED -> "İncelemeni bekliyor"
        status == Skill.Status.DRAFT -> "Taslak"
        else -> null
    }

private fun Skill.facts(category: SkillCategory): String {
    val from =
        when {
            origin?.startsWith(FROM_EVOLUTION) == true || source == Skill.Source.AUTO_SYNTHESIZED -> "Tessera'nın kendi önerisi"
            origin != null -> "GitHub'dan alındı"
            source == Skill.Source.REPO -> "Bu deponun becerisi"
            source == Skill.Source.BUILTIN -> "Tessera ile geldi"
            else -> "Senin yazdığın"
        }
    val rate = postLoadCiSuccessRate?.let { ", ardından gelen CI'ların %${(it * 100).toInt()}'i yeşil" }.orEmpty()
    return listOfNotNull(
        from,
        category.label.takeIf { category != SkillCategory.GENERAL },
        if (usageCount > 0) "$usageCount kez kullanıldı$rate" else null,
        "betik içerir".takeIf { hasScripts },
        workflow?.let { "$it GitHub Actions'ta çalışır" },
    ).joinToString(" · ")
}

/** Programs that only GitHub Actions has, such as Blender: a workflow in the repository runs them. */
@Composable
private fun CloudTools(vm: ChatViewModel) {
    val repo = vm.settings.contextRepo.ifBlank { vm.settings.defaultRepo }
    Group {
        Title(stringResource(R.string.ui_bulut_araclari_github_actions))
        Text(
            if (repo.isBlank()) "Önce bir depo seç." else "$repo deposunda çalışır. Kurulu değilse Tessera gerektiğinde kendisi kurar.",
            style = MaterialTheme.typography.bodySmall,
            color = weak,
        )
        val installs = vm.cloudInstalls
        if (installs == null && repo.isNotBlank()) Text(stringResource(R.string.ui_kontrol_ediliyor), style = MaterialTheme.typography.bodySmall, color = weak)
        installs?.forEach { i ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(i.tool.title, style = MaterialTheme.typography.bodyLarge, color = strong)
                    Text(i.state.label.replaceFirstChar(Char::uppercase), style = MaterialTheme.typography.bodySmall, color = weak)
                }
                if (i.state != CloudWorkflowTemplates.InstallState.CURRENT) {
                    OutlinedButton(onClick = { vm.installCloudTool(i.tool) }) {
                        Text(if (i.state == CloudWorkflowTemplates.InstallState.MISSING) "Kur" else "Güncelle")
                    }
                }
            }
        }
        vm.skillsStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = weak) }
    }
}

private const val FROM_EVOLUTION = "evolution:"
private const val ENOUGH_TO_FILTER = 8

// ---- Import from GitHub ----

/** Starred repositories (skill-like ones first) or a pasted link → the SKILL.md files found → import selected. */
@Composable
private fun ImportDialog(vm: ChatViewModel, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(setOf<String>()) }
    LaunchedEffect(Unit) { if (vm.starred == null) vm.loadStarred() }
    val candidates = vm.candidates
    LaunchedEffect(candidates) { picked = candidates?.map { it.path }?.toSet().orEmpty() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
                    IconButton(onClick = { if (candidates != null) vm.clearCandidates() else onDismiss() }) {
                        Icon(if (candidates != null) Icons.AutoMirrored.Outlined.ArrowBack else Icons.Outlined.Close, "Geri", tint = strong)
                    }
                    Text(if (candidates != null) "Bulunan beceriler" else "GitHub'dan al", style = MaterialTheme.typography.titleLarge, color = strong)
                }
                vm.importBusy?.let { Text(it + "…", style = Mono.small, color = weak) }
                vm.importStatus?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = weak) }
                Spacer(Modifier.size(8.dp))
                if (candidates == null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(url, { url = it }, singleLine = true, textStyle = Mono.small, modifier = Modifier.weight(1f),
                            label = { Text(stringResource(R.string.ui_github_adresi_repo_klasor_veya_skill_md)) })
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(onClick = { vm.scanForSkills(url) }, enabled = url.isNotBlank() && vm.importBusy == null,
                            border = BorderStroke(1.dp, line)) { Text(stringResource(R.string.ui_tara), color = strong) }
                    }
                    Spacer(Modifier.size(12.dp))
                    Text(stringResource(R.string.ui_onerilen_kaynaklar), style = MaterialTheme.typography.titleSmall, color = strong)
                    SkillImporter.RECOMMENDED.forEach { r ->
                        Column(Modifier.fillMaxWidth().clickable(enabled = vm.importBusy == null) { vm.scanForSkills(r.repo) }.padding(vertical = 6.dp)) {
                            Text(r.repo, style = Mono.small, color = strong)
                            Text(r.note, style = MaterialTheme.typography.bodySmall, color = weak, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Spacer(Modifier.size(8.dp))
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.ui_yildizli_repolar), style = MaterialTheme.typography.titleSmall, color = strong, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val all = vm.starred.orEmpty()
                            clipboard.setText(androidx.compose.ui.text.AnnotatedString(all.joinToString("\n") { r ->
                                r.fullName + if (r.description.isNotBlank()) " - " + r.description.take(120) else "" }))
                        }, enabled = !vm.starred.isNullOrEmpty()) { Text(stringResource(R.string.ui_listeyi_kopyala), color = strong) }
                    }
                    OutlinedTextField(filter, { filter = it }, singleLine = true, placeholder = { Text(stringResource(R.string.ui_filtrele)) },
                        textStyle = Mono.small, modifier = Modifier.fillMaxWidth())
                    val list = vm.starred.orEmpty().filter { filter.isBlank() || it.fullName.contains(filter, true) || it.description.contains(filter, true) }
                    LazyColumn(Modifier.weight(1f)) {
                        items(list, key = { it.fullName }) { r ->
                            Column(Modifier.fillMaxWidth().clickable(enabled = vm.importBusy == null) { vm.scanForSkills(r.fullName) }.padding(vertical = 10.dp)) {
                                Text(r.fullName, style = Mono.body, color = strong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (r.description.isNotBlank()) Text(r.description, style = MaterialTheme.typography.bodySmall, color = weak,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            HorizontalDivider(color = line)
                        }
                    }
                } else {
                    val existing = vm.skills.map { it.name }.toSet()
                    LazyColumn(Modifier.weight(1f)) {
                        items(candidates, key = { it.path }) { c ->
                            Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                                Checkbox(checked = c.path in picked, onCheckedChange = { on -> picked = if (on) picked + c.path else picked - c.path },
                                    colors = CheckboxDefaults.colors(checkedColor = strong, checkmarkColor = MaterialTheme.colorScheme.surface, uncheckedColor = weak))
                                Column(Modifier.weight(1f)) {
                                    Text(c.name, style = MaterialTheme.typography.titleSmall, color = strong)
                                    val facts =
                                        listOfNotNull(
                                            "aynı adlı becerinin yerine geçer".takeIf { c.name in existing },
                                            "${c.files.size} dosya".takeIf { c.files.isNotEmpty() },
                                            "betik içerir".takeIf { c.hasScripts },
                                        )
                                    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = strong)
                                    Text(c.description, style = MaterialTheme.typography.bodySmall, color = weak, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    Text(c.path, style = Mono.tiny, color = weak, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            HorizontalDivider(color = line)
                        }
                    }
                    if (candidates.any { it.hasScripts }) Text(stringResource(R.string.ui_betikli_yetenekler_bilgisayar_varsayar_c),
                        style = MaterialTheme.typography.bodySmall, color = weak, modifier = Modifier.padding(vertical = 6.dp))
                    OutlinedButton(onClick = { vm.importSkills(candidates.filter { it.path in picked }) },
                        enabled = picked.isNotEmpty() && vm.importBusy == null, border = BorderStroke(1.dp, line),
                        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                        Text(stringResource(R.string.uif_secilenleri_ice_aktar, picked.size), color = strong)
                    }
                }
            }
        }
    }
}

// ---- Chat: cloud tool result card ----

/** Shown under a run_cloud_tool result: preview (tap for full screen), "Revize Et" and asset saving. */
@Composable
fun CloudResultCards(vm: ChatViewModel, toolText: String) {
    if (!toolText.contains("[[cloud-output")) return
    CloudToolRunner.outputs(toolText).forEach { out -> CloudResultCard(vm, out) }
}

@Composable
private fun CloudResultCard(vm: ChatViewModel, out: CloudToolRunner.Companion.Output) {
    val preview = remember(out.dir) { out.preview }
    val assets = remember(out.dir) { out.assets }
    var full by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    // Decoded off the main thread (large renders used to stall the first frame).
    val bitmapState = produceState<androidx.compose.ui.graphics.ImageBitmap?>(initialValue = null, preview) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            preview?.let { f ->
                runCatching {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path, o)
                    val sample = generateSequence(1) { it * 2 }.first { o.outWidth / it <= 1200 && o.outHeight / it <= 1200 }
                    BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val bitmap = bitmapState.value
    MonoCard {
        Text(stringResource(R.string.uif_bulut_ciktisi, out.tool), style = MaterialTheme.typography.titleSmall, color = strong)
        if (!out.dir.isDirectory) {
            Text(stringResource(R.string.ui_ciktilar_artik_cihazda_yok), style = MaterialTheme.typography.bodySmall, color = weak)
            return@MonoCard
        }
        bitmap?.let {
            Image(it, "Önizleme", contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(10.dp))
                    .clickable { full = true })
        }
        if (preview != null) {
            OutlinedButton(onClick = { vm.attachPreview(preview); message = "Görsel mesaj kutusuna eklendi; isteğini yazıp gönder." },
                border = BorderStroke(1.dp, line), modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Edit, null, Modifier.size(18.dp), tint = strong); Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.ui_revize_et_gorseli_ekle), color = strong)
            }
        }
        assets.forEach { f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.uif_kb, f.name, f.length() / 1024), style = Mono.small, color = strong, modifier = Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { message = vm.saveAsset(f) }) { Text(stringResource(R.string.ui_indir), color = strong) }
                IconButton(onClick = { message = vm.shareAsset(f) }) { Icon(Icons.Outlined.Share, "Paylaş", tint = weak) }
            }
        }
        if (assets.isEmpty() && preview == null) Text(stringResource(R.string.ui_cikti_dosyasi_yok), style = MaterialTheme.typography.bodySmall, color = weak)
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = weak) }
    }
    if (full && bitmap != null) {
        Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding()) {
                Image(bitmap, "Önizleme", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().clickable { full = false })
                IconButton(onClick = { full = false }, modifier = Modifier.align(Alignment.TopEnd)) { Icon(Icons.Outlined.Close, "Kapat", tint = Color.White) }
            }
        }
    }
}

@Suppress("unused")
private fun File.isImage() = extension.lowercase() in setOf("png", "jpg", "jpeg")
