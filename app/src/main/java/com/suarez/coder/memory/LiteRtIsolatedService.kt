package com.suarez.coder.memory

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * İzole `:litert` sürecinde (`android:process=":litert"`) çalışan bağlı IPC servisi.
 *
 * MediaTek NPU / LiteRT-LM C++ JNI katmanı `SIGABRT` veya `SIGSEGV` ile çökse bile
 * yalnızca bu izole çocuk süreç sonlanır; ana **Tessera** süreci ayakta kalır ve
 * `onServiceDisconnected` / `DeathRecipient` üzerinden VPS EmbeddingGemma 2 / BM25 yedeğine düşer.
 */
class LiteRtIsolatedService : Service() {

    @OptIn(ExperimentalCoroutinesApi::class)
    private val serviceDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val serviceScope = CoroutineScope(SupervisorJob() + serviceDispatcher)

    @Volatile
    private var engine: LiteRtEmbeddingEngine? = null

    private val incomingHandler by lazy {
        object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val replyTo = msg.replyTo
                val data = Bundle(msg.data)
                val what = msg.what
                serviceScope.launch {
                    val replyBundle = handleRequest(what, data)
                    if (replyTo != null) {
                        val replyMsg = Message.obtain(null, what).apply {
                            this.data = replyBundle
                        }
                        runCatching { replyTo.send(replyMsg) }
                    }
                }
            }
        }
    }

    private val serviceMessenger by lazy { Messenger(incomingHandler) }

    override fun onBind(intent: Intent?): IBinder = serviceMessenger.binder

    override fun onDestroy() {
        super.onDestroy()
        val eng = engine
        engine = null
        serviceScope.launch {
            runCatching { eng?.closeAsync() }
            serviceScope.cancel()
        }
    }

    private suspend fun handleRequest(what: Int, req: Bundle): Bundle {
        val requestId = req.getInt(KEY_REQUEST_ID, 0)
        val stateDirPath = req.getString(KEY_STATE_DIR).orEmpty()
        val stateDir = if (stateDirPath.isNotBlank()) File(stateDirPath) else OnDeviceEmbeddingManager.defaultDir(filesDir)
        val versionCode = req.getLong(KEY_APP_VERSION, LiteRtCrashGuard.resolveAppVersionCode(applicationContext))
        val guard = LiteRtCrashGuard(stateDir, versionCode)

        val eng = engine ?: LiteRtEmbeddingEngine(
            context = applicationContext,
            inferenceDispatcher = serviceDispatcher,
        ).also { engine = it }

        val out = Bundle().apply {
            putInt(KEY_REQUEST_ID, requestId)
        }

        return when (what) {
            MSG_BENCHMARK -> {
                val textPath = req.getString(KEY_TEXT_PATH)?.takeIf { it.isNotBlank() }
                val visionPath = req.getString(KEY_VISION_PATH)?.takeIf { it.isNotBlank() }
                val textFile = textPath?.let(::File)
                val visionFile = visionPath?.let(::File)
                val sampleBytes = req.getByteArray(KEY_IMAGE_BYTES)
                val probeFile = textFile ?: visionFile
                if (probeFile != null) {
                    guard.beginProbe(probeFile, "benchmark")
                }
                val result = try {
                    eng.benchmark(textFile, visionFile, sampleBytes)
                } finally {
                    guard.finishProbeSuccess()
                }
                out.apply {
                    putString(KEY_ACCELERATOR, result.activeAccelerator.name)
                    putLong(KEY_TEXT_LATENCY_MS, result.textLatencyMs ?: -1L)
                    putLong(KEY_VISION_LATENCY_MS, result.visionLatencyMs ?: -1L)
                    putLong(KEY_TOTAL_LATENCY_MS, result.totalLatencyMs)
                    putLong(KEY_TEXT_BYTES, result.textModelBytes)
                    putLong(KEY_VISION_BYTES, result.visionModelBytes)
                    putInt(KEY_TARGET_DIM, result.vectorDim)
                    putStringArrayList(
                        KEY_HW_CAPS,
                        ArrayList(result.hardwareCapabilities.map { it.name }),
                    )
                    putString(KEY_NOTE, result.note)
                    putString(KEY_ERROR_DIAGNOSTICS, result.errorDiagnostics)
                }
            }
            MSG_EMBED_TEXT -> {
                val modelPath = req.getString(KEY_MODEL_PATH).orEmpty()
                val text = req.getString(KEY_TEXT).orEmpty()
                val targetDim = req.getInt(KEY_TARGET_DIM, LiteRtEmbeddingEngine.MATRYOSHKA_DIMS)
                val modelFile = File(modelPath)
                guard.beginProbe(modelFile, "embed_text")
                val res = try {
                    eng.embedText(modelFile, text, targetDim)
                } finally {
                    guard.finishProbeSuccess()
                }
                out.apply {
                    if (res != null) {
                        putFloatArray(KEY_VECTOR, res.first)
                        putString(KEY_ACCELERATOR, res.second.name)
                    }
                    putString(KEY_ERROR_DIAGNOSTICS, eng.lastError.orEmpty())
                }
            }
            MSG_EMBED_IMAGE -> {
                val modelPath = req.getString(KEY_MODEL_PATH).orEmpty()
                val imageBytes = req.getByteArray(KEY_IMAGE_BYTES) ?: ByteArray(0)
                val targetDim = req.getInt(KEY_TARGET_DIM, LiteRtEmbeddingEngine.MATRYOSHKA_DIMS)
                val modelFile = File(modelPath)
                guard.beginProbe(modelFile, "embed_image")
                val res = try {
                    eng.embedImage(modelFile, imageBytes, targetDim)
                } finally {
                    guard.finishProbeSuccess()
                }
                out.apply {
                    if (res != null) {
                        putFloatArray(KEY_VECTOR, res.first)
                        putString(KEY_ACCELERATOR, res.second.name)
                    }
                    putString(KEY_ERROR_DIAGNOSTICS, eng.lastError.orEmpty())
                }
            }
            MSG_RESET -> {
                eng.resetSessions()
                guard.resetBlock()
                out
            }
            else -> out
        }
    }

    companion object {
        const val MSG_BENCHMARK = 1
        const val MSG_EMBED_TEXT = 2
        const val MSG_EMBED_IMAGE = 3
        const val MSG_RESET = 4

        const val KEY_REQUEST_ID = "request_id"
        const val KEY_STATE_DIR = "state_dir"
        const val KEY_APP_VERSION = "app_version"
        const val KEY_MODEL_PATH = "model_path"
        const val KEY_TEXT_PATH = "text_path"
        const val KEY_VISION_PATH = "vision_path"
        const val KEY_TEXT = "text"
        const val KEY_IMAGE_BYTES = "image_bytes"
        const val KEY_TARGET_DIM = "target_dim"
        const val KEY_VECTOR = "vector"
        const val KEY_ACCELERATOR = "accelerator"
        const val KEY_TEXT_LATENCY_MS = "text_latency_ms"
        const val KEY_VISION_LATENCY_MS = "vision_latency_ms"
        const val KEY_TOTAL_LATENCY_MS = "total_latency_ms"
        const val KEY_TEXT_BYTES = "text_bytes"
        const val KEY_VISION_BYTES = "vision_bytes"
        const val KEY_HW_CAPS = "hw_caps"
        const val KEY_NOTE = "note"
        const val KEY_ERROR_DIAGNOSTICS = "error_diagnostics"
    }
}

