package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.suarez.coder.cost.CostBreakdown
import com.suarez.coder.cost.Pricing
import com.suarez.coder.data.ProjectProfile
import com.suarez.coder.data.SessionMeta
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- History drawer ----

/** Uzun teknik önekleri ([sched:…], @handle, ccr-…, dal adları, markdown) temizleyip okunabilir başlık üretir. */
internal fun readableSessionTitle(raw: String): String {
    var t = raw.trim()
    t = t.replace(Regex("\\[sched:[^\\]]*\\]", RegexOption.IGNORE_CASE), " ")
    t = t.replace(Regex("^\\[[^\\]]{1,48}\\]\\s*"), "")
    t = t.replace(Regex("^@\\S+\\s*"), "")
    t = t.replace(Regex("^(ccr-[0-9a-f-]{6,}|(feat|evo|research|fix|bot)/[\\w.-]+)\\s*[:·\\-]?\\s*", RegexOption.IGNORE_CASE), "")
    t = t.replace("**", "").replace(Regex("^#{1,6}\\s*"), "")
    t = t.replace(Regex("\\s+"), " ").trim()
    return t.ifBlank { raw.replace("**", "").trim().ifBlank { "Adsız sohbet" } }
}

@Composable
private fun DrawerPill(text: String, accent: Color) {
    Surface(shape = RoundedCornerShape(50), color = accent.copy(alpha = 0.12f)) {
        Text(
            text, style = Mono.tiny, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
fun HistoryDrawer(vm: ChatViewModel, onOpen: (String) -> Unit, onNewChat: () -> Unit, onDashboard: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SessionMeta>?>(null) }
    var confirmDelete by remember { mutableStateOf<SessionMeta?>(null) }
    LaunchedEffect(query, vm.sessions) {
        if (query.isBlank()) { results = null; return@LaunchedEffect }
        delay(250)
        results = vm.searchSessions(query)
    }
    val list = results ?: vm.sessions
    val fmt = remember { SimpleDateFormat("d MMM HH:mm", Locale("tr")) }

    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.background) {
        SystemBarsEffect()
        Column(Modifier.fillMaxHeight().statusBarsPadding().navigationBarsPadding().padding(horizontal = 14.dp)) {
            Spacer(Modifier.height(16.dp))
            Text("Sohbetler", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.padding(horizontal = 4.dp))
            Text(
                "${vm.sessions.size} kayıtlı sohbet",
                style = MaterialTheme.typography.bodySmall, color = coder.muted,
                modifier = Modifier.padding(horizontal = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
            Button(
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth().height(46.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Yeni sohbet", fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                query, { query = it },
                placeholder = { Text("Ara: başlık, repo, içerik") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp),
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp)) },
                colors = OutlinedTextFieldDefaults.colors(
                    unfocusedBorderColor = coder.border,
                    unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                    focusedContainerColor = MaterialTheme.colorScheme.surface,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (list.isEmpty()) item {
                    Text(if (query.isBlank()) "Henüz kayıtlı sohbet yok." else "Sonuç yok.", style = MaterialTheme.typography.bodySmall,
                        color = coder.muted, modifier = Modifier.padding(8.dp))
                }
                items(list, key = { it.id }) { s ->
                    val active = s.id == vm.currentSessionId
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        border = BorderStroke(0.5.dp, if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else coder.border),
                        shadowElevation = if (active) 0.dp else 1.dp,
                        modifier = Modifier.fillMaxWidth().clickable { onOpen(s.id) },
                    ) {
                        Row(
                            Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    readableSessionTitle(s.title),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    s.repo.substringAfterLast('/').ifBlank { null }?.let { DrawerPill(it, coder.architect) }
                                    if (s.costUsd > 0) DrawerPill(Pricing.formatUsd(s.costUsd), coder.cost)
                                    Text(fmt.format(Date(s.updatedAt)), style = Mono.tiny, color = coder.muted, maxLines = 1)
                                }
                            }
                            IconButton(onClick = { confirmDelete = s }) { Icon(Icons.Outlined.Delete, "Sil", tint = coder.muted, modifier = Modifier.size(16.dp)) }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Surface(
                onClick = onDashboard,
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(0.5.dp, coder.border),
                shadowElevation = 2.dp,
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(coder.cost.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Analytics, contentDescription = null, tint = coder.cost, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Maliyet Panosu", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("Harcama, önbellek ve repo dağılımı", style = MaterialTheme.typography.bodySmall, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Sohbet silinsin mi?") },
            text = { Text("\"${s.title}\" ve ekran görüntüleri silinir. Harcaması maliyet panosunda kalır.") },
            confirmButton = { TextButton(onClick = { vm.deleteSession(s.id); confirmDelete = null }) { Text("Sil", color = coder.warn) } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Vazgeç") } },
        )
    }
}

// ---- Project profiles ----

@Composable
fun ProfileSheet(vm: ChatViewModel, onDone: () -> Unit) {
    SystemBarsEffect()
    var editing by remember { mutableStateOf<ProjectProfile?>(null) }
    val activeId = vm.settings.activeProfileId
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp).navigationBarsPadding(),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Projeler", style = MaterialTheme.typography.titleMedium)
        vm.profiles.forEach { p ->
            val active = p.id == activeId
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (active) coder.architect.copy(alpha = 0.6f) else coder.border),
                modifier = Modifier.fillMaxWidth().clickable { vm.activateProfile(p.id); onDone() },
            ) {
                Row(Modifier.padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Folder, contentDescription = null, tint = if (active) coder.architect else coder.muted, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.repo.ifBlank { "(repo yok)" }, style = Mono.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            listOfNotNull(
                                p.branch.ifBlank { null },
                                p.architectModel.ifBlank { null }?.let { "Mimar ${shortModel(it.substringAfter('/'))}" },
                                p.editorModel.ifBlank { null }?.let { "Uyg ${shortModel(it.substringAfter('/'))}" },
                                p.contextFiles.size.takeIf { it > 0 }?.let { "$it dosya" },
                                p.instructions.ifBlank { null }?.let { "talimat" },
                            ).joinToString(" · ").ifBlank { "varsayılan ayarlar" },
                            style = Mono.tiny, color = coder.muted, maxLines = 1,
                        )
                    }
                    TextButton(onClick = { editing = p }) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Düzenle", tint = coder.muted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        OutlinedButton(onClick = { editing = ProjectProfile() }, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Rounded.Add, contentDescription = null, tint = coder.muted, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Yeni profil")
        }
    }
    editing?.let { p ->
        ProfileEditor(p, canDelete = vm.profiles.size > 1 && vm.profiles.any { it.id == p.id },
            onSave = { vm.saveProfile(it); editing = null },
            onDelete = { vm.deleteProfile(p.id); editing = null },
            onDismiss = { editing = null })
    }
}

