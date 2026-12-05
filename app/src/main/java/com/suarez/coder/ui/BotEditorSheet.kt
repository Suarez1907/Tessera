package com.suarez.coder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.suarez.coder.bots.AutonomyLevel
import com.suarez.coder.bots.BotMemoryFact
import com.suarez.coder.bots.BotProfile
import com.suarez.coder.bots.SkillCategory
import com.suarez.coder.bots.WorkerModelPolicy
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BotEditorSheet(
    initial: BotProfile,
    isNew: Boolean,
    onSave: (BotProfile) -> Unit,
    onDelete: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val ink = MaterialTheme.colorScheme.onSurface
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val rule = MaterialTheme.colorScheme.outlineVariant

    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var handle by remember(initial.id) { mutableStateOf(initial.handle) }
    var roleInstruction by remember(initial.id) { mutableStateOf(initial.roleInstruction) }
    var defaultRepo by remember(initial.id) { mutableStateOf(initial.defaultRepo) }
    var branchPrefix by remember(initial.id) { mutableStateOf(initial.branchPrefix) }
    var supervisorModelId by remember(initial.id) { mutableStateOf(initial.supervisorModelId) }
    var workerPolicy by remember(initial.id) { mutableStateOf(initial.workerModelPolicy) }
    var autonomyLevel by remember(initial.id) { mutableStateOf(initial.autonomyLevel) }
    var maxBudgetUsd by remember(initial.id) { mutableDoubleStateOf(initial.maxBudgetUsd) }
    var dailyUsdCap by remember(initial.id) { mutableDoubleStateOf(initial.dailyUsdCap) }
    var dailyTokenCap by remember(initial.id) { mutableIntStateOf((initial.dailyTokenCap / 1000L).toInt().coerceAtLeast(10)) }
    var maxTurns by remember(initial.id) { mutableIntStateOf(initial.maxSupervisorTurns) }
    var autoAskArchitect by remember(initial.id) { mutableStateOf(initial.autoAskArchitect) }
    var escalationFailures by remember(initial.id) { mutableIntStateOf(initial.architectEscalationFailures) }
    var maxCiRetries by remember(initial.id) { mutableIntStateOf(initial.maxCiRetries) }
    var categories by remember(initial.id) { mutableStateOf(initial.preferredSkillCategories) }
    var notifyOnlyFinal by remember(initial.id) { mutableStateOf(initial.notifyOnlyOnFinalOrPause) }
    var preferVpsPersistent by remember(initial.id) { mutableStateOf(initial.preferVpsPersistent && !initial.readOnly) }
    var enableShellTool by remember(initial.id) { mutableStateOf(initial.enableShellTool && !initial.readOnly) }
    var maxWorkerTurns by remember(initial.id) { mutableIntStateOf(initial.maxWorkerTurns) }
    var autoRebase by remember(initial.id) { mutableStateOf(initial.autoRebase && !initial.readOnly) }
    var waitForCi by remember(initial.id) { mutableStateOf(initial.waitForCi && !initial.readOnly) }
    var memoryFacts by remember(initial.id) { mutableStateOf(initial.persistentMemory) }
    val codingControlsEnabled = !initial.readOnly

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text(
                text = if (isNew) "Yeni Otonom Bot" else "Bot Ayarları",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = ink,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDismiss) {
                Icon(Icons.Outlined.Close, contentDescription = "Kapat", tint = dim)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Bot Adı") },
                singleLine = true,
                modifier = Modifier.weight(1.4f),
            )
            OutlinedTextField(
                value = handle,
                onValueChange = { handle = it },
                label = { Text("@Handle") },
                placeholder = { Text("@kodcu", style = Mono.tiny) },
                enabled = !initial.readOnly,
                singleLine = true,
                modifier = Modifier.weight(0.9f),
            )
        }

        OutlinedTextField(
            value = roleInstruction,
            onValueChange = { roleInstruction = it },
            label = { Text("Rol Talimatı") },
            minLines = 2,
            maxLines = 4,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            OutlinedTextField(
                value = defaultRepo,
                onValueChange = { defaultRepo = it },
                label = { Text("Varsayılan Repo") },
                placeholder = { Text("sahip/repo", style = Mono.tiny) },
                singleLine = true,
                modifier = Modifier.weight(1.4f),
            )
            OutlinedTextField(
                value = branchPrefix,
                onValueChange = { branchPrefix = it },
                label = { Text("Dal Ön Eki") },
                placeholder = { Text("bot/", style = Mono.tiny) },
                singleLine = true,
                modifier = Modifier.weight(0.8f),
            )
        }

        OutlinedTextField(
            value = supervisorModelId,
            onValueChange = { supervisorModelId = it },
            label = { Text("Supervisor Modeli (boş = varsayılan)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Text("Worker Model Politikası", style = MaterialTheme.typography.labelMedium, color = dim)
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            WorkerModelPolicy.entries.forEachIndexed { index, policy ->
                SegmentedButton(
                    selected = workerPolicy == policy,
                    onClick = {
                        workerPolicy = policy
                        if (policy == WorkerModelPolicy.FREE_ONLY) maxBudgetUsd = 0.0
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, WorkerModelPolicy.entries.size),
                    label = { Text(policy.label, style = Mono.tiny) },
                )
            }
        }

        Text("Otonomi Seviyesi", style = MaterialTheme.typography.labelMedium, color = dim)
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            AutonomyLevel.entries.forEachIndexed { index, level ->
                SegmentedButton(
                    selected = autonomyLevel == level,
                    onClick = { autonomyLevel = level },
                    shape = SegmentedButtonDefaults.itemShape(index, AutonomyLevel.entries.size),
                    label = { Text(level.label, style = Mono.tiny) },
                )
            }
        }

        // Budget slider
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Bütçe Tavanı", style = MaterialTheme.typography.labelMedium, color = dim)
                val shownBudget = if (workerPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else maxBudgetUsd
                Text(
                    String.format(Locale.US, "$%.2f", shownBudget),
                    style = Mono.small,
                    fontWeight = FontWeight.SemiBold,
                    color = ink,
                )
            }
            Slider(
                value = (if (workerPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else maxBudgetUsd).toFloat(),
                onValueChange = { maxBudgetUsd = (it * 4f).roundToInt() / 4.0 },
                valueRange = 0f..10f,
                enabled = workerPolicy != WorkerModelPolicy.FREE_ONLY,
            )
        }

        // Daily Wallet Cap (Manus Cue)
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Günlük Cüzdan Tavanı (USD / K Token)", style = MaterialTheme.typography.labelMedium, color = dim)
                val shownDailyUsd = if (workerPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else dailyUsdCap
                Text(
                    String.format(Locale.US, "$%.2f · %dK tok", shownDailyUsd, dailyTokenCap),
                    style = Mono.small,
                    color = ink,
                )
            }
            Slider(
                value = (if (workerPolicy == WorkerModelPolicy.FREE_ONLY) 0.0 else dailyUsdCap).toFloat(),
                onValueChange = { dailyUsdCap = (it * 2f).roundToInt() / 2.0 },
                valueRange = 0f..20f,
                enabled = workerPolicy != WorkerModelPolicy.FREE_ONLY,
            )
            Slider(
                value = dailyTokenCap.toFloat(),
                onValueChange = { dailyTokenCap = (it / 25f).roundToInt().coerceAtLeast(1) * 25 },
                valueRange = 25f..1000f,
            )
        }

        // Max Supervisor Turns
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Max Supervisor Turu", style = MaterialTheme.typography.labelMedium, color = dim)
                Text("$maxTurns tur", style = Mono.small, color = ink)
            }
            Slider(
                value = maxTurns.toFloat(),
                onValueChange = { maxTurns = it.roundToInt() },
                valueRange = BotProfile.MIN_SUPERVISOR_TURNS.toFloat()..BotProfile.MAX_SUPERVISOR_TURNS.toFloat(),
            )
        }

        // Auto Ask Architect & Escalation threshold
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Kilitli Mimara Otomatik Danış", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Tasarım belirsizliği veya üst üste hata eşiğinde", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = autoAskArchitect,
                onCheckedChange = { autoAskArchitect = it },
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "Kilitli Mimara Otomatik Danış",
            )
        }

        if (autoAskArchitect) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Mimara Danışma Hata Eşiği", style = MaterialTheme.typography.labelMedium, color = dim)
                Text("$escalationFailures hata", style = Mono.small, color = ink)
            }
            Slider(
                value = escalationFailures.toFloat(),
                onValueChange = { escalationFailures = it.roundToInt() },
                valueRange = BotProfile.MIN_ARCHITECT_FAILURES.toFloat()..BotProfile.MAX_ARCHITECT_FAILURES.toFloat(),
                steps = 1,
            )
        }

        // CI Retry Limit
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("CI Tekrar Limiti", style = MaterialTheme.typography.labelMedium, color = dim)
            Text("$maxCiRetries tekrar", style = Mono.small, color = ink)
        }
        Slider(
            value = maxCiRetries.toFloat(),
            onValueChange = { maxCiRetries = it.roundToInt() },
            valueRange = BotProfile.MIN_CI_RETRIES.toFloat()..BotProfile.MAX_CI_RETRIES.toFloat(),
            steps = (BotProfile.MAX_CI_RETRIES - BotProfile.MIN_CI_RETRIES - 1).coerceAtLeast(0),
        )

        HorizontalDivider(color = rule)
        Text("VPS Kalıcı Motor", style = MaterialTheme.typography.labelLarge, color = ink)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("VPS Persistent Motoru (Tam Shell + Worktree)", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Ekran kapalıyken izole worktree üzerinde koşar", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = preferVpsPersistent && codingControlsEnabled,
                onCheckedChange = { if (codingControlsEnabled) preferVpsPersistent = it },
                enabled = codingControlsEnabled,
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "VPS Persistent Motoru (Tam Shell + Worktree)",
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Sandbox Shell (run_shell)", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Worktree içinde bash; yıkıcı konak komutları engelli", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = enableShellTool && codingControlsEnabled,
                onCheckedChange = { if (codingControlsEnabled) enableShellTool = it },
                enabled = codingControlsEnabled,
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "Sandbox Shell (run_shell)",
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Otomatik Rebase", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Push öncesi taban dalının üstüne rebase", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = autoRebase && codingControlsEnabled,
                onCheckedChange = { if (codingControlsEnabled) autoRebase = it },
                enabled = codingControlsEnabled,
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "Otomatik Rebase",
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("GitHub CI Yeşil Olana Kadar Takip Et", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Kırmızı CI en fazla 3 tur onarılır", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = waitForCi && codingControlsEnabled,
                onCheckedChange = { if (codingControlsEnabled) waitForCi = it },
                enabled = codingControlsEnabled,
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "GitHub CI Yeşil Olana Kadar Takip Et",
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("Maksimum İşçi Turu", style = MaterialTheme.typography.labelMedium, color = dim)
                Text("$maxWorkerTurns tur", style = Mono.small, color = ink)
            }
            Slider(
                value = maxWorkerTurns.toFloat().coerceIn(20f, 200f),
                onValueChange = { if (codingControlsEnabled) maxWorkerTurns = it.roundToInt().coerceIn(20, 200) },
                valueRange = 20f..200f,
                enabled = codingControlsEnabled,
            )
        }

        // Skill Categories
        Text("Öncelikli Skill Kategorileri", style = MaterialTheme.typography.labelMedium, color = dim)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SkillCategory.entries.forEach { cat ->
                val selected = cat in categories
                FilterChip(
                    selected = selected,
                    onClick = {
                        categories = if (selected) categories - cat else categories + cat
                    },
                    label = { Text(cat.label, style = Mono.tiny) },
                )
            }
        }

        // Notification preference
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Yalnızca Final / Duraklatmada Bildir", style = MaterialTheme.typography.bodyMedium, color = ink)
                Text("Ara adımlarda sessiz kal", style = Mono.tiny, color = dim)
            }
            TesseraFacetSwitch(
                checked = notifyOnlyFinal,
                onCheckedChange = { notifyOnlyFinal = it },
                activeColor = TesseraSpatialPalette.BotsFg,
                contentDescription = "Yalnızca Final / Duraklatmada Bildir",
            )
        }

        // Persistent Memory Section
        HorizontalDivider(color = rule)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("Kalıcı Bellek (${memoryFacts.size})", style = MaterialTheme.typography.labelLarge, color = ink)
            if (memoryFacts.isNotEmpty()) {
                TextButton(onClick = { memoryFacts = emptyList() }) {
                    Text("Tümünü Sıfırla", style = Mono.tiny, color = dim)
                }
            }
        }
        if (memoryFacts.isEmpty()) {
            Text("Henüz kalıcı bellek notu yok.", style = Mono.tiny, color = dim)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                memoryFacts.forEach { fact: BotMemoryFact ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(1.dp, rule),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(fact.text, style = Mono.tiny, color = ink, modifier = Modifier.weight(1f))
                            IconButton(
                                onClick = { memoryFacts = memoryFacts.filterNot { it.id == fact.id } },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Notu sil", tint = dim, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
            }
        }

        // Immutable Safety Rules Badges (Read-only)
        HorizontalDivider(color = rule)
        Text("Değiştirilemez Güvenlik Kuralları", style = MaterialTheme.typography.labelMedium, color = dim)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SafetyRuleBadge(Icons.Outlined.Lock, "Mimar Kilitli")
            SafetyRuleBadge(Icons.Outlined.Shield, "Auto-Merge Kapalı")
            SafetyRuleBadge(Icons.Outlined.VerifiedUser, "ProofGate Aktif")
            if (initial.readOnly) {
                SafetyRuleBadge(Icons.Outlined.Lock, "Salt-Okunur (ResearcherBot)")
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (!isNew && onDelete != null) {
                OutlinedButton(
                    onClick = onDelete,
                    border = BorderStroke(1.dp, rule),
                ) {
                    Text("Sil", color = dim)
                }
            }
            Spacer(Modifier.weight(1f))
            OutlinedButton(onClick = onDismiss, border = BorderStroke(1.dp, rule)) {
                Text("Vazgeç", color = ink)
            }
            Button(
                onClick = {
                    val saved = initial.copy(
                        name = name,
                        handle = handle,
                        roleInstruction = roleInstruction,
                        defaultRepo = defaultRepo.trim(),
                        branchPrefix = branchPrefix.trim(),
                        supervisorModelId = supervisorModelId.trim(),
                        workerModelPolicy = workerPolicy,
                        autonomyLevel = autonomyLevel,
                        maxBudgetUsd = maxBudgetUsd,
                        dailyUsdCap = dailyUsdCap,
                        dailyTokenCap = dailyTokenCap * 1000L,
                        maxSupervisorTurns = maxTurns,
                        autoAskArchitect = autoAskArchitect,
                        architectEscalationFailures = escalationFailures,
                        maxCiRetries = maxCiRetries,
                        preferredSkillCategories = categories,
                        notifyOnlyOnFinalOrPause = notifyOnlyFinal,
                        allowAutoMerge = false,
                        persistentMemory = memoryFacts,
                        preferVpsPersistent = preferVpsPersistent,
                        enableShellTool = enableShellTool,
                        maxWorkerTurns = maxWorkerTurns,
                        autoRebase = autoRebase,
                        waitForCi = waitForCi,
                    ).sanitized()
                    onSave(saved)
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                ),
            ) {
                Text("Kaydet")
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SafetyRuleBadge(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String) {
    val rule = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, rule),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
            Text(label, style = Mono.micro, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