/**
 * Ana **Tessera** sürecinden izole `:litert` servisine bağlanan çökme-izole istemci.
 *
 * - `:litert` süreci native `SIGABRT` ile çökerse `onServiceDisconnected` / `binderDied` yakalanır,
 *   [LiteRtCrashGuard] flag'i kalıcı hale getirilir ve ana süreç çökmeden VPS / BM25 yedeğine düşer.
 * - Önceki deneme native çöktüyse aynı model + APK sürümü için `:litert` bir daha otomatik açılmaz.
 */
class LiteRtIsolatedClient(
    private val context: Context,
    private val stateDir: File,
    private val crashGuard: LiteRtCrashGuard = LiteRtCrashGuard(
        stateDir = stateDir,
        appVersionCode = LiteRtCrashGuard.resolveAppVersionCode(context),
    ),
    private val ipcTransport: IpcTransport = AndroidServiceIpcTransport(context.applicationContext),
) : LiteRtEmbeddingEngine.EmbeddingEngineDriver {

    class IsolatedProcessDiedException(message: String) : RuntimeException(message)

    interface IpcTransport : AutoCloseable {
        suspend fun sendRequest(what: Int, payload: Bundle, timeoutMs: Long = DEFAULT_IPC_TIMEOUT_MS): Bundle
    }

    private val closed = AtomicBoolean(false)
    private val requestIdGen = AtomicInteger(1)
    private val appVersionCode = LiteRtCrashGuard.resolveAppVersionCode(context)

    @Volatile
    override var lastError: String? = crashGuard.activeCrashReason()
        private set

    fun activeCrashBlockReason(): String? = crashGuard.activeCrashReason()

    fun blockedReasonFor(modelFile: File?): String? {
        if (modelFile == null) return crashGuard.activeCrashReason()
        return crashGuard.blockedReasonFor(modelFile)
    }

    fun resetCrashGuard() {
        crashGuard.resetBlock()
        lastError = null
    }

    override fun isEngineAvailable(): Boolean {
        if (closed.get()) return false
        return runCatching {
            Class.forName(
                "com.google.ai.edge.litertlm.EmbeddingEngine",
                false,
                LiteRtIsolatedClient::class.java.classLoader,
            )
            true
        }.getOrDefault(false)
    }

    override fun runTextEmbedding(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        text: String,
        targetDim: Int,
    ): FloatArray? {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) return null
        return runBlocking(Dispatchers.IO) {
            embedText(modelFile, text, targetDim)?.first
        }
    }

    override fun runImageEmbedding(
        modelFile: File,
        accelerator: OnDeviceEmbeddingManager.Accelerator,
        imageBytes: ByteArray,
        targetDim: Int,
    ): FloatArray? {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L || imageBytes.isEmpty()) return null
        return runBlocking(Dispatchers.IO) {
            embedImage(modelFile, imageBytes, targetDim)?.first
        }
    }

    override suspend fun embedText(
        modelFile: File,
        text: String,
        targetDim: Int,
    ): Pair<FloatArray, LiteRtEmbeddingEngine.ActiveAccelerator>? = withContext(Dispatchers.IO) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L) return@withContext null
        crashGuard.blockedReasonFor(modelFile)?.let { blocked ->
            lastError = blocked
            return@withContext null
        }
        val req = baseBundle().apply {
            putString(LiteRtIsolatedService.KEY_MODEL_PATH, modelFile.absolutePath)
            putString(LiteRtIsolatedService.KEY_TEXT, text)
            putInt(LiteRtIsolatedService.KEY_TARGET_DIM, targetDim)
        }
        try {
            val resp = ipcTransport.sendRequest(LiteRtIsolatedService.MSG_EMBED_TEXT, req)
            crashGuard.finishProbeSuccess()
            val diag = resp.getString(LiteRtIsolatedService.KEY_ERROR_DIAGNOSTICS).orEmpty()
            lastError = diag.ifBlank { null }
            val vec = resp.getFloatArray(LiteRtIsolatedService.KEY_VECTOR) ?: return@withContext null
            val accelName = resp.getString(LiteRtIsolatedService.KEY_ACCELERATOR).orEmpty()
            val accel = runCatching { LiteRtEmbeddingEngine.ActiveAccelerator.valueOf(accelName) }
                .getOrDefault(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25)
            if (vec.isEmpty() || accel == LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25) {
                return@withContext null
            }
            vec to accel
        } catch (died: IsolatedProcessDiedException) {
            crashGuard.recordNativeCrash(modelFile, LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
            lastError = LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE
            null
        } catch (t: Throwable) {
            // Eğer :litert süreç çöktüyse flag diskte kalmış olabilir; recover kontrolü yap
            val recovered = crashGuard.recoverStaleProbeIfNeeded()
            lastError = recovered?.reason ?: LiteRtEmbeddingEngine.formatThrowable(t)
            null
        }
    }

    override suspend fun embedImage(
        modelFile: File,
        imageBytes: ByteArray,
        targetDim: Int,
    ): Pair<FloatArray, LiteRtEmbeddingEngine.ActiveAccelerator>? = withContext(Dispatchers.IO) {
        if (closed.get() || !modelFile.isFile || modelFile.length() <= 0L || imageBytes.isEmpty()) {
            return@withContext null
        }
        crashGuard.blockedReasonFor(modelFile)?.let { blocked ->
            lastError = blocked
            return@withContext null
        }
        val req = baseBundle().apply {
            putString(LiteRtIsolatedService.KEY_MODEL_PATH, modelFile.absolutePath)
            putByteArray(LiteRtIsolatedService.KEY_IMAGE_BYTES, imageBytes)
            putInt(LiteRtIsolatedService.KEY_TARGET_DIM, targetDim)
        }
        try {
            val resp = ipcTransport.sendRequest(LiteRtIsolatedService.MSG_EMBED_IMAGE, req)
            crashGuard.finishProbeSuccess()
            val diag = resp.getString(LiteRtIsolatedService.KEY_ERROR_DIAGNOSTICS).orEmpty()
            lastError = diag.ifBlank { null }
            val vec = resp.getFloatArray(LiteRtIsolatedService.KEY_VECTOR) ?: return@withContext null
            val accelName = resp.getString(LiteRtIsolatedService.KEY_ACCELERATOR).orEmpty()
            val accel = runCatching { LiteRtEmbeddingEngine.ActiveAccelerator.valueOf(accelName) }
                .getOrDefault(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25)
            if (vec.isEmpty() || accel == LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25) {
                return@withContext null
            }
            vec to accel
        } catch (died: IsolatedProcessDiedException) {
            crashGuard.recordNativeCrash(modelFile, LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
            lastError = LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE
            null
        } catch (t: Throwable) {
            val recovered = crashGuard.recoverStaleProbeIfNeeded()
            lastError = recovered?.reason ?: LiteRtEmbeddingEngine.formatThrowable(t)
            null
        }
    }

    override suspend fun benchmark(
        textModelFile: File?,
        visionModelFile: File?,
        sampleImageBytes: ByteArray?,
    ): LiteRtEmbeddingEngine.BenchmarkResult = withContext(Dispatchers.IO) {
        val textBytes = textModelFile?.takeIf { it.isFile }?.length() ?: 0L
        val visionBytes = visionModelFile?.takeIf { it.isFile }?.length() ?: 0L
        val guardTarget = textModelFile?.takeIf { textBytes > 0L } ?: visionModelFile?.takeIf { visionBytes > 0L }

        if (guardTarget == null) {
            return@withContext LiteRtEmbeddingEngine.BenchmarkResult(
                activeAccelerator = LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25,
                textLatencyMs = null,
                visionLatencyMs = null,
                totalLatencyMs = 1L,
                textModelBytes = textBytes,
                visionModelBytes = visionBytes,
                note = "EmbeddingGemma 2 (.litertlm) modeli seçilmedi/indirilmedi — VPS / BM25 yedeği aktif",
            )
        }

        // Önceki deneme native çöktüyse bir daha otomatik açma ve kullanıcıya net sebebi göster.
        crashGuard.blockedReasonFor(guardTarget)?.let { blocked ->
            lastError = blocked
            return@withContext LiteRtEmbeddingEngine.BenchmarkResult(
                activeAccelerator = LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25,
                textLatencyMs = null,
                visionLatencyMs = null,
                totalLatencyMs = 1L,
                textModelBytes = textBytes,
                visionModelBytes = visionBytes,
                note = blocked,
                errorDiagnostics = "$blocked · Alternatif: VPS EmbeddingGemma 2 veya embeddinggemma-300M_seq2048_mixed-precision.mediatek.mt6993.tflite",
            )
        }

        val req = baseBundle().apply {
            putString(LiteRtIsolatedService.KEY_TEXT_PATH, textModelFile?.absolutePath.orEmpty())
            putString(LiteRtIsolatedService.KEY_VISION_PATH, visionModelFile?.absolutePath.orEmpty())
            if (sampleImageBytes != null && sampleImageBytes.isNotEmpty()) {
                putByteArray(LiteRtIsolatedService.KEY_IMAGE_BYTES, sampleImageBytes)
            }
        }

        try {
            val resp = ipcTransport.sendRequest(LiteRtIsolatedService.MSG_BENCHMARK, req)
            crashGuard.finishProbeSuccess()
            val accelName = resp.getString(LiteRtIsolatedService.KEY_ACCELERATOR).orEmpty()
            val accel = runCatching { LiteRtEmbeddingEngine.ActiveAccelerator.valueOf(accelName) }
                .getOrDefault(LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25)
            val textMs = resp.getLong(LiteRtIsolatedService.KEY_TEXT_LATENCY_MS, -1L).takeIf { it >= 0L }
            val visionMs = resp.getLong(LiteRtIsolatedService.KEY_VISION_LATENCY_MS, -1L).takeIf { it >= 0L }
            val totalMs = resp.getLong(LiteRtIsolatedService.KEY_TOTAL_LATENCY_MS, 1L).coerceAtLeast(1L)
            val hwCaps = resp.getStringArrayList(LiteRtIsolatedService.KEY_HW_CAPS).orEmpty().mapNotNullTo(LinkedHashSet()) {
                runCatching { LiteRtEmbeddingEngine.ActiveAccelerator.valueOf(it) }.getOrNull()
            }
            val note = resp.getString(LiteRtIsolatedService.KEY_NOTE).orEmpty()
            val diag = resp.getString(LiteRtIsolatedService.KEY_ERROR_DIAGNOSTICS).orEmpty()
            lastError = diag.ifBlank { null }

            LiteRtEmbeddingEngine.BenchmarkResult(
                activeAccelerator = accel,
                textLatencyMs = textMs,
                visionLatencyMs = visionMs,
                totalLatencyMs = totalMs,
                textModelBytes = resp.getLong(LiteRtIsolatedService.KEY_TEXT_BYTES, textBytes),
                visionModelBytes = resp.getLong(LiteRtIsolatedService.KEY_VISION_BYTES, visionBytes),
                vectorDim = resp.getInt(LiteRtIsolatedService.KEY_TARGET_DIM, LiteRtEmbeddingEngine.MATRYOSHKA_DIMS),
                hardwareCapabilities = hwCaps,
                note = note,
                errorDiagnostics = diag,
            )
        } catch (died: IsolatedProcessDiedException) {
            crashGuard.recordNativeCrash(guardTarget, LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
            val msg = LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE
            lastError = msg
            LiteRtEmbeddingEngine.BenchmarkResult(
                activeAccelerator = LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25,
                textLatencyMs = null,
                visionLatencyMs = null,
                totalLatencyMs = 1L,
                textModelBytes = textBytes,
                visionModelBytes = visionBytes,
                note = msg,
                errorDiagnostics = "$msg · Alternatif: VPS EmbeddingGemma 2 veya embeddinggemma-300M_seq2048_mixed-precision.mediatek.mt6993.tflite",
            )
        } catch (t: Throwable) {
            val recovered = crashGuard.recoverStaleProbeIfNeeded()
            val reason = recovered?.reason ?: LiteRtEmbeddingEngine.formatThrowable(t)
            lastError = reason
            LiteRtEmbeddingEngine.BenchmarkResult(
                activeAccelerator = LiteRtEmbeddingEngine.ActiveAccelerator.FALLBACK_BM25,
                textLatencyMs = null,
                visionLatencyMs = null,
                totalLatencyMs = 1L,
                textModelBytes = textBytes,
                visionModelBytes = visionBytes,
                note = reason,
                errorDiagnostics = reason,
            )
        }
    }

    override suspend fun resetSessions() {
        crashGuard.resetBlock()
        lastError = null
        runCatching {
            ipcTransport.sendRequest(LiteRtIsolatedService.MSG_RESET, baseBundle(), timeoutMs = 5_000L)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { ipcTransport.close() }
    }

    private fun baseBundle(): Bundle = Bundle().apply {
        putInt(LiteRtIsolatedService.KEY_REQUEST_ID, requestIdGen.getAndIncrement())
        putString(LiteRtIsolatedService.KEY_STATE_DIR, stateDir.absolutePath)
        putLong(LiteRtIsolatedService.KEY_APP_VERSION, appVersionCode)
    }

    /** Android `bindService` + `Messenger` + `DeathRecipient` / `onServiceDisconnected` IPC köprüsü. */
    class AndroidServiceIpcTransport(
        private val appContext: Context,
    ) : IpcTransport {

        private val bindMutex = Mutex()
        private val pending = ConcurrentHashMap<Int, CompletableDeferred<Bundle>>()
        private val closed = AtomicBoolean(false)

        private var replyThread: HandlerThread? = null
        private var replyMessenger: Messenger? = null
        private var boundMessenger: Messenger? = null
        private var activeConnection: ServiceConnection? = null
        private var connectDeferred: CompletableDeferred<Messenger>? = null

        private val deathRecipient = IBinder.DeathRecipient {
            handleProcessDied(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
        }

        override suspend fun sendRequest(what: Int, payload: Bundle, timeoutMs: Long): Bundle {
            if (closed.get()) throw IllegalStateException("LiteRtIsolatedClient is closed")
            val requestId = payload.getInt(LiteRtIsolatedService.KEY_REQUEST_ID)
            val reply = CompletableDeferred<Bundle>()
            pending[requestId] = reply
            try {
                val target = ensureConnected()
                val msg = Message.obtain(null, what).apply {
                    data = payload
                    replyTo = ensureReplyMessenger()
                }
                try {
                    target.send(msg)
                } catch (t: Throwable) {
                    handleProcessDied(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
                    throw IsolatedProcessDiedException(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
                }
                return withTimeout(timeoutMs) { reply.await() }
            } finally {
                pending.remove(requestId)
            }
        }

        private suspend fun ensureConnected(): Messenger = bindMutex.withLock {
            boundMessenger?.let { existing ->
                if (existing.binder.isBinderAlive) return existing
            }
            val deferred = CompletableDeferred<Messenger>()
            connectDeferred = deferred

            val conn = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                    if (service == null) {
                        deferred.completeExceptionally(
                            IsolatedProcessDiedException(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE),
                        )
                        return
                    }
                    runCatching { service.linkToDeath(deathRecipient, 0) }
                    val messenger = Messenger(service)
                    boundMessenger = messenger
                    deferred.complete(messenger)
                }

                override fun onServiceDisconnected(name: ComponentName?) {
                    handleProcessDied(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
                }

                override fun onBindingDied(name: ComponentName?) {
                    handleProcessDied(LiteRtCrashGuard.DEFAULT_CRASH_MESSAGE)
                }

                override fun onNullBinding(name: ComponentName?) {
                    handleProcessDied("LiteRtIsolatedService bağlanamadı (null binding)")
                }
            }

            activeConnection = conn
            val bound = runCatching {
                appContext.bindService(
                    Intent(appContext, LiteRtIsolatedService::class.java),
                    conn,
                    Context.BIND_AUTO_CREATE,
                )
            }.getOrDefault(false)

            if (!bound) {
                activeConnection = null
                connectDeferred = null
                throw IllegalStateException("LiteRtIsolatedService bağlanamadı")
            }

            withTimeout(BIND_TIMEOUT_MS) { deferred.await() }
        }

        private fun ensureReplyMessenger(): Messenger {
            replyMessenger?.let { return it }
            val thread = HandlerThread("LiteRtIpcReply").apply { start() }
            replyThread = thread
            val handler = object : Handler(thread.looper) {
                override fun handleMessage(msg: Message) {
                    val data = Bundle(msg.data)
                    val reqId = data.getInt(LiteRtIsolatedService.KEY_REQUEST_ID, -1)
                    pending.remove(reqId)?.complete(data)
                }
            }
            return Messenger(handler).also { replyMessenger = it }
        }

        private fun handleProcessDied(reason: String) {
            boundMessenger = null
            connectDeferred?.completeExceptionally(IsolatedProcessDiedException(reason))
            connectDeferred = null
            val keys = pending.keys.toList()
            for (k in keys) {
                pending.remove(k)?.completeExceptionally(IsolatedProcessDiedException(reason))
            }
            activeConnection?.let { conn ->
                runCatching { appContext.unbindService(conn) }
            }
            activeConnection = null
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            handleProcessDied("İstemci kapatıldı")
            runCatching { replyThread?.quitSafely() }
            replyThread = null
            replyMessenger = null
        }
    }

    companion object {
        const val BIND_TIMEOUT_MS = 8_000L
        const val DEFAULT_IPC_TIMEOUT_MS = 45_000L
    }
}
