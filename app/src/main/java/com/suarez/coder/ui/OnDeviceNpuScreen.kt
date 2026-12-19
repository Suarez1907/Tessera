package com.suarez.coder.ui

import androidx.compose.ui.res.stringResource
import com.suarez.coder.R
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.execution.ExecutionMode
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import com.suarez.coder.ui.components.TesseraDarkSapphireCard
import com.suarez.coder.ui.components.TesseraDuotoneIcon
import com.suarez.coder.ui.components.TesseraFacetSwitch
import com.suarez.coder.ui.components.TesseraScreenHeader
import com.suarez.coder.ui.components.TesseraSurfaceCard
import com.suarez.coder.ui.components.tesseraSpatialCanvas
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.AgslQualityMode
import com.suarez.coder.ui.shader.AuraState
import com.suarez.coder.ui.shader.rememberShaderTelemetryState
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraTone
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** NPU Wheel v2 telemetri kartının LazyColumn anahtarı. */
private const val NPU_WHEEL_V2_TELEMETRY_KEY = "npu-wheel-v2" + "-telemetry" // gitleaks:allow

private data class NpuPresetBenchMeta(
    val preset: OnDeviceEmbeddingManager.ModelPreset,
    val shortName: String,
    val sizeLabel: String,
    val speedScore: Float,
    val qualityScore: Float,
    val tone: TesseraTone,
)

private val NPU_MODEL_COMPARISONS =
    listOf(
        NpuPresetBenchMeta(
            preset = OnDeviceEmbeddingManager.ModelPreset.MINILM_L6_V2,
            shortName = "all-MiniLM-L6-v2",
            sizeLabel = "~22 MB · Hızlı",
            speedScore = 0.96f,
            qualityScore = 0.72f,
            tone = TesseraTone.BOTS,
        ),
        NpuPresetBenchMeta(
            preset = OnDeviceEmbeddingManager.ModelPreset.MULTILINGUAL_E5_SMALL,
            shortName = "multilingual-e5-small",
            sizeLabel = "~113 MB · Çok Dilli TR+Kod",
            speedScore = 0.80f,
            qualityScore = 0.86f,
            tone = TesseraTone.CHAT,
        ),
        NpuPresetBenchMeta(
            preset = OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2,
            shortName = "EmbeddingGemma 2",
            sizeLabel = "~330 MB · 768-dim / 256-dim MRL",
            speedScore = 0.68f,
            qualityScore = 0.97f,
            tone = TesseraTone.NPU,
        ),
    )

internal fun npuPresetSizeLabel(
    preset: OnDeviceEmbeddingManager.ModelPreset,
    fallbackLabel: String,
    targetVectorDim: Int,
    selected: Boolean,
): String {
    if (preset != OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2) return fallbackLabel
    if (!selected) return "~330 MB · 768-dim / 256-dim MRL"
    val activeDim = if (targetVectorDim == OnDeviceEmbeddingManager.MATRYOSHKA_DIMS) "256-dim MRL" else "768-dim"
    return "~330 MB · 768-dim / 256-dim MRL ($activeDim)"
}

/**
 * 4. Ekran: Cihaz-İçi NPU (ONNX Runtime 1.32.0).
 *
 * - Koyu safir mozaik kart içinde çift yönlü dönen çekirdek yörünge animasyonu (`Canvas`)
 * - Canlı gecikme (`ms`) ve kosinüs benzerlik göstergesi + tek dokunuş benchmark
 * - 3 ONNX model karşılaştırma çubuğu + `TesseraFacetSwitch` + indirme/dosya seçimi
 */
