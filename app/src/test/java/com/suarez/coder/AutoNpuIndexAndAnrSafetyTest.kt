package com.suarez.coder

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.suarez.coder.context.HybridCodeRetriever
import com.suarez.coder.cost.Ledger
import com.suarez.coder.cost.LedgerEntry
import com.suarez.coder.data.SessionStore
import com.suarez.coder.e2e.FakeWorld
import com.suarez.coder.llm.ChatMessage
import com.suarez.coder.llm.Usage
import com.suarez.coder.memory.MemoryRuntime
import com.suarez.coder.memory.OnDeviceEmbeddingManager
import com.suarez.coder.memory.OnnxEmbeddingEngine
import com.suarez.coder.memory.OnnxTokenizer
import com.suarez.coder.tools.GitHub
import com.suarez.coder.ui.ChatViewModel
import com.suarez.coder.ui.SessionSaver
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AutoNpuIndexAndAnrSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun fakeReadyEngine(embedCalls: AtomicInteger): OnnxEmbeddingEngine {
        val factory = object : OnnxEmbeddingEngine.BackendFactory {
            override fun availableHardwareAccelerators(context: android.content.Context?) =
                setOf(OnnxEmbeddingEngine.ActiveAccelerator.CPU)

            override fun openSession(
                modelFile: File,
                accelerator: OnnxEmbeddingEngine.ActiveAccelerator,
                context: android.content.Context?,
            ): OnnxEmbeddingEngine.ModelSession = object : OnnxEmbeddingEngine.ModelSession {
                override val accelerator = accelerator
                override fun embedText(
                    encoded: OnnxTokenizer.EncodedSequence,
                    targetDim: Int,
                    matryoshka: Boolean,
                ): FloatArray {
                    embedCalls.incrementAndGet()
                    return OnnxEmbeddingEngine.normalizeL2(FloatArray(targetDim) { 1f }, targetDim)
                }

                override fun close() {}
            }
        }
        return OnnxEmbeddingEngine(backendFactory = factory)
    }

    private fun installReadyEmbeddingManager(app: Application, modelsDir: File, embedCalls: AtomicInteger): OnDeviceEmbeddingManager {
        modelsDir.mkdirs()
        File(modelsDir, "all-MiniLM-L6-v2-int8.onnx").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(modelsDir, "vocab.txt").writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\nfun\nclass\napp\n")
        val mgr = OnDeviceEmbeddingManager(
            modelsDir = modelsDir,
            runtime = fakeReadyEngine(embedCalls),
            availableMemoryMbProvider = { 4_096L },
            context = app,
        )
        MemoryRuntime.installEmbeddingManager(mgr)
        return mgr
    }

    @Test
    fun chatViewModel_selectingEmptyRepoWithReadyOnnxModel_autoIndexesFirst40CoreFiles() = runBlocking {
        val savedApi = GitHub.API
        val app = ApplicationProvider.getApplicationContext<Application>()
        val modelsDir = tmp.newFolder("npu-models-ready")
        val indexFile = HybridCodeRetriever.defaultFile(app.filesDir)
        indexFile.delete()
        val embedCalls = AtomicInteger(0)

        val repoFiles = LinkedHashMap<String, String>()
        for (i in 1..43) {
            repoFiles["app/src/main/java/com/example/CoreFile$i.kt"] =
                "package com.example\nclass CoreFile$i { fun run$i() = $i }\n"
        }
        for (i in 1..5) {
            repoFiles["app/src/test/java/com/example/CoreFile${i}Test.kt"] =
                "package com.example\nclass CoreFile${i}Test { fun test$i() {} }\n"
        }

        val world = FakeWorld(repo = "Suarez1907/auto-npu-demo", files = repoFiles).start()
        try {
            GitHub.API = world.url()
            GitHub.ReadCache.clear()
            installReadyEmbeddingManager(app, modelsDir, embedCalls)

            val vm = ChatViewModel(app).apply {
                settings.githubToken = "gh-test-tok"
                settings.executionBackend = "github"
            }

            assertEquals(0, MemoryRuntime.codeRetriever(app).stats(world.repo).totalIndexedFiles)

            vm.saveContext(world.repo, "main", emptyList())
            val job = vm.autoNpuIndexJobForTest()
            assertNotNull("Expected background auto-NPU indexing job to launch", job)
            job!!.join()

            val stats = MemoryRuntime.codeRetriever(app).stats(world.repo)
            assertEquals(ChatViewModel.AUTO_NPU_MAX_FILES, stats.totalIndexedFiles)
            assertTrue("Expected ONNX embedder calls during indexing", embedCalls.get() >= 40)

            // Production files prioritized over test files (none of the 5 test files should be among the top 40)
            val codeReads = world.contentReads.filterNot { it == ".gitignore" }
            assertFalse(codeReads.any { it.contains("/test/") })
            assertEquals(40, codeReads.size)

            // Re-selecting an already indexed repo must not re-index
            val callsBeforeReselect = embedCalls.get()
            vm.saveContext(world.repo, "main", emptyList())
            vm.autoNpuIndexJobForTest()?.join()
            assertEquals(callsBeforeReselect, embedCalls.get())
            Shadows.shadowOf(Looper.getMainLooper()).idle()
        } finally {
            GitHub.API = savedApi
            GitHub.ReadCache.clear()
            indexFile.delete()
            val cleanDir = OnDeviceEmbeddingManager.defaultDir(app.filesDir)
            MemoryRuntime.installEmbeddingManager(
                OnDeviceEmbeddingManager(
                    modelsDir = cleanDir,
                    runtime = MemoryRuntime.createDriver(app),
                    context = app,
                ),
            )
            world.shutdown()
        }
    }

    @Test
    fun chatViewModel_autoNpuIndex_skipsWhenModelNotReady_andSupportsCancellation() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val emptyModelsDir = tmp.newFolder("npu-models-empty")
        val readyModelsDir = tmp.newFolder("npu-models-cancel")
        val indexFile = HybridCodeRetriever.defaultFile(app.filesDir)
        indexFile.delete()

        try {
            // 1. Model NOT_DOWNLOADED -> trigger returns null immediately
            MemoryRuntime.installEmbeddingManager(
                OnDeviceEmbeddingManager(
                    modelsDir = emptyModelsDir,
                    runtime = OnnxEmbeddingEngine(),
                    context = app,
                ),
            )
            val vm = ChatViewModel(app)
            assertNull(vm.triggerAutoNpuIndexIfNeeded("Suarez1907/not-ready", "main"))

            // 2. Ready model + slow loader -> cancelAutoNpuIndex cancels cleanly without indexing
            val embedCalls = AtomicInteger(0)
            installReadyEmbeddingManager(app, readyModelsDir, embedCalls)
            val vmCancel = ChatViewModel(app)
            val loaderStarted = CompletableDeferred<Unit>()
            vmCancel.autoNpuFileLoaderOverride = { _, _, _ ->
                loaderStarted.complete(Unit)
                delay(5_000L)
                listOf(HybridCodeRetriever.CodeFile("src/Slow.kt", "fun slow() = 1"))
            }

            val job = vmCancel.triggerAutoNpuIndexIfNeeded("Suarez1907/cancel-repo", "main")
            assertNotNull(job)
            loaderStarted.await()
            vmCancel.cancelAutoNpuIndex()
            job!!.join()
            assertTrue(job.isCancelled)
            assertEquals(0, MemoryRuntime.codeRetriever(app).stats("Suarez1907/cancel-repo").totalIndexedFiles)
        } finally {
            indexFile.delete()
            MemoryRuntime.installEmbeddingManager(
                OnDeviceEmbeddingManager(
                    modelsDir = OnDeviceEmbeddingManager.defaultDir(app.filesDir),
                    runtime = MemoryRuntime.createDriver(app),
                    context = app,
                ),
            )
        }
    }

    @Test
    fun onnxEmbeddingEngine_and_sessionSaver_avoidRunBlockingAnrRisk() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val modelsDir = tmp.newFolder("anr-onnx")
        val modelFile = File(modelsDir, "all-MiniLM-L6-v2-int8.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        File(modelsDir, "vocab.txt").writeText("[PAD]\n[UNK]\n[CLS]\n[SEP]\nping\n")
        val embedCalls = AtomicInteger(0)
        val engine = fakeReadyEngine(embedCalls)

        try {
            // On Robolectric main thread, synchronous runTextEmbedding returns null safely without ANR or crash
            val syncOnMain = engine.runTextEmbedding(modelFile, OnDeviceEmbeddingManager.Accelerator.CPU, "ping", 256)
            assertNull(syncOnMain)

            // Suspend runTextEmbeddingAsync executes off main thread cleanly
            val asyncVec = engine.runTextEmbeddingAsync(modelFile, OnDeviceEmbeddingManager.Accelerator.CPU, "ping", 256)
            assertNotNull(asyncVec)
            assertEquals(256, asyncVec!!.size)
            engine.close() // non-blocking close
        } finally {
            engine.closeAsync()
        }

        // SessionSaver flushOnTeardown / flushBlocking and writePending execute disk I/O off main thread without runBlocking
        val chatsDir = tmp.newFolder("anr-chats")
        val store = SessionStore(chatsDir)
        val ledgerFile = File(tmp.root, "anr_ledger.jsonl")
        val ledger = Ledger(ledgerFile)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val costComputedOffMain = java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            val saver = SessionSaver(
                scope = scope,
                store = store,
                ledger = ledger,
                ledgerFile = ledgerFile,
                loggedKeys = HashSet(),
                entryFor = { id, repo, r -> LedgerEntry(r.at, id, repo, r.role, r.model, r.usage.input, r.usage.cached, r.usage.output, 0.01) },
                sessionCost = {
                    if (Looper.getMainLooper().thread === Thread.currentThread()) {
                        costComputedOffMain.set(false)
                    }
                    0.01
                },
                repoNow = { "Suarez1907/coder" },
                onSessions = {},
                debounceMs = 60_000L,
            )
            saver.save("s-anr", listOf(ChatMessage.User("teardown test"), ChatMessage.UsageRecord("m", "agent", Usage(5, 2), at = 42L)))
            val flushJob = saver.flushOnTeardown()
            flushJob.join()
            assertEquals(2, store.load("s-anr").size)
            assertEquals(1, ledger.readAll().size)

            // Calling writePending() directly from Robolectric main thread must still offload disk I/O to Dispatchers.IO
            saver.save("s-main-write", listOf(ChatMessage.User("main caller"), ChatMessage.UsageRecord("m", "agent", Usage(3, 1), at = 43L)))
            saver.writePending(refreshList = false)
            assertTrue("SessionSaver.writePending must perform cost/disk work off the main thread", costComputedOffMain.get())
            assertEquals(2, store.load("s-main-write").size)
        } finally {
            scope.cancel()
        }

        // Source-level guarantee: neither OnnxEmbeddingEngine.kt nor SessionSaver.kt uses runBlocking
        val root = File(System.getProperty("user.dir") ?: ".").let {
            if (it.name == "app") it else File(it, "app")
        }
        val onnxSrc = File(root, "src/main/java/com/suarez/coder/memory/OnnxEmbeddingEngine.kt").readText()
        val saverSrc = File(root, "src/main/java/com/suarez/coder/ui/SessionSaver.kt").readText()
        assertFalse("OnnxEmbeddingEngine.kt must not use runBlocking", onnxSrc.contains("runBlocking"))
        assertFalse("SessionSaver.kt must not use runBlocking", saverSrc.contains("runBlocking"))
    }
}
