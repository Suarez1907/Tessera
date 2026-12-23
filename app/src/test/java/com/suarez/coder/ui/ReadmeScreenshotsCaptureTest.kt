package com.suarez.coder.ui

import android.app.Application
import android.os.Looper
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.cost.ProviderBalanceClient
import com.suarez.coder.data.AgentRole
import com.suarez.coder.data.Provider
import com.suarez.coder.data.RoleEndpointBinding
import com.suarez.coder.data.Settings
import com.suarez.coder.execution.HotSandboxBackend
import com.suarez.coder.execution.JobTranscript
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Delivery
import com.suarez.coder.llm.NoticeCode
import com.suarez.coder.llm.Usage
import com.suarez.coder.llm.WorkStep
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.mesh.DeterministicTrajectoryRecorder
import com.suarez.coder.wheel.ThinkingEffort
import com.suarez.coder.wheel.WheelGear
import com.suarez.coder.wheel.WheelNode
import com.suarez.coder.wheel.WheelRing
import com.suarez.coder.wheel.WheelTelemetrySnapshot
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.RandomAccessFile

/**
 * README galerisi için temiz, tamamen anonim Tessera Spatial ekran görüntüleri üretir.
 *
 * Çıktılar doğrudan repo kökündeki `docs/screenshots/` klasörüne yazılır (390dp x 844dp telefon oranı).
 * Sıfır gerçek API anahtarı, sıfır kişisel veri: tüm repo/anahtar/değerler açıkça demo placeholder'dır.
 * Üretim koduna dokunulmaz; yalnızca test tarafında demo durumu tohumlanır.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class ReadmeScreenshotsCaptureTest {

    @get:Rule val compose = createComposeRule()

    private val demoRepo = "demo-org/hello-tessera"

    @After fun clearBalanceCache() {
        // Global TTL önbelleği diğer testlere sızmasın.
        ProviderBalanceClient.clearCache()
    }

    private fun repoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        return generateSequence(cwd) { it.parentFile }
            .firstOrNull { File(it, "DESIGN.md").isFile && File(it, "app/build.gradle.kts").isFile }
            ?: cwd
    }

    /**
     * The README images change only when asked (`./gradlew :app:testDebugUnitTest -PupdateReadmeShots`); a normal
     * test run writes to build/ and never dirties the working tree.
     */
    private fun out(name: String): String {
        val dir = if (System.getProperty("tessera.updateReadmeShots") == "true") File(repoRoot(), "docs/screenshots")
        else File(repoRoot(), "app/build/readme-screenshots")
        return File(dir, name).apply { parentFile?.mkdirs() }.absolutePath
    }

    /** `private set` olan Compose delegated state'leri test tarafında demo değerle doldurur. */
    private fun setVmState(vm: ChatViewModel, name: String, value: Any?) {
        val f = ChatViewModel::class.java.getDeclaredField("$name\$delegate")
        f.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val state = f.get(vm) as androidx.compose.runtime.MutableState<Any?>
        state.value = value
    }

    private fun assertPng(path: String) {
        val f = File(path)
        assertTrue("PNG oluşmalı: $path", f.isFile)
        assertTrue("PNG boş olmamalı: $path", f.length() > 0L)
    }

    // ---- Anonim demo tohumlama -------------------------------------------------------------

    private fun seedCostLedger(app: Application) {
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        val entries = ArrayList<LedgerEntry>()
        // Son 7 güne yayılmış, gerçekçi ama anonim maliyet defteri.
        val plan = listOf(
            Triple(0, "architect", "gemini/gemini-4-hydrogen"),
            Triple(0, "editor", "gemini/gemini-3.8-flash"),
            Triple(1, "architect", "gemini/gemini-4-hydrogen"),
            Triple(1, "reviewer", "deepseek/deepseek-chat"),
            Triple(2, "editor", "gemini/gemini-3.8-flash"),
            Triple(2, "router", "gemini/gemini-3.8-flash"),
            Triple(3, "architect", "gemini/gemini-4-hydrogen"),
            Triple(3, "editor", "gemini/gemini-3.8-flash"),
            Triple(4, "reviewer", "deepseek/deepseek-chat"),
            Triple(4, "editor", "gemini/gemini-3.8-flash"),
            Triple(5, "architect", "gemini/gemini-4-hydrogen"),
            Triple(5, "editor", "gemini/gemini-3.8-flash"),
            Triple(6, "editor", "gemini/gemini-3.8-flash"),
            Triple(6, "reviewer", "deepseek/deepseek-chat"),
        )
        plan.forEachIndexed { i, (d, role, model) ->
            val input = if (role == "architect") 21_000L else 9_000L
            val cached = (input * 0.88).toLong()
            val output = if (role == "architect") 1_400L else 700L
            val usd = if (role == "architect") 0.021 else 0.004
            entries += LedgerEntry(
                at = now - d * day - i * 3_600_000L,
                session = "demo-session-$i",
                repo = demoRepo,
                role = role,
                model = model,
                input = input,
                cached = cached,
                output = output,
                usd = usd,
            )
        }
        Ledger(File(app.filesDir, "ledger.jsonl")).append(entries)
    }

    private fun seedTrajectories(app: Application) {
        val now = System.currentTimeMillis()
        val entries = (0 until 9).map { i ->
            DeterministicTrajectoryRecorder.TrajectoryEntry(
                taskId = "demo-task-$i",
                repo = demoRepo,
                modelChain = listOf("gemini-4-hydrogen", "gemini-3.8-flash"),
                riskScore = if (i % 3 == 0) 2 else 1,
                microConsultUsed = i % 4 == 0,
                costBreakerTripped = false,
                firstPassGreen = i != 5,
                costUsd = 0.012 + i * 0.001,
                at = now - i * 3_600_000L,
                turnsToGreen = if (i == 5) 2 else 1,
                taskCategory = "feature",
                goalSummary = "Demo görev $i",
            )
        }
        File(app.filesDir, "trajectories.jsonl").writeText(
            entries.joinToString("") { it.toJson().toString() + "\n" },
        )
    }

    private fun demoWheelTelemetry() = WheelTelemetrySnapshot(
        activeGear = WheelGear.GEAR_3_ARCHITECT,
        activeNode = WheelNode.VERIFIER,
        l2PagedCount = 6,
        l2SavedChars = 52_000,
        l2RecallHits = 9,
        hubEntriesCount = 14,
        hubRecallCount = 7,
        effortLowCount = 4,
        effortMediumCount = 6,
        effortHighCount = 3,
        effortXHighCount = 1,
        lastEffort = ThinkingEffort.HIGH,
        activeRing = WheelRing.OUTER_PARALLEL_WORKERS,
        parallelWorkerCount = 3,
        l1LockedFilesCount = 2,
        failureChordCount = 1,
        activePrefixHash = "a1b2c3d4e5f6",
        prefixCacheReuseRate = 0.91,
        snapshotBroadcastCount = 5,
        snapshotReuseCount = 8,
    )

    private fun demoVm(): ChatViewModel {
        val app = ApplicationProvider.getApplicationContext<Application>()
        seedCostLedger(app)
        seedTrajectories(app)
        // A chat takes its repository when it is opened, so the settings come first.
        Settings(app).run {
            defaultRepo = demoRepo
            contextRepo = demoRepo
        }
        val vm = ChatViewModel(app)
        vm.settings.themeMode = "spatial"
        vm.settings.agslQualityMode = com.suarez.coder.ui.shader.AgslQualityMode.POWER_SAVE_0FPS
        vm.settings.architectMode = true
        vm.settings.smartRouting = true
        vm.settings.architectModel = "gemini/gemini-4-hydrogen"
        vm.settings.editorModel = "gemini/gemini-3.8-flash"
        vm.settings.thinkingLevel = "medium"
        vm.settings.budgetUsd = 25.0
        // Açıkça sahte, yalnızca yerel takibe düşen placeholder anahtarlar (gerçek sır DEĞİL).
        vm.settings.geminiKey = "DEMO_PLACEHOLDER_GEMINI"
        vm.settings.anthropicKey = "DEMO_PLACEHOLDER_ANTHROPIC"
        vm.settings.qwenKey = "DEMO_PLACEHOLDER_QWEN"
        vm.settings.nvidiaNimKey = "DEMO_PLACEHOLDER_NIM"
        setVmState(vm, "wheelTelemetry", demoWheelTelemetry())
        return vm
    }

    /** NPU ekranını EmbeddingGemma 2 · 768-dim · ONNX NNAPI demo durumuna getirir (üretim kodu değişmez). */
    private fun seedNpuReady(vm: ChatViewModel) {
        val mgr = vm.embeddingManager
        val dir = File(mgr.state.value.modelDirPath).apply { mkdirs() }
        // Seyrek (sparse) dosya: diskte gerçek 330 MB yazmadan boyut telemetrisini gerçekçi gösterir.
        RandomAccessFile(File(dir, "model_quantized.onnx"), "rw").use { it.setLength(330L * 1024 * 1024) }
        File(dir, "tokenizer.json").writeText("{\"version\":\"1.0\",\"demo\":true}")
        fun setPrivate(name: String, value: Any?) {
            val f = OnDeviceEmbeddingManager::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(mgr, value)
        }
        setPrivate("activeAccel", OnDeviceEmbeddingManager.Accelerator.NPU)
        setPrivate("lastBenchmarkMs", 14L)
        setPrivate("lastCosineSimilarity", 0.987)
        setPrivate("benchmarkSummary", "EmbeddingGemma 2 · ONNX NNAPI • 768-dim • 14 ms • cos 0.987")
        mgr.refreshState()
        vm.settings.embeddingGemmaModelUrl = OnDeviceEmbeddingManager.ModelPreset.EMBEDDING_GEMMA_2.defaultUrl
    }

    private fun step(
        number: Int,
        tool: String,
        target: String,
        added: Int = 0,
        removed: Int = 0,
    ) = WorkStep(number, tool, target, WorkStep.State.DONE, added, removed).let { ChatMessage.Notice(it.title(), code = NoticeCode.VPS_STEP, step = it) }

    /** A question that is only answered, then a task that ends in a pull request, both in one chat. */
    private fun seedChatMessages(vm: ChatViewModel) {
        val delivery =
            Delivery(
                prUrl = "https://github.com/$demoRepo/pull/12",
                branch = "feat/priority-filter",
                ci = "GREEN",
                files = listOf(Delivery.ChangedFile("src/list.py", 21, 4), Delivery.ChangedFile("tests/test_list.py", 34, 0), Delivery.ChangedFile("README.md", 6, 1)),
                checks = listOf(Delivery.Check("python3 -m pytest -q", passed = true)),
                durationMs = 49_600,
                costUsd = 0.06,
            )
        vm.messages.clear()
        vm.messages.addAll(
            listOf(
                ChatMessage.User("Görevler nereye kaydediliyor?"),
                ChatMessage.Assistant("Ev dizinindeki `~/.tasks.json` dosyasına ([store.py](src/store.py):18). Dosya bozulursa yedeği alınır ve boş listeyle devam edilir."),
                ChatMessage.UsageRecord("us.amazon.ergo-1.0", "vps", Usage(input = 9_100, cached = 6_400, output = 310), actualUsd = 0.009, elapsedMs = 9_400),
                ChatMessage.User("Listeye önceliğe göre süzme ekle"),
                step(1, "read_file", "src/list.py"),
                step(2, "rg_search", "priority"),
                step(3, "edit_file", "src/list.py", added = 21, removed = 4),
                step(4, "edit_file", "tests/test_list.py", added = 34),
                step(5, "run_shell", "python3 -m pytest -q"),
                ChatMessage.Assistant(
                    JobTranscript.closing("`list --priority high` artık yalnız o öncelikteki görevleri gösteriyor. Bilinmeyen bir öncelik, seçenekleri söyleyen bir hata verir.", delivery),
                    model = "us.amazon.ergo-1.0",
                    delivery = delivery,
                ),
                ChatMessage.UsageRecord("us.amazon.ergo-1.0", "vps", Usage(input = 133_700, cached = 113_900, output = 8_700), actualUsd = 0.06, elapsedMs = 49_600),
            ),
        )
    }

    private fun settleCockpit(vm: ChatViewModel) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (vm.providerBalances.isEmpty() &&
            System.currentTimeMillis() < deadline
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10L)
        }
        compose.waitForIdle()
    }

    // ---- 4 ekran ---------------------------------------------------------------------------

    @Test fun chatWheel() {
        val vm = demoVm()
        // The cards of the phone's own loop would push the conversation out of the picture.
        setVmState(vm, "wheelTelemetry", WheelTelemetrySnapshot())
        seedChatMessages(vm)
        compose.setContent { CoderTheme("spatial") { ChatScreen(vm) {} } }
        compose.waitForIdle()
        val list = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
        // Kapalı çekmece (drawer) listesi de ScrollToIndex tanımlar; yalnızca ekrandaki (x >= 0) sohbet listesini seç.
        val all = compose.onAllNodes(list)
        val visibleIdx = all.fetchSemanticsNodes().indexOfFirst { it.positionInRoot.x >= 0f }
        all[visibleIdx.coerceAtLeast(0)].performScrollToIndex(0)
        compose.waitForIdle()
        val path = out("chat_wheel.png")
        compose.onNode(isRoot()).captureRoboImage(path)
        assertPng(path)
    }

    @Test fun npuCore() {
        val vm = demoVm()
        seedNpuReady(vm)
        compose.setContent { CoderTheme("spatial") { OnDeviceNpuScreen(vm = vm, onOpenSettings = {}) } }
        compose.waitForIdle()
        val path = out("npu_core.png")
        compose.onNode(isRoot()).captureRoboImage(path)
        assertPng(path)
    }

    @Test fun cockpit() {
        val vm = demoVm()
        seedNpuReady(vm)
        setVmState(
            vm, "vpsTelemetry",
            HotSandboxBackend.SandboxTelemetry(
                ok = true,
                elapsedMs = 42,
                activeJobs = 2,
                idleSeconds = 180,
                lspActive = listOf("kotlin-lsp", "ts-lsp"),
                webhookEvents = 3,
                features = listOf("persistent_runner", "v2_jobs"),
            ),
        )
        compose.setContent { CoderTheme("spatial") { CockpitScreen(vm = vm, onOpenSettings = {}) } }
        settleCockpit(vm)
        val path = out("cockpit.png")
        compose.onNode(isRoot()).captureRoboImage(path)
        assertPng(path)
    }

    @Test fun settingsRouting() {
        val vm = demoVm()
        vm.settings.setRoleBinding(AgentRole.ARCHITECT, RoleEndpointBinding(Provider.GEMINI, "gemini-4-hydrogen", effortOverride = "high", locked = true))
        vm.settings.setRoleBinding(AgentRole.PLANNER, RoleEndpointBinding(Provider.GEMINI, "gemini-4-neon", effortOverride = "medium", locked = false))
        vm.settings.setRoleBinding(AgentRole.IMPLEMENTER, RoleEndpointBinding(Provider.DEEPSEEK, "deepseek-chat", effortOverride = "low", locked = false))
        vm.settings.setRoleBinding(AgentRole.VERIFIER, RoleEndpointBinding(Provider.ANTHROPIC, "claude-opus-5-5", effortOverride = "high", locked = true))
        vm.settings.setRoleBinding(AgentRole.AGENT, RoleEndpointBinding(Provider.QWEN, "qwen4-max", effortOverride = "auto", locked = false))
        vm.settings.setRoleBinding(AgentRole.EVOLUTION, RoleEndpointBinding(Provider.GEMINI, "gemini-3.8-flash", effortOverride = "low", locked = false))
        vm.refreshSettings()
        compose.setContent { CoderTheme("spatial") { SettingsScreen(vm) {} } }
        compose.waitForIdle()
        compose.onNodeWithTag("settings_page_ROLE_ROUTING").performScrollTo().performClick()
        compose.waitForIdle()
        val path = out("settings_routing.png")
        compose.onNode(isRoot()).captureRoboImage(path)
        assertPng(path)
    }
}
