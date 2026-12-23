package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.suarez.coder.council.KonseyConfig
import com.suarez.coder.council.KonseyConfigSeeder
import com.suarez.coder.council.KonseySeat
import com.suarez.coder.llm.ModelRef
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import java.util.UUID

/**
 * Bottom sheet for editing the 2–6 member council roster (model, display name, avatar color,
 * perspective lens) and the Konsey Başkanı (Chairman) model.
 */
@Composable
internal fun KonseyConfigSheet(
    vm: ChatViewModel,
    onDismiss: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val current = vm.konseyConfig
    val options = remember(vm.settingsVersion) { vm.konseyModelOptions() }
    val draftSeats = remember(current) {
        mutableStateListOf<KonseySeat>().apply { addAll(current.seats) }
    }
    var draftChairman by remember(current) { mutableStateOf(current.chairman) }
    var draftChairmanName by remember(current) { mutableStateOf(current.chairmanDisplayName) }
    var draftDebateRounds by remember(current) {
        mutableStateOf(
            current.debateRounds.coerceIn(
                KonseyConfig.MIN_DEBATE_ROUNDS,
                KonseyConfig.MAX_DEBATE_ROUNDS,
            ),
        )
    }
    var pickForSeatIndex by remember { mutableStateOf<Int?>(null) }
    var pickChairman by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .navigationBarsPadding()
            .padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.ui_konsey_kadrosu), style = MaterialTheme.typography.headlineSmall)
                Text(
                    "2–6 üye + 1 Konsey Başkanı seçin (kilitli rol ayarlarına dokunmaz)",
                    style = MaterialTheme.typography.bodySmall,
                    color = coder.muted,
                )
            }
            TextButton(
                onClick = {
                    val seeded = KonseyConfigSeeder.autoSeedFromSettings(vm.settings)
                    draftSeats.clear()
                    draftSeats.addAll(seeded.seats)
                    draftChairman = seeded.chairman
                    draftChairmanName = seeded.chairmanDisplayName
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.ui_oto_doldur), style = MaterialTheme.typography.labelMedium)
            }
        }

        // ---- Chairman selector ----
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (isDark) SapphirePalette.Panel else Color(0xFFF8F9FB),
            border = BorderStroke(0.7.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Konsey Başkanı (Chairman)",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFFD97706),
                )
                Surface(
                    onClick = { pickChairman = true },
                    shape = RoundedCornerShape(12.dp),
                    color = if (isDark) SapphirePalette.Interactive else Color.White,
                    border = BorderStroke(0.6.dp, coder.border),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                draftChairman.model,
                                style = Mono.small,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${draftChairman.provider.label} · " +
                                    if (vm.konseyProviderConfigured(draftChairman.provider)) "Anahtar hazır" else "Anahtar yok",
                                style = Plain.tiny,
                                color = if (vm.konseyProviderConfigured(draftChairman.provider)) {
                                    TesseraSpatialPalette.SuccessEmerald
                                } else {
                                    coder.muted
                                },
                            )
                        }
                        Text(stringResource(R.string.ui_degistir), style = MaterialTheme.typography.labelMedium, color = TesseraSpatialPalette.PrimaryBlue)
                    }
                }
            }
        }

        // ---- Debate round count selector (1..10) ----
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = if (isDark) SapphirePalette.Panel else Color(0xFFF8F9FB),
            border = BorderStroke(0.7.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Tartışma Tur Sayısı",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            if (draftDebateRounds == 1) {
                                "Yalnızca Tur 1 ilk görüşler + anonim oylama"
                            } else {
                                "Tur 1 ilk görüşler + Tur 2–$draftDebateRounds çapraz tartışma"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = coder.muted,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            onClick = {
                                if (draftDebateRounds > KonseyConfig.MIN_DEBATE_ROUNDS) {
                                    draftDebateRounds--
                                }
                            },
                            enabled = draftDebateRounds > KonseyConfig.MIN_DEBATE_ROUNDS,
                            shape = CircleShape,
                            color = if (isDark) SapphirePalette.Interactive else Color.White,
                            border = BorderStroke(0.6.dp, coder.border),
                            modifier = Modifier.size(32.dp).testTag("konsey_rounds_minus"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.Remove,
                                    contentDescription = "Turu azalt",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = TesseraSpatialPalette.PrimaryBlue.copy(alpha = if (isDark) 0.22f else 0.11f),
                        ) {
                            Text(
                                "$draftDebateRounds Tur",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = TesseraSpatialPalette.PrimaryBlue,
                                modifier = Modifier
                                    .padding(horizontal = 11.dp, vertical = 5.dp)
                                    .testTag("konsey_rounds_value"),
                            )
                        }
                        Surface(
                            onClick = {
                                if (draftDebateRounds < KonseyConfig.MAX_DEBATE_ROUNDS) {
                                    draftDebateRounds++
                                }
                            },
                            enabled = draftDebateRounds < KonseyConfig.MAX_DEBATE_ROUNDS,
                            shape = CircleShape,
                            color = if (isDark) SapphirePalette.Interactive else Color.White,
                            border = BorderStroke(0.6.dp, coder.border),
                            modifier = Modifier.size(32.dp).testTag("konsey_rounds_plus"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Rounded.Add,
                                    contentDescription = "Turu artır",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(1, 2, 3, 5, 10).forEach { preset ->
                        val active = draftDebateRounds == preset
                        Surface(
                            onClick = { draftDebateRounds = preset },
                            shape = RoundedCornerShape(50),
                            color = if (active) TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.16f) else Color.Transparent,
                            border = BorderStroke(
                                0.6.dp,
                                if (active) TesseraSpatialPalette.PrimaryBlue else coder.border,
                            ),
                            modifier = Modifier.testTag("konsey_rounds_preset_$preset"),
                        ) {
                            Text(
                                "$preset Tur",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) TesseraSpatialPalette.PrimaryBlue else coder.muted,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(color = coder.border)

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Konsey Üyeleri (${draftSeats.size}/${KonseyConfig.MAX_SEATS})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            if (draftSeats.size < KonseyConfig.MAX_SEATS) {
                OutlinedButton(
                    onClick = {
                        val idx = draftSeats.size
                        val existingKeys = draftSeats.mapTo(HashSet()) { it.modelRef.key }
                        val nextRef = options.firstOrNull { it.key !in existingKeys }
                            ?: KonseyConfig.defaultSeats()[idx % KonseyConfig.defaultSeats().size].modelRef
                        draftSeats.add(
                            KonseySeat(
                                id = "seat-" + UUID.randomUUID().toString().take(6),
                                modelRef = nextRef,
                                displayName = nextRef.model.substringAfterLast('/'),
                                avatarColorHex = KonseySeat.DEFAULT_AVATAR_COLORS[idx % KonseySeat.DEFAULT_AVATAR_COLORS.size],
                                lens = KonseySeat.DEFAULT_LENSES[idx % KonseySeat.DEFAULT_LENSES.size],
                            ),
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(50),
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_uye_ekle), style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        draftSeats.forEachIndexed { idx, seat ->
            KonseySeatEditorCard(
                index = idx,
                seat = seat,
                providerReady = vm.konseyProviderConfigured(seat.modelRef.provider),
                canRemove = draftSeats.size > KonseyConfig.MIN_SEATS,
                onPickModel = { pickForSeatIndex = idx },
                onUpdate = { updated -> draftSeats[idx] = updated },
                onRemove = {
                    if (draftSeats.size > KonseyConfig.MIN_SEATS) {
                        draftSeats.removeAt(idx)
                    }
                },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(stringResource(R.string.ui_vazgec))
            }
            Button(
                onClick = {
                    vm.updateKonseyConfig(
                        KonseyConfig(
                            seats = draftSeats.toList(),
                            chairman = draftChairman,
                            chairmanDisplayName = draftChairmanName.ifBlank { draftChairman.model.substringAfterLast('/') },
                            debateRounds = draftDebateRounds,
                        ),
                    )
                    onDismiss()
                },
                modifier = Modifier.weight(1f).height(46.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(stringResource(R.string.ui_kaydet), fontWeight = FontWeight.SemiBold)
            }
        }
    }

    if (pickChairman) {
        KonseyModelPickerDialog(
            title = "Konsey Başkanı Seç",
            current = draftChairman,
            options = options,
            isConfigured = vm::konseyProviderConfigured,
            priceOf = vm::priceLabel,
            onPick = { ref ->
                draftChairman = ref
                draftChairmanName = ref.model.substringAfterLast('/')
                pickChairman = false
            },
            onDismiss = { pickChairman = false },
        )
    }

    pickForSeatIndex?.let { seatIdx ->
        val currentSeat = draftSeats.getOrNull(seatIdx)
        if (currentSeat != null) {
            KonseyModelPickerDialog(
                title = "Üye #${seatIdx + 1} Modeli",
                current = currentSeat.modelRef,
                options = options,
                isConfigured = vm::konseyProviderConfigured,
                priceOf = vm::priceLabel,
                onPick = { ref ->
                    val oldDefault = currentSeat.modelRef.model.substringAfterLast('/')
                    val nextName = if (currentSeat.displayName.isBlank() || currentSeat.displayName == oldDefault) {
                        ref.model.substringAfterLast('/')
                    } else {
                        currentSeat.displayName
                    }
                    draftSeats[seatIdx] = currentSeat.copy(modelRef = ref, displayName = nextName)
                    pickForSeatIndex = null
                },
                onDismiss = { pickForSeatIndex = null },
            )
        }
    }
}

@Composable
private fun KonseySeatEditorCard(
    index: Int,
    seat: KonseySeat,
    providerReady: Boolean,
    canRemove: Boolean,
    onPickModel: () -> Unit,
    onUpdate: (KonseySeat) -> Unit,
    onRemove: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val accent = Color(seat.avatarColorHex)
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = if (isDark) SapphirePalette.Panel else Color.White,
        border = BorderStroke(0.7.dp, if (isDark) SapphirePalette.SpecularRim else Color(0xFFE5E7EB)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KonseyGeometricAvatar(
                    label = seat.shortLabel(),
                    color = accent,
                    size = 30.dp,
                )
                Text(
                    "Koltuk ${index + 1}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    KonseySeat.DEFAULT_AVATAR_COLORS.forEach { hex ->
                        val selected = hex == seat.avatarColorHex
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .background(Color(hex))
                                .then(
                                    if (selected) Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    else Modifier,
                                )
                                .clickable { onUpdate(seat.copy(avatarColorHex = hex)) },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (selected) {
                                Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                            }
                        }
                    }
                }
                if (canRemove) {
                    IconButton(onClick = onRemove, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Outlined.Delete, contentDescription = "Üyeyi çıkar", tint = coder.muted, modifier = Modifier.size(17.dp))
                    }
                }
            }

            Surface(
                onClick = onPickModel,
                shape = RoundedCornerShape(12.dp),
                color = if (isDark) SapphirePalette.Interactive else Color(0xFFF3F5F8),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            seat.modelRef.model,
                            style = Mono.small,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${seat.modelRef.provider.label} · " +
                                if (providerReady) "Anahtar hazır" else "Anahtar ayarlanmamış",
                            style = Plain.tiny,
                            color = if (providerReady) TesseraSpatialPalette.SuccessEmerald else coder.muted,
                        )
                    }
                    Text(stringResource(R.string.ui_model), style = MaterialTheme.typography.labelMedium, color = TesseraSpatialPalette.PrimaryBlue)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = seat.displayName,
                    onValueChange = { onUpdate(seat.copy(displayName = it)) },
                    label = { Text(stringResource(R.string.ui_gorunen_ad)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = seat.lens,
                    onValueChange = { onUpdate(seat.copy(lens = it)) },
                    label = { Text(stringResource(R.string.ui_perspektif_lens)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                KonseySeat.DEFAULT_LENSES.forEach { preset ->
                    val active = seat.lens.equals(preset, ignoreCase = true)
                    Surface(
                        onClick = { onUpdate(seat.copy(lens = preset)) },
                        shape = RoundedCornerShape(50),
                        color = if (active) accent.copy(alpha = 0.16f) else Color.Transparent,
                        border = BorderStroke(0.6.dp, if (active) accent else coder.border),
                    ) {
                        Text(
                            preset,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) accent else coder.muted,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KonseyModelPickerDialog(
    title: String,
    current: ModelRef,
    options: List<ModelRef>,
    isConfigured: (com.suarez.coder.data.Provider) -> Boolean,
    priceOf: (ModelRef) -> String,
    onPick: (ModelRef) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.ui_ara_ergo_qwen4_nemotron_gemini_bedrock)) },
                    textStyle = Mono.small,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                val q = query.trim()
                val shown = options.filter {
                    q.isBlank() ||
                        it.key.contains(q, ignoreCase = true) ||
                        it.provider.label.contains(q, ignoreCase = true)
                }
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(shown, key = { it.key }) { ref ->
                        val selected = ref.key == current.key
                        val configured = isConfigured(ref.provider)
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .clickable { onPick(ref) }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                        ) {
                            Text(
                                ref.model,
                                style = Mono.small,
                                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                "${ref.provider.label} · ${if (configured) "Aktif" else "Anahtar yok"} · ${priceOf(ref)}",
                                style = Plain.tiny,
                                color = if (configured) TesseraSpatialPalette.SuccessEmerald else coder.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_kapat)) } },
    )
}
