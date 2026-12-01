package com.suarez.coder

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import com.suarez.coder.apk.ApkInstaller
import com.suarez.coder.apk.ApkLinks
import com.suarez.coder.ci.CiWatchService
import com.suarez.coder.ui.BotsScreen
import com.suarez.coder.ui.ChatScreen
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.CockpitScreen
import com.suarez.coder.ui.CoderTheme
import com.suarez.coder.ui.CostDashboard
import com.suarez.coder.ui.HistoryDrawer
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.SettingsScreen
import com.suarez.coder.ui.coder
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.motion.pressScale
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.theme.SapphirePalette
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBars(isDarkTheme(vm.settings.themeMode) ?: isSystemDark())
        handleInstallIntent(intent)
        setContent {
            @Suppress("UNUSED_VARIABLE") val v = vm.settingsVersion
            val dark = isDarkTheme(vm.settings.themeMode) ?: isSystemInDarkTheme()
            LaunchedEffect(dark) { applySystemBars(dark) }
            CoderTheme(vm.settings.themeMode) {
                var showSettings by rememberSaveable { mutableStateOf(needsSetup()) }
                var selectedTab by rememberSaveable { mutableIntStateOf(0) }
                var showDashboard by remember { mutableStateOf(false) }

                if (showSettings) {
                    BackHandler { showSettings = false; vm.refreshSettings() }
                    SettingsScreen(vm) { showSettings = false; vm.refreshSettings() }
                } else {
                    val isDarkThemeNow = LocalIsDark.current
                    val drawer = rememberDrawerState(DrawerValue.Closed)
                    val scope = rememberCoroutineScope()
                    val density = LocalDensity.current
                    val isImeVisible = WindowInsets.ime.getBottom(density) > 0
                    val isDrawerOpen = drawer.currentValue == DrawerValue.Open || drawer.targetValue == DrawerValue.Open
                    val showDock = !isImeVisible && !isDrawerOpen

                    // ModalNavigationDrawer wraps the entire Scaffold + floating dock so the dock never leaks underneath.
                    ModalNavigationDrawer(
                        drawerState = drawer,
                        gesturesEnabled = drawer.isOpen || drawer.isAnimationRunning,
                        drawerContent = {
                            HistoryDrawer(
                                vm = vm,
                                onOpen = { id ->
                                    vm.openSession(id)
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                                onNewChat = {
                                    vm.newChat()
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                                onDashboard = {
                                    showDashboard = true
                                    scope.launch { drawer.close() }
                                },
                            )
                        },
                    ) {
                        Scaffold(
                            containerColor = if (isDarkThemeNow) SapphirePalette.Obsidian else MaterialTheme.colorScheme.background,
                            contentColor = MaterialTheme.colorScheme.onBackground,
                            contentWindowInsets = WindowInsets(0, 0, 0, 0),
                        ) { innerPadding ->
                            Box(Modifier.fillMaxSize()) {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .padding(bottom = innerPadding.calculateBottomPadding())
                                        .consumeWindowInsets(WindowInsets.navigationBars),
                                ) {
                                    AnimatedContent(
                                        targetState = selectedTab,
                                        transitionSpec = { TesseraMotion.tabTransitionSpec },
                                        label = "tesseraRootTab",
                                    ) { tab ->
                                        when (tab) {
                                            0 -> ChatScreen(
                                                vm = vm,
                                                onOpenDrawer = { scope.launch { drawer.open() } },
                                                dockVisible = showDock,
                                                onOpenSettings = { showSettings = true },
                                            )
                                            1 -> BotsScreen(
                                                vm = vm,
                                                onOpenChatSession = { chatId ->
                                                    vm.openSession(chatId)
                                                    selectedTab = 0
                                                },
                                                onOpenSettings = { showSettings = true },
                                            )
                                            else -> CockpitScreen(
                                                vm = vm,
                                                onOpenSettings = { showSettings = true },
                                            )
                                        }
                                    }
                                }

                                AnimatedVisibility(
                                    visible = showDock,
                                    enter = fadeIn(tween(200)) + slideInVertically { it / 2 } + scaleIn(initialScale = 0.94f),
                                    exit = fadeOut(tween(150)) + slideOutVertically { it / 2 } + scaleOut(targetScale = 0.94f),
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .navigationBarsPadding()
                                        .padding(bottom = 10.dp),
                                ) {
                                    TesseraFloatingDock(
                                        selectedTab = selectedTab,
                                        isDark = isDarkThemeNow,
                                        onSelect = { selectedTab = it },
                                    )
                                }
                            }
                        }
                    }

                    if (showDashboard) {
                        CostDashboard(vm, onDismiss = { showDashboard = false })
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
                Toast.makeText(this@MainActivity, "Tessera'ya uygulama yükleme izni verin, sonra tekrar dokunun", Toast.LENGTH_LONG).show()
            }
        }
    }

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

    private fun isDarkTheme(mode: String): Boolean? = when (mode) {
        "light" -> false
        "system" -> null
        else -> true
    }

    private fun isSystemDark() = (resources.configuration.uiMode and
        android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES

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

@Composable
private fun TesseraFloatingDock(
    selectedTab: Int,
    isDark: Boolean,
    onSelect: (Int) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val tabs = listOf(
        Triple(0, "Sohbet", Icons.Outlined.ChatBubbleOutline),
        Triple(1, "Botlar", Icons.Outlined.SmartToy),
        Triple(2, "Kokpit", Icons.Outlined.Hub),
    )
    Surface(
        shape = CircleShape,
        color = if (isDark) SapphirePalette.Panel.copy(alpha = 0.88f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        border = BorderStroke(0.5.dp, if (isDark) SapphirePalette.SpecularRim else coder.border),
        shadowElevation = 12.dp,
        modifier = Modifier
            .width(236.dp)
            .clip(CircleShape)
            .let { if (isDark) it.liquidGlass(blurRadius = 24.dp, refractionPx = 1.1f) else it },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 5.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabs.forEach { (idx, label, icon) ->
                val selected = selectedTab == idx
                val tint = if (selected) {
                    if (isDark) SapphirePalette.TextPrimary else MaterialTheme.colorScheme.primary
                } else {
                    coder.muted
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .clip(CircleShape)
                        .pressScale(targetScale = 0.94f, hapticOnPress = false)
                        .let { m ->
                            if (selected) {
                                m.clickable {
                                    // Keep active pill responsive
                                }
                            } else {
                                m.clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onSelect(idx)
                                }
                            }
                        },
                ) {
                    Surface(
                        shape = CircleShape,
                        color = if (selected) {
                            if (isDark) SapphirePalette.Interactive else MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                        } else {
                            Color.Transparent
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            Modifier.padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Icon(
                                icon,
                                contentDescription = label,
                                tint = if (selected) SapphirePalette.SapphireAccent else tint,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                ),
                                color = tint,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}