@Composable
private fun ProfileEditor(p: ProjectProfile, canDelete: Boolean, onSave: (ProjectProfile) -> Unit, onDelete: () -> Unit, onDismiss: () -> Unit) {
    var repo by remember { mutableStateOf(p.repo) }
    var branch by remember { mutableStateOf(p.branch) }
    var instr by remember { mutableStateOf(p.instructions) }
    var arch by remember { mutableStateOf(p.architectModel) }
    var editor by remember { mutableStateOf(p.editorModel) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (p.repo.isBlank()) "Yeni profil" else "Profili düzenle") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(repo, { repo = it }, label = { Text("Repo (sahip/isim)") }, singleLine = true, textStyle = Mono.body)
                OutlinedTextField(branch, { branch = it }, label = { Text("Varsayılan branch (isteğe bağlı)") }, singleLine = true, textStyle = Mono.body)
                OutlinedTextField(instr, { instr = it }, label = { Text("Proje talimatları") }, minLines = 3)
                OutlinedTextField(arch, { arch = it }, label = { Text("Mimar modeli (boş = genel ayar)") }, singleLine = true, textStyle = Mono.small,
                    placeholder = { Text("gemini/gemini-4-hydrogen", style = Mono.small) })
                OutlinedTextField(editor, { editor = it }, label = { Text("Uygulayıcı modeli (boş = genel ayar)") }, singleLine = true, textStyle = Mono.small,
                    placeholder = { Text("gemini/gemini-3.8-flash", style = Mono.small) })
                if (canDelete) TextButton(onClick = onDelete) { Text("Profili sil", color = coder.warn) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(p.copy(repo = repo.trim().removePrefix("https://github.com/").trim('/'), branch = branch.trim(),
                    instructions = instr, architectModel = arch.trim(), editorModel = editor.trim()))
            }, enabled = repo.isNotBlank()) { Text("Kaydet") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Vazgeç") } },
    )
}