@Suppress("ktlint:standard:function-naming")
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OnDeviceNpuScreen(
    vm: ChatViewModel,
    onOpenSettings: () -> Unit,
) {
    val isDark = LocalIsDark.current
    val s = vm.settings
    val embState by vm.embeddingManager.state.collectAsState()
    val unified = embState.unifiedModel
    val visionTower = embState.visionTower
    val intel =
        remember(embState, vm.settingsVersion, vm.hybridSearchTestResult) {
            vm.onDeviceIntelligenceTelemetry()
        }
    var modelUrl by remember(s.embeddingGemmaModelUrl) { mutableStateOf(s.embeddingGemmaModelUrl) }
    var visionUrl by remember(s.embeddingGemmaVisionOnnxUrl) { mutableStateOf(s.embeddingGemmaVisionOnnxUrl) }
    val listState = rememberLazyListState()

    val pickEmbeddingModel =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) vm.importUnifiedEmbeddingModel(uri)
        }

    val telemetry = rememberShaderTelemetryState(s)
    LaunchedEffect(vm.settingsVersion) { telemetry.qualityMode = s.agslQualityMode }
    LaunchedEffect(Unit) { vm.refreshNpuImpact() }

    val isReady = unified.status == OnDeviceEmbeddingManager.DownloadStatus.READY
    val isOrbitActive = embState.isBenchmarking || isReady
    val activeAura =
        when {
            embState.isBenchmarking -> AuraState.STREAMING
            isReady -> AuraState.BOTS_ACTIVE
            else -> AuraState.IDLE
        }
    LaunchedEffect(isOrbitActive, embState.isBenchmarking) {
        telemetry.syncActiveJobs(
            activeJobs = if (isOrbitActive) 1 else 0,
            running = embState.isBenchmarking,
        )
    }

    val scrollOffset by remember {
        derivedStateOf { listState.firstVisibleItemIndex * 0.14f + (listState.firstVisibleItemScrollOffset / 1800f) }
    }

    val activeAccel = OnnxEmbeddingEngine.ActiveAccelerator.fromLegacy(embState.activeAccelerator)
    val accelColor =
        when (activeAccel) {
            OnnxEmbeddingEngine.ActiveAccelerator.NNAPI -> TesseraSpatialPalette.SuccessEmerald
            OnnxEmbeddingEngine.ActiveAccelerator.CPU -> TesseraSpatialPalette.AccentAzure
            OnnxEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25 -> TesseraSpatialPalette.NpuFg
        }
    val sizeText =
        if (embState.totalDownloadedBytes > 0L) {
            String.format(Locale.US, "%.1f MB", embState.totalDownloadedBytes / (1024f * 1024f))
        } else {
            "0 MB"
        }
    val latencyText = embState.lastBenchmarkMs?.let { "$it ms" } ?: "—"
    val cosineText =
        embState.lastCosineSimilarity?.let {
            String.format(Locale.US, "%.3f", it)
        } ?: "—"

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .tesseraSpatialCanvas(isDark, telemetry, scrollOffset = scrollOffset, aura = activeAura),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
        ) {
            TesseraScreenHeader(
                title = "Cihaz-İçi NPU",
                subtitle = "ONNX Runtime 1.32 · ${activeAccel.badgeLabel} · ${embState.vectorDim}-dim",
                vm = vm,
                telemetry = telemetry,
                leading = {
                    TesseraDuotoneIcon(
                        icon = Icons.Outlined.Memory,
                        tone = TesseraTone.NPU,
                    )
                },
                trailing = {
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.pressScale(hapticOnPress = false),
                    ) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Ayarlar", tint = coder.muted)
                    }
                },
            )

            // Alt gezinme çubuğu + sistem hareket çubuğu altında kırpılmayı önle:
            // gerçek navigationBars inset'i + yüzen alt çubuk payı (132.dp).
            val bottomInset =
                WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 132.dp
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = bottomInset),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // 1. Koyu Safir Mozaik Kart + Çift Yönlü Dönen Çekirdek Yörünge Animasyonu
                item(key = "npu-hero-orbit") {
                    TesseraDarkSapphireCard(showMosaicGrid = true) {
                        Column(
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        "Sinirsel Vektör Çekirdeği",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = Color.White,
                                    )
                                    Text(
                                        "NNAPI → 4-thread CPU XNNPACK → BM25",
                                        style = Mono.tiny,
                                        color = Color.White.copy(alpha = 0.74f),
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = accelColor.copy(alpha = 0.22f),
                                    border = BorderStroke(0.7.dp, accelColor.copy(alpha = 0.55f)),
                                ) {
                                    Text(
                                        activeAccel.badgeLabel,
                                        style = Mono.micro.copy(fontWeight = FontWeight.SemiBold),
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                NpuDualOrbitCoreCanvas(
                                    phaseSec = { telemetry.frameTimeSec.toFloat() },
                                    animate = telemetry.clockRunning && s.agslQualityMode != AgslQualityMode.POWER_SAVE_0FPS,
                                    accelLabel = activeAccel.shortLabel,
                                    accentColor = accelColor,
                                    modifier = Modifier.size(112.dp),
                                )
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        NpuHeroStatBox(
                                            label = "Gecikme",
                                            value = latencyText,
                                            modifier = Modifier.weight(1f),
                                        )
                                        NpuHeroStatBox(
                                            label = "Kosinüs",
                                            value = cosineText,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        NpuHeroStatBox(
                                            label = "Boyut",
                                            value = sizeText,
                                            modifier = Modifier.weight(1f),
                                        )
                                        NpuHeroStatBox(
                                            label = "Matryoshka",
                                            value = "${embState.vectorDim}-dim",
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                }
                            }

                            if (embState.benchmarkSummary.isNotBlank()) {
                                Text(
                                    embState.benchmarkSummary,
                                    style = Mono.tiny,
                                    color = Color.White.copy(alpha = 0.85f),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    unified.fileName.ifBlank { "Model seçilmedi (BM25/VPS aktif)" },
                                    style = Mono.tiny,
                                    color = Color.White.copy(alpha = 0.72f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                                )
                                Button(
                                    onClick = { vm.benchmarkEmbeddings() },
                                    enabled = !embState.isBenchmarking,
                                    colors =
                                        ButtonDefaults.buttonColors(
                                            containerColor = TesseraSpatialPalette.AccentAzure,
                                            contentColor = Color.White,
                                        ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                ) {
                                    Icon(Icons.Outlined.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        if (embState.isBenchmarking) "Test..." else "Canlı Test (ms)",
                                        style = Mono.tiny.copy(fontWeight = FontWeight.SemiBold),
                                    )
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                listOf(
                                    OnDeviceEmbeddingManager.NATIVE_DIMS to "Tam 768-dim",
                                    OnDeviceEmbeddingManager.MATRYOSHKA_DIMS to "Hafif 256-dim",
                                ).forEach { (dimValue, dimLabel) ->
                                    val selected = embState.targetVectorDim == dimValue
                                    Surface(
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) TesseraSpatialPalette.AccentAzure else Color.White.copy(alpha = 0.12f),
                                        border =
                                            BorderStroke(
                                                width = 0.8.dp,
                                                color = if (selected) Color.White.copy(alpha = 0.65f) else Color.White.copy(alpha = 0.2f),
                                            ),
                                        modifier = Modifier.clickable { vm.setEmbeddingTargetDim(dimValue) },
                                    ) {
                                        Text(
                                            text = dimLabel,
                                            style = Mono.micro.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                                            color = Color.White,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                OutlinedButton(
                                    onClick = { vm.runHybridSearchDiagnostic() },
                                    enabled = !vm.hybridSearchTesting,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        if (vm.hybridSearchTesting) "Aranıyor..." else "Hibrit Arama Testi",
                                        style = Mono.micro,
                                        color = Color.White,
                                    )
                                }
                            }

                            Text(
                                "İndeks: ${intel.indexedFilesCount} dosya / ${intel.indexedChunksCount} parça · Arşiv: ${intel.offlineDecisionCount} karar · ${intel.offlinePrCount} PR · ${intel.offlineRecoveryCount} kurtarma · Vision: ${if (intel.visionTowerReady) "Aktif" else "Pasif"}",
                                style = Mono.micro,
                                color = Color.White.copy(alpha = 0.78f),
                            )

                            if (vm.hybridSearchTestResult.isNotBlank()) {
                                Text(
                                    "Hibrit Sonuç: ${vm.hybridSearchTestResult}",
                                    style = Mono.micro,
                                    color = Color(0xFFA7F3D0),
                                )
                            }

                            if (embState.lastErrorDiagnostics.isNotBlank()) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = Color.Black.copy(alpha = 0.28f),
                                    border = BorderStroke(0.6.dp, Color.White.copy(alpha = 0.16f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    SelectionContainer {
                                        Text(
                                            "Motor Teşhisi: ${embState.lastErrorDiagnostics}",
                                            style = Mono.micro,
                                            color = Color(0xFFFDE68A),
                                            modifier = Modifier.padding(10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 1b. Yürütme Modu 3'lü Seçici (Sıfır VPS · Hibrit · VPS Persistent)
                item(key = "execution-mode-selector") {
                    ExecutionModeSelectorCard(vm = vm)
                }

                // 2. 3 Model Karşılaştırma Çubukları
                item(key = "npu-model-comparison") {
                    TesseraSurfaceCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                TesseraDuotoneIcon(
                                    icon = Icons.Outlined.Speed,
                                    tone = TesseraTone.NPU,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "3 Model Karşılaştırması",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        "Hız vs Anlamsal Kalite · APK içine gömülmez",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = coder.muted,
                                    )
                                }
                            }

                            NPU_MODEL_COMPARISONS.forEach { item ->
                                val selected =
                                    modelUrl.trim() == item.preset.defaultUrl ||
                                        unified.fileName == item.preset.defaultFileName
                                val resolvedMeta =
                                    item.copy(
                                        sizeLabel =
                                            npuPresetSizeLabel(
                                                preset = item.preset,
                                                fallbackLabel = item.sizeLabel,
                                                targetVectorDim = embState.targetVectorDim,
                                                selected = selected,
                                            ),
                                    )
                                NpuModelComparisonBarRow(
                                    meta = resolvedMeta,
                                    selected = selected,
                                    onSelect = {
                                        modelUrl = item.preset.defaultUrl
                                        s.embeddingGemmaModelUrl = item.preset.defaultUrl
                                    },
                                )
                            }
                        }
                    }
                }

                // 3. ONNX Model İndirme & Dosya Seçici Yönetimi (TesseraFacetSwitch)
                item(key = "npu-model-manager") {
                    val statusLabel =
                        when (unified.status) {
                            OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED -> {
                                "İndirilmedi"
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
                                val mb = unified.downloadedBytes / (1024f * 1024f)
                                val tot = unified.totalBytes / (1024f * 1024f)
                                if (unified.totalBytes > 0L) {
                                    String.format(Locale.US, "%%%d · %.1f MB / %.1f MB", unified.progressPercent, mb, tot)
                                } else {
                                    String.format(Locale.US, "İndiriliyor · %.1f MB", mb)
                                }
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> {
                                "İptal edildi"
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.READY -> {
                                String.format(
                                    Locale.US,
                                    "Hazır · %s (%.1f MB%s)",
                                    unified.fileName.ifBlank { "model.onnx" },
                                    unified.downloadedBytes / (1024f * 1024f),
                                    if (unified.tokenizerReady) " · Tokenizer ✓" else " · Tokenizer eksik",
                                )
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.ERROR -> {
                                "Hata: ${unified.errorMessage ?: "bilinmeyen"}"
                            }
                        }

                    TesseraSurfaceCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                TesseraDuotoneIcon(
                                    icon = Icons.Outlined.Memory,
                                    tone = TesseraTone.NPU,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "Cihaz-İçi ONNX Modeli",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        statusLabel,
                                        style = Mono.tiny,
                                        color =
                                            if (unified.status == OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
                                                TesseraSpatialPalette.AlertCoral
                                            } else {
                                                coder.muted
                                            },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TesseraFacetSwitch(
                                    checked = unified.enabled,
                                    onCheckedChange = { vm.setUnifiedEmbeddingEnabled(it) },
                                    activeColor = TesseraSpatialPalette.NpuFg,
                                    contentDescription = "Cihaz-İçi ONNX Motoru",
                                )
                            }

                            if (unified.status == OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                                if (unified.totalBytes > 0L) {
                                    LinearProgressIndicator(
                                        progress = { unified.progress },
                                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                        color = TesseraSpatialPalette.NpuFg,
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                        color = TesseraSpatialPalette.NpuFg,
                                    )
                                }
                            }

                            OutlinedTextField(
                                value = modelUrl,
                                onValueChange = {
                                    modelUrl = it
                                    s.embeddingGemmaModelUrl = it
                                },
                                label = { Text(stringResource(R.string.ui_onnx_onnx_model_url)) },
                                singleLine = true,
                                textStyle = Mono.tiny,
                                shape = RoundedCornerShape(14.dp),
                                colors =
                                    OutlinedTextFieldDefaults.colors(
                                        unfocusedBorderColor = coder.border,
                                        focusedBorderColor = TesseraSpatialPalette.NpuFg,
                                    ),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (unified.status == OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                                    OutlinedButton(onClick = { vm.cancelUnifiedEmbeddingDownload() }) {
                                        Text(stringResource(R.string.ui_iptal))
                                    }
                                } else {
                                    Button(
                                        onClick = { vm.downloadUnifiedEmbeddingModel(modelUrl) },
                                        colors =
                                            ButtonDefaults.buttonColors(
                                                containerColor = TesseraSpatialPalette.PrimaryBlue,
                                                contentColor = Color.White,
                                            ),
                                    ) {
                                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            if (unified.status == OnDeviceEmbeddingManager.DownloadStatus.READY) {
                                                "Yeniden İndir"
                                            } else {
                                                "İndir"
                                            },
                                        )
                                    }
                                    OutlinedButton(onClick = { pickEmbeddingModel.launch(arrayOf("*/*")) }) {
                                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(stringResource(R.string.ui_telefondan_dosya_sec))
                                    }
                                }
                                if (unified.downloadedBytes > 0L ||
                                    unified.status == OnDeviceEmbeddingManager.DownloadStatus.READY
                                ) {
                                    TextButton(onClick = { vm.deleteUnifiedEmbeddingModel() }) {
                                        Icon(
                                            Icons.Outlined.DeleteOutline,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = TesseraSpatialPalette.AlertCoral,
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.ui_sil), color = TesseraSpatialPalette.AlertCoral)
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "npu-impact-savings") {
                    NpuImpactSavingsCard(snapshot = vm.npuImpact)
                }

                item(key = "npu-device-shields") {
                    val version = vm.settingsVersion
                    val flags =
                        remember(version) {
                            com.suarez.coder.edge.OnDeviceGuardFlags(
                                secretMask = s.guardSecretMask,
                                duplicateWarning = s.guardDuplicateWarn,
                                jobDigest = s.guardJobDigest,
                                intentRouting = s.guardIntentRoute,
                            )
                        }
                    OnDeviceShieldsCard(
                        flags = flags,
                        stats = vm.onDeviceGuardStats,
                        onToggle = { shield, on ->
                            when (shield) {
                                OnDeviceShield.SECRET_MASK -> s.guardSecretMask = on
                                OnDeviceShield.DUPLICATE -> s.guardDuplicateWarn = on
                                OnDeviceShield.JOB_DIGEST -> s.guardJobDigest = on
                                OnDeviceShield.INTENT_ROUTE -> s.guardIntentRoute = on
                            }
                            vm.refreshSettings()
                        },
                    )
                }

                // 3b. NPU Wheel v2 Telemetri Kartı (Çift Merkezli L1 + FailureChord + Hiperçark Önek)
                item(key = NPU_WHEEL_V2_TELEMETRY_KEY) {
                    val wt = vm.wheelTelemetry
                    val hashShort = if (wt.activePrefixHash.isNotBlank()) "#${wt.activePrefixHash.take(8)}" else "—"
                    TesseraSurfaceCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "NPU Wheel v2 · Dual-Hub & Hiperçark",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                val fromVps = vm.wheelTelemetryFromVps
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color =
                                        if (fromVps) {
                                            TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.16f)
                                        } else {
                                            coder.muted.copy(alpha = 0.14f)
                                        },
                                ) {
                                    Text(
                                        if (fromVps) "VPS Canlı" else "Yerel",
                                        style = Mono.tiny,
                                        color = if (fromVps) TesseraSpatialPalette.PrimaryBlue else coder.muted,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                            Text(
                                "${intel.wheelActiveRingLabel} · Paralel İşçi: ${wt.parallelWorkerCount} · FailureChord: ${wt.failureChordCount}",
                                style = Mono.tiny,
                                color = TesseraSpatialPalette.PrimaryBlue,
                            )
                            Text(
                                "L1 Kilit: ${wt.l1LockedFilesCount} dosya (çakışma: ${wt.l1LockConflictCount}) · Önek Hash: $hashShort · Cache Tekrar: %${wt.prefixCacheReusePercent}",
                                style = Mono.tiny,
                                color = coder.muted,
                            )
                        }
                    }
                }

                // 4. EmbeddingGemma 2 Vision Tower (Görsel → Compose/UI Ortak Uzay)
                item(key = "npu-vision-tower") {
                    val vStatusLabel =
                        when (visionTower.status) {
                            OnDeviceEmbeddingManager.DownloadStatus.NOT_DOWNLOADED -> {
                                "İndirilmedi (yokken metin-only sürer)"
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING -> {
                                val mb = visionTower.downloadedBytes / (1024f * 1024f)
                                val tot = visionTower.totalBytes / (1024f * 1024f)
                                if (visionTower.totalBytes > 0L) {
                                    String.format(Locale.US, "%%%d · %.1f MB / %.1f MB", visionTower.progressPercent, mb, tot)
                                } else {
                                    String.format(Locale.US, "İndiriliyor · %.1f MB", mb)
                                }
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.PAUSED -> {
                                "İptal edildi"
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.READY -> {
                                String.format(
                                    Locale.US,
                                    "Hazır · %s (%.1f MB)",
                                    visionTower.fileName.ifBlank { OnDeviceEmbeddingManager.GEMMA2_VISION_FILE_NAME },
                                    visionTower.downloadedBytes / (1024f * 1024f),
                                )
                            }

                            OnDeviceEmbeddingManager.DownloadStatus.ERROR -> {
                                "Hata: ${visionTower.errorMessage ?: "bilinmeyen"}"
                            }
                        }

                    TesseraSurfaceCard {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                TesseraDuotoneIcon(
                                    icon = Icons.Outlined.Speed,
                                    tone = TesseraTone.COCKPIT,
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        "EmbeddingGemma 2 Vision Tower",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                    Text(
                                        vStatusLabel,
                                        style = Mono.tiny,
                                        color =
                                            if (visionTower.status == OnDeviceEmbeddingManager.DownloadStatus.ERROR) {
                                                TesseraSpatialPalette.AlertCoral
                                            } else {
                                                coder.muted
                                            },
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TesseraFacetSwitch(
                                    checked = visionTower.enabled,
                                    onCheckedChange = { vm.setVisionTowerEnabled(it) },
                                    activeColor = TesseraSpatialPalette.CockpitFg,
                                    contentDescription = "Vision Tower Etkin",
                                )
                            }

                            if (visionTower.status == OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                                if (visionTower.totalBytes > 0L) {
                                    LinearProgressIndicator(
                                        progress = { visionTower.progress },
                                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                        color = TesseraSpatialPalette.CockpitFg,
                                    )
                                } else {
                                    LinearProgressIndicator(
                                        modifier = Modifier.fillMaxWidth().clip(CircleShape),
                                        color = TesseraSpatialPalette.CockpitFg,
                                    )
                                }
                            }

                            OutlinedTextField(
                                value = visionUrl,
                                onValueChange = {
                                    visionUrl = it
                                    s.embeddingGemmaVisionOnnxUrl = it
                                },
                                label = { Text(stringResource(R.string.ui_vision_tower_onnx_url)) },
                                singleLine = true,
                                textStyle = Mono.tiny,
                                shape = RoundedCornerShape(14.dp),
                                colors =
                                    OutlinedTextFieldDefaults.colors(
                                        unfocusedBorderColor = coder.border,
                                        focusedBorderColor = TesseraSpatialPalette.CockpitFg,
                                    ),
                                modifier = Modifier.fillMaxWidth(),
                            )

                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (visionTower.status == OnDeviceEmbeddingManager.DownloadStatus.DOWNLOADING) {
                                    OutlinedButton(onClick = { vm.cancelVisionTowerDownload() }) {
                                        Text(stringResource(R.string.ui_iptal))
                                    }
                                } else {
                                    Button(
                                        onClick = { vm.downloadVisionTower(visionUrl) },
                                        colors =
                                            ButtonDefaults.buttonColors(
                                                containerColor = TesseraSpatialPalette.CockpitFg,
                                                contentColor = Color.White,
                                            ),
                                    ) {
                                        Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(5.dp))
                                        Text(
                                            if (visionTower.status == OnDeviceEmbeddingManager.DownloadStatus.READY) {
                                                "Vision Tower Yeniden İndir"
                                            } else {
                                                "Vision Tower İndir"
                                            },
                                        )
                                    }
                                }
                                if (visionTower.downloadedBytes > 0L ||
                                    visionTower.status == OnDeviceEmbeddingManager.DownloadStatus.READY
                                ) {
                                    TextButton(onClick = { vm.deleteVisionTower() }) {
                                        Icon(
                                            Icons.Outlined.DeleteOutline,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = TesseraSpatialPalette.AlertCoral,
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(stringResource(R.string.ui_sil), color = TesseraSpatialPalette.AlertCoral)
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "npu-bottom-spacer") {
                    Spacer(Modifier.navigationBarsPadding().height(12.dp))
                }
            }
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun NpuDualOrbitCoreCanvas(
    phaseSec: () -> Float,
    animate: Boolean,
    accelLabel: String,
    accentColor: Color,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val angleBase = if (animate) phaseSec() else 0f
            val center = Offset(size.width * 0.5f, size.height * 0.5f)
            val outerR = (minOf(size.width, size.height) * 0.44f).coerceAtLeast(10f)
            val innerR = outerR * 0.64f

            // Dış yörünge (saat yönünde)
            drawCircle(
                color = Color.White.copy(alpha = 0.22f),
                radius = outerR,
                center = center,
                style =
                    Stroke(
                        width = 1.6.dp.toPx(),
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f),
                    ),
            )
            val outerAngle = angleBase * 0.85f
            for (i in 0 until 3) {
                val theta = outerAngle + (i * (2f * PI.toFloat() / 3f))
                val nodeCenter =
                    Offset(
                        x = center.x + cos(theta) * outerR,
                        y = center.y + sin(theta) * outerR,
                    )
                drawCircle(
                    color = accentColor.copy(alpha = 0.38f),
                    radius = 5.dp.toPx(),
                    center = nodeCenter,
                )
                drawCircle(
                    color = accentColor,
                    radius = 2.6.dp.toPx(),
                    center = nodeCenter,
                )
            }

            // İç yörünge (saat yönünün tersine)
            drawCircle(
                color = TesseraSpatialPalette.AuroraViolet.copy(alpha = 0.42f),
                radius = innerR,
                center = center,
                style = Stroke(width = 1.4.dp.toPx()),
            )
            val innerAngle = -angleBase * 1.35f + 0.5f
            for (i in 0 until 3) {
                val theta = innerAngle + (i * (2f * PI.toFloat() / 3f))
                val nodeCenter =
                    Offset(
                        x = center.x + cos(theta) * innerR,
                        y = center.y + sin(theta) * innerR,
                    )
                drawCircle(
                    color = TesseraSpatialPalette.AuroraViolet.copy(alpha = 0.9f),
                    radius = 2.4.dp.toPx(),
                    center = nodeCenter,
                )
            }

            // Çekirdek halosu
            drawCircle(
                color = accentColor.copy(alpha = 0.24f),
                radius = outerR * 0.40f,
                center = center,
            )
        }
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = Color.White.copy(alpha = 0.14f),
            border = BorderStroke(0.7.dp, Color.White.copy(alpha = 0.30f)),
        ) {
            Text(
                text = accelLabel,
                style = Mono.micro.copy(fontWeight = FontWeight.Bold),
                color = Color.White,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun NpuHeroStatBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = Color.White.copy(alpha = 0.10f),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = label,
                style = Mono.micro,
                color = Color.White.copy(alpha = 0.68f),
                maxLines = 1,
            )
            Text(
                text = value,
                style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun NpuModelComparisonBarRow(
    meta: NpuPresetBenchMeta,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    val isDark = LocalIsDark.current
    Surface(
        shape = RoundedCornerShape(16.dp),
        color =
            if (selected) {
                meta.tone.containerColor(
                    isDark,
                )
            } else {
                (if (isDark) SapphirePalette.Interactive else TesseraSpatialPalette.CanvasGrouped)
            },
        border =
            BorderStroke(
                width = if (selected) 1.dp else 0.5.dp,
                color = if (selected) meta.tone.fg.copy(alpha = 0.45f) else coder.border,
            ),
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .pressScale(targetScale = 0.985f, hapticOnPress = false)
                .clickable(onClick = onSelect),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Memory,
                    tone = meta.tone,
                    boxSize = 28.dp,
                    iconSize = 15.dp,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        meta.shortName,
                        style = Mono.small.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        meta.sizeLabel,
                        style = Mono.micro,
                        color = coder.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (selected) {
                    Icon(
                        Icons.Outlined.CheckCircle,
                        contentDescription = "Seçili",
                        tint = meta.tone.fg,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            NpuComparisonTrack("Hız", meta.speedScore, meta.tone.fg)
            NpuComparisonTrack("Kalite", meta.qualityScore, TesseraSpatialPalette.PrimaryBlue)
        }
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
private fun NpuComparisonTrack(
    label: String,
    fraction: Float,
    color: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            label,
            style = Mono.micro,
            color = coder.muted,
            modifier = Modifier.width(44.dp),
        )
        Box(
            modifier =
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(coder.border),
        ) {
            Box(
                modifier =
                    Modifier
                        .fillMaxWidth(fraction.coerceIn(0.05f, 1f))
                        .fillMaxHeight()
                        .clip(CircleShape)
                        .background(color),
            )
        }
        Text(
            "%${(fraction * 100).toInt()}",
            style = Mono.micro,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Suppress("ktlint:standard:function-naming")
@Composable
fun ExecutionModeSelectorCard(
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
) {
    val selectedMode = remember(vm.settings.executionMode, vm.settingsVersion) { vm.settings.executionMode }
    val effectiveMode = vm.effectiveExecutionMode
    val fallbackNotice = vm.executionModeNotice

    TesseraSurfaceCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TesseraDuotoneIcon(
                    icon = Icons.Outlined.Bolt,
                    tone = TesseraTone.VPS,
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        "Yürütme Modu",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "Aktif: ${effectiveMode.badgeLabel}" +
                            if (effectiveMode != selectedMode) " (Seçili: ${selectedMode.badgeLabel} → düşüldü)" else "",
                        style = Mono.tiny,
                        color = coder.muted,
                        modifier = Modifier.testTag("exec_mode_active_label"),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                ExecutionMode.entries.forEach { mode ->
                    val isSelected = selectedMode == mode
                    Surface(
                        onClick = { vm.setExecutionMode(mode) },
                        shape = RoundedCornerShape(12.dp),
                        color =
                            if (isSelected) {
                                TesseraSpatialPalette.PrimaryBlue.copy(alpha = 0.16f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
                            },
                        border =
                            BorderStroke(
                                width = if (isSelected) 1.dp else 0.6.dp,
                                color = if (isSelected) TesseraSpatialPalette.PrimaryBlue else coder.border,
                            ),
                        modifier = Modifier.weight(1f).pressScale(hapticOnPress = false).testTag("exec_mode_option_${mode.name}"),
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = mode.badgeLabel,
                                style =
                                    Mono.micro.copy(
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    ),
                                color = if (isSelected) TesseraSpatialPalette.PrimaryBlue else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Text(
                text = selectedMode.description,
                style = MaterialTheme.typography.bodySmall,
                color = coder.muted,
            )

            if (!fallbackNotice.isNullOrBlank()) {
                Text(
                    text = fallbackNotice,
                    style = Mono.tiny,
                    color = TesseraSpatialPalette.WarningAmber,
                )
            }
        }
    }
}
