package com.suarez.coder

import com.suarez.coder.ui.fetchApk
import com.suarez.coder.ui.newChat
import com.suarez.coder.ui.openBotChat
import com.suarez.coder.ui.openSession
import com.suarez.coder.ui.reconnectAllPendingVpsJobs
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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.rememberDrawerState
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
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
import com.suarez.coder.ui.KonseyScreen
import com.suarez.coder.ui.LocalIsDark
import com.suarez.coder.ui.OnDeviceNpuScreen
import com.suarez.coder.ui.SettingsScreen
import com.suarez.coder.ui.components.TesseraFrostedFloatingDock
import com.suarez.coder.ui.components.VIDEO_TAB
import com.suarez.coder.ui.film.VideoScreen
import com.suarez.coder.ui.motion.TesseraMotion
import com.suarez.coder.ui.shader.LiquidGlassRefraction.liquidGlass
import com.suarez.coder.ui.theme.SapphirePalette
import com.suarez.coder.ui.theme.TesseraSpatialPalette
import com.suarez.coder.ui.theme.TesseraSpatialShapes
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBars(isDarkTheme(vm.settings.themeMode) ?: isSystemDark())
// A recreated activity (rotation) gets the original intent back: never download twice.
        if (savedInstanceState == null) handleInstallIntent(intent)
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
                    SettingsScreen(
                        vm = vm,
                        onWriteInChat = {
                            vm.returnedDraft = it
                            selectedTab = 0
                            showSettings = false
                            vm.refreshSettings()
                        },
                    ) { showSettings = false; vm.refreshSettings() }
                } else {
                    val isDarkThemeNow = LocalIsDark.current
                    val drawer = rememberDrawerState(DrawerValue.Closed)
                    val scope = rememberCoroutineScope()
                    val density = LocalDensity.current
                    val isImeVisible = WindowInsets.ime.getBottom(density) > 0
                    val isDrawerOpen = drawer.currentValue == DrawerValue.Open || drawer.targetValue == DrawerValue.Open
                    val isInFilm = selectedTab == VIDEO_TAB && vm.films.open != null
                    val showDock = !isImeVisible && !isDrawerOpen && !isInFilm

                    BackHandler(enabled = selectedTab == 0 && vm.konseyOpen) { vm.closeKonsey() }
                    BackHandler(enabled = selectedTab != 0 && !isInFilm) { selectedTab = 0 }

                    // ModalNavigationDrawer wraps the entire Scaffold + floating dock so the dock never leaks underneath.
                    ModalNavigationDrawer(
                        drawerState = drawer,
                        gesturesEnabled = drawer.isOpen || drawer.isAnimationRunning,
                        drawerContent = {
                            HistoryDrawer(
                                vm = vm,
                                onOpen = { id ->
                                    vm.closeKonsey()
                                    vm.openSession(id)
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                                onNewChat = {
                                    vm.closeKonsey()
                                    vm.newChat()
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                                onDashboard = {
                                    showDashboard = true
                                    scope.launch { drawer.close() }
                                },
                                onOpenBot = { profile, mission ->
                                    vm.closeKonsey()
                                    vm.openBotChat(profile, mission)
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                                onOpenKonsey = {
                                    vm.openKonsey()
                                    selectedTab = 0
                                    scope.launch { drawer.close() }
                                },
                            )
                        },
                    ) {
                        Scaffold(
                            containerColor = if (isDarkThemeNow) SapphirePalette.Obsidian else TesseraSpatialPalette.CanvasGrouped,
                            contentColor = androidx.compose.material3.MaterialTheme.colorScheme.onBackground,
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
                                        // 0=Sohbet, 1=Botlar, 2=Kokpit, 3=NPU, 4=Ayarlar, VIDEO_TAB=Video
                                        when (tab) {
                                            0 -> if (vm.konseyOpen) {
                                                KonseyScreen(
                                                    vm = vm,
                                                    onBack = { scope.launch { drawer.open() } },
                                                    onOpenKodcuMission = { mission ->
                                                        vm.closeKonsey()
                                                        vm.openSession(mission.linkedChatId, botTitle = "@kodcu")
                                                    },
                                                    dockVisible = showDock,
                                                )
                                            } else {
                                                ChatScreen(
                                                    vm = vm,
                                                    onOpenDrawer = { scope.launch { drawer.open() } },
                                                    dockVisible = showDock,
                                                    onOpenSettings = { selectedTab = 4 },
                                                    onOpenBotSettings = { selectedTab = 1 },
                                                )
                                            }
                                            1 -> BotsScreen(
                                                vm = vm,
                                                onOpenChatSession = { chatId ->
                                                    vm.closeKonsey()
                                                    vm.openSession(chatId)
                                                    selectedTab = 0
                                                },
                                                onOpenSettings = { selectedTab = 4 },
                                            )
                                            2 -> CockpitScreen(
                                                vm = vm,
                                                onOpenSettings = { selectedTab = 4 },
                                            )
                                            VIDEO_TAB -> VideoScreen(vm.films, dockVisible = showDock)
                                            3 -> OnDeviceNpuScreen(
                                                vm = vm,
                                                onOpenSettings = { selectedTab = 4 },
                                            )
                                            else -> SettingsScreen(
                                                vm = vm,
                                                embeddedInDock = true,
                                                onWriteInChat = {
                                                    vm.returnedDraft = it
                                                    selectedTab = 0
                                                    vm.refreshSettings()
                                                },
                                            ) {
                                                selectedTab = 0
                                                vm.refreshSettings()
                                            }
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
                                    TesseraFrostedFloatingDock(
                                        selectedTab = selectedTab,
                                        isDark = isDarkThemeNow,
                                        onSelect = { selectedTab = it },
                                        horizontalMargin = 0.dp,
                                        modifier = Modifier
                                            .padding(horizontal = 16.dp)
                                            .clip(TesseraSpatialShapes.DockShape)
                                            .liquidGlass(blurRadius = 22.dp, enabled = isDarkThemeNow),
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

    /** Back in the foreground: reattach to VPS jobs whose stream died while the app was in the background. */
    override fun onStart() {
        super.onStart()
        vm.onScreen = true
        vm.reconnectAllPendingVpsJobs()
    }

    /** Uygulama arka plana geçince bekleyen sohbet kayıtları hemen yazılır (süreç öldürülse de kaybolmaz). */
    override fun onStop() {
        super.onStop()
        vm.onScreen = false
        vm.flushPendingSaves()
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
        // The activity is exported (launcher), so any app could send this extra. Only GitHub release/artifact files of
        // a repository configured in Tessera are accepted, never an arbitrary https URL, and the user confirms first.
        val known = listOf(vm.settings.defaultRepo, vm.settings.contextRepo).map { it.trim().lowercase() }.filter { it.isNotBlank() }
        if (target is com.suarez.coder.apk.ApkTarget.Direct || "${target.owner}/${target.repo}".lowercase() !in known) {
            Toast.makeText(this, "Bilinmeyen kaynaktan APK kurma isteği yok sayıldı", Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("APK indirilip kurulsun mu?")
            .setMessage("${target.owner}/${target.repo}\n$url")
            .setPositiveButton("İndir") { _, _ -> downloadAndInstall(url, target) }
            .setNegativeButton("Vazgeç", null)
            .show()
    }

    private fun downloadAndInstall(url: String, target: com.suarez.coder.apk.ApkTarget) {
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
            com.suarez.coder.data.Provider.AMD_TOKENLAB -> s.amdTokenLabKey.isBlank()
            com.suarez.coder.data.Provider.AWS_BEDROCK -> s.awsBedrockKey.isBlank()
            com.suarez.coder.data.Provider.AZURE_AI -> s.azureAiKey.isBlank()
            else -> noClassic
        }
    }

    private fun isDarkTheme(mode: String): Boolean? = when (mode) {
        "spatial", "light" -> false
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