// ---- Cost dashboard ----

@Composable
fun CostDashboard(vm: ChatViewModel, onDismiss: () -> Unit) {
    var data by remember { mutableStateOf<CostBreakdown?>(null) }
    var finops by remember { mutableStateOf<com.suarez.coder.cost.FinOpsReport.Summary?>(null) }
    LaunchedEffect(Unit) {
        data = vm.costBreakdown()
        finops = vm.finOpsSummary()
    }
    val rate = vm.settings.usdTry
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        SystemBarsEffect()
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 6.dp, top = 8.dp, end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Kapat") }
                    Text("Maliyet Panosu", style = MaterialTheme.typography.headlineMedium)
                }
                val d = data
                if (d == null) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Hesaplanıyor…", color = coder.muted) }
                    return@Column
                }
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        StatCard("Toplam", d.totalUsd, rate, Modifier.weight(1f))
                        StatCard("Bu ay", d.monthUsd, rate, Modifier.weight(1f))
                    }
                    finops?.let { FinOpsSavingsCard(it) }
                    DashGroup("Önbellek isabeti") {
                        Text(d.cacheHitRate?.let { "%${(it * 100).toInt()}" } ?: "–", style = Mono.body.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize, fontFeatureSettings = "tnum"),
                            color = d.cacheHitRate?.let { if (it >= 0.6) coder.cacheGood else if (it >= 0.3) coder.cacheMid else coder.muted } ?: coder.muted)
                        Text("Önbellekten okunan giriş tokenı oranı (karar ve depolama hariç).", style = MaterialTheme.typography.bodySmall, color = coder.muted)
                    }
                    DashGroup("Repo bazında") {
                        if (d.byRepo.isEmpty()) Text("Kayıt yok.", color = coder.muted)
                        d.byRepo.forEach { (repo, usd, hit) ->
                            BarRow(repo, usd, d.totalUsd, rate, hit?.let { "önbellek %${(it * 100).toInt()}" })
                        }
                    }
                    DashGroup("Rol dağılımı") {
                        d.byRole.forEach { (role, usd) -> BarRow(role, usd, d.totalUsd, rate, null) }
                    }
                    DashGroup("Aylar") {
                        d.byMonth.forEach { (m, usd) -> BarRow(m, usd, d.byMonth.maxOf { it.second }, rate, null) }
                    }
                    Text("Tutarlar kayıt anındaki fiyatlarla hesaplanır; TL karşılığı Ayarlar'daki kurdan (1 USD = ₺$rate).",
                        style = MaterialTheme.typography.bodySmall, color = coder.muted)
                }
            }
        }
    }
}

@Composable
private fun StatCard(title: String, usd: Double, rate: Double, modifier: Modifier) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier.clip(shape).background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, coder.border, shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = coder.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(Pricing.formatUsd(usd), style = Mono.body.copy(fontSize = MaterialTheme.typography.headlineSmall.fontSize, fontFeatureSettings = "tnum"), color = coder.cost, maxLines = 1)
        Text(Pricing.formatTry(usd * rate), style = Mono.small.copy(fontFeatureSettings = "tnum"), color = coder.muted, maxLines = 1)
    }
}

@Composable
private fun DashGroup(title: String, content: @Composable () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier.fillMaxWidth().clip(shape).background(MaterialTheme.colorScheme.surface)
            .border(0.5.dp, coder.border, shape).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
        content()
    }
}

@Composable
private fun BarRow(label: String, usd: Double, max: Double, rate: Double, extra: String?) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(Pricing.formatUsd(usd), style = Mono.small.copy(fontFeatureSettings = "tnum"), color = coder.cost)
            Text(" · " + Pricing.formatTry(usd * rate), style = Mono.tiny.copy(fontFeatureSettings = "tnum"), color = coder.muted)
        }
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Color.White.copy(alpha = 0.06f))) {
            val f = if (max > 0) (usd / max).toFloat().coerceIn(0f, 1f) else 0f
            Box(Modifier.fillMaxWidth(f).height(6.dp).clip(RoundedCornerShape(50)).background(coder.architect))
        }
        if (extra != null) Text(extra, style = MaterialTheme.typography.bodySmall, color = coder.muted)
    }
}
