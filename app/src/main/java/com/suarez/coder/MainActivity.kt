package com.suarez.coder

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.suarez.coder.apk.ApkInstaller
import com.suarez.coder.apk.ApkLinks
import com.suarez.coder.ci.CiWatchService
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suarez.coder.ui.BotsScreen
import com.suarez.coder.ui.ChatScreen
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CockpitScreen
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.Mono
import com.suarez.coder.ui.SettingsScreen
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.shader.touchCaustic
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.SapphireShapes

class MainActivity : ComponentActivity() {
    private val vm: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBars(isDarkTheme(vm.settings.themeMode) ?: isSystemDark())
        handleInstallIntent(intent)
        setContent {
            @Suppress("UNUSED_VARIABLE") val v = vm.settingsVersion // re-read the theme when settings change
            val dark = isDarkTheme(vm.settings.themeMode) ?: isSystemInDarkTheme()
            LaunchedEffect(dark) { applySystemBars(dark) }
            CoderTheme(vm.settings.themeMode) {
                var showSettings by rememberSaveable { mutableStateOf(needsSetup()) }
                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                if (showSettings) {
                    BackHandler { showSettings = false; vm.refreshSettings() }
                    SettingsScreen(vm) { showSettings = false; vm.refreshSettings() }
                } else {
                    val isDarkThemeNow = LocalIsDark.current
                    val haptic = LocalHapticFeedback.current
                    Scaffold(
                        containerColor = if (isDarkThemeNow) SapphirePalette.Obsidian else MaterialTheme.colorScheme.background,
                        contentColor = MaterialTheme.colorScheme.onBackground,
                        contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        bottomBar = {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .navigationBarsPadding()
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                            ) {
                                Surface(
                                    shape = SapphireShapes.LargeShape,
                                    color = if (isDarkThemeNow) SapphirePalette.Glass.copy(alpha = 0.86f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                                    border = BorderStroke(1.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.24f)),
                                    shadowElevation = 8.dp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(SapphireShapes.LargeShape)
                                        .let { if (isDarkThemeNow) it.liquidGlass(blurRadius = 22.dp, refractionPx = 1.2f) else it },
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceEvenly,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        val tabs = listOf(
                                            Triple(0, "Sohbet", Icons.Outlined.ChatBubbleOutline),
                                            Triple(1, "Botlar", Icons.Outlined.SmartToy),
                                            Triple(2, "Kokpit", Icons.Outlined.Hub),
                                        )
                                        tabs.forEach { (idx, label, icon) ->
                                            val selected = selectedTab == idx
                                            val tint = if (selected) SapphirePalette.SapphireAccent else coder.muted
                                            Surface(
                                                shape = SapphireShapes.MediumShape,
                                                color = if (selected) SapphirePalette.SapphireAccent.copy(alpha = 0.14f) else Color.Transparent,
                                                border = if (selected) BorderStroke(0.8.dp, SapphirePalette.SapphireAccent.copy(alpha = 0.35f)) else null,
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .clip(SapphireShapes.MediumShape)
                                                    .touchCaustic(colorA = SapphirePalette.SapphireAccent, colorB = SapphirePalette.SapphireIris)
                                                    .clickable {
                                                        if (selectedTab != idx) {
                                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            selectedTab = idx
                                                        }
                                                    },
                                            ) {
                                                Column(
                                                    Modifier.padding(vertical = 7.dp),
                                                    horizontalAlignment = Alignment.CenterHorizontally,
                                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                                ) {
                                                    Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(19.dp))
                                                    Text(
                                                        label,
                                                        style = Mono.micro.copy(
                                                            fontSize = 10.sp,
                                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                        ),
                                                        color = tint,
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        },
                    ) { innerPadding ->
                        Box(
                            Modifier
                                .fillMaxSize()
                                .padding(bottom = innerPadding.calculateBottomPadding())
                                .consumeWindowInsets(WindowInsets.navigationBars),
                        ) {
                            when (selectedTab) {
                                0 -> ChatScreen(vm, onOpenSettings = { showSettings = true })
                                1 -> BotsScreen(
                                    vm = vm,
                                    onOpenChatSession = { chatId ->
                                        vm.openSession(chatId)
                                        selectedTab = 0
                                    },
                                    onOpenSettings = { showSettings = true },
                                )
                                else -> CockpitScreen(vm, onOpenSettings = { showSettings = true })
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleInstallIntent(intent)
    }

    /** "APK Kur" from the CI result notification: download (token-aware) and open the package installer. */
    private fun handleInstallIntent(intent: Intent?) {
        val url = intent?.getStringExtra(CiWatchService.EXTRA_INSTALL_URL) ?: return
        intent.removeExtra(CiWatchService.EXTRA_INSTALL_URL)
        val target = ApkLinks.find(url).firstOrNull()?.second ?: return
        Toast.makeText(this, "APK indiriliyor…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val file = vm.fetchApk(url, target)
            if (file == null) {
                Toast.makeText(this@MainActivity, "APK indirilemedi", Toast.LENGTH_LONG).show()
            } else if (!ApkInstaller.install(this@MainActivity, file)) {
                Toast.makeText(this@MainActivity, "Coder'a uygulama yükleme izni verin, sonra tekrar dokunun", Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Setup needed when the active provider's key is missing.
     * - ANTHROPIC/QWEN: only when that provider is selected AND its own key is blank.
     * - Others: preserve original behaviour — blank iff none of the classic keys is set.
     */
    private fun needsSetup(): Boolean {
        val s = vm.settings
        val noClassic = s.geminiKey.isBlank() && s.deepseekKey.isBlank() && s.openrouterKey.isBlank()
        return when (s.provider) {
            com.suarez.coder.data.Provider.ANTHROPIC -> s.anthropicKey.isBlank()
            com.suarez.coder.data.Provider.QWEN -> s.qwenKey.isBlank()
            com.suarez.coder.data.Provider.NVIDIA_NIM -> s.nvidiaNimKey.isBlank()
            else -> noClassic
        }
    }

    /** Explicit theme decision: "light" -> false, "system" -> null (follow OS), "dark"/"oled" -> true. */
    private fun isDarkTheme(mode: String): Boolean? = when (mode) {
        "light" -> false
        "system" -> null
        else -> true
    }

    private fun isSystemDark() = (resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES

    /** Force white system-bar icons in dark/OLED modes even when the OS is in light mode. */
    private fun applySystemBars(dark: Boolean) {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = if (dark) {
            SystemBarStyle.dark(transparent)
        } else {
            SystemBarStyle.light(transparent, transparent)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
}
