package com.suarez.coder.memory

import java.io.File

/**
 * Turns a finished session into a handful of short, durable memories. It never stores the chat log itself:
 * only decisions, solved root causes and project rules, capped at 5 rows of <= 280 characters.
 *
 * Noise filter: short/small talk, half turns that produced errors (no root cause, session not succeeded) and
 * sessions without any engineering signal produce nothing at all.
 */
class SessionMemoryCrystallizer(
    private val store: HybridMemoryStore,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Turn(val role: String, val text: String)

    data class Session(
        val sessionId: String,
        val repoKey: String,
        val task: String = "",
        val messages: List<Turn> = emptyList(),
        val files: List<String> = emptyList(),
        val rules: List<String> = emptyList(),
        val rootCause: String? = null,
        val succeeded: Boolean = true,
    )

    companion object {
        const val MIN_TOTAL_CHARS = 400
        const val MAX_ENTRIES = 5
        const val MIN_MEMO_CHARS = 60
        const val MAX_MEMO_CHARS = 400
        const val MAX_DECISIONS = 3

        private val ENGINEERING = Regex(
            "(?i)(commit|branch|test|build|gradle|ci|hata|hata|kök neden|root cause|refactor|karar|kural|convention|"
                + "api|veri|mimari|architect|should always|never use|yerine)",
        )
        private val DECISION_MARKER = Regex(
            "(?i)(karar|bundan sonra|yerine|kök neden|root cause|refactor|kural|convention|mimari|architect|"
                + "should always|never use|yerine kullan)",
        )
        private val SENTENCE = Regex("(?<=[.!?])\\s+")
    }

    /** @return the rows actually stored (empty when the turn was noise). Older conflicting rows become SUPERSEDED. */
    fun crystallize(session: Session): List<MemoryEntry> {
        if (!isSubstantive(session)) return emptyList()
        val out = ArrayList<MemoryEntry>()

        session.rootCause?.takeIf { it.isNotBlank() }?.let { cause ->
            out += draft(
                session = session,
                kind = MemoryKind.BUG_TRAP_ROOT_CAUSE,
                title = "Kök neden: " + cause.trim().take(60),
                summary = cause,
                confidence = 0.8,
            )
        }

        for (rule in session.rules) {
            if (rule.isBlank() || out.size >= MAX_ENTRIES) break
            out += draft(
                session = session,
                kind = MemoryKind.REPO_CONVENTION,
                title = rule.trim().take(60),
                summary = rule,
                confidence = 0.7,
            )
        }

        for (decision in decisions(session)) {
            if (out.size >= MAX_ENTRIES) break
            out += draft(
                session = session,
                kind = MemoryKind.ARCHITECTURAL_DECISION,
                title = decision.take(60),
                summary = decision,
                confidence = 0.65,
            )
        }

        return out.take(MAX_ENTRIES).map { store.upsertWithSupersede(it).entry }
    }

    /**
     * FailureGenomeTracker / DraftJudge uyumu: tekrarlayan bir tuzağı BUG_TRAP_ROOT_CAUSE olarak kristalleştirir.
     * Aynı tuzak tekrar gelirse önceki kayıt SUPERSEDED olur.
     */
    fun crystallizeTrap(repoKey: String, sessionId: String, trap: String, files: List<String> = emptyList()): MemoryEntry? {
        val cleaned = trap.trim()
        if (repoKey.isBlank() || cleaned.length < 20) return null
        val entry = MemoryEntry(
            id = "",
            repoKey = repoKey,
            kind = MemoryKind.BUG_TRAP_ROOT_CAUSE,
            title = ("Tuzak: " + cleaned).take(80),
            summary = cleaned,
            relatedFiles = files,
            tags = listOf("trap", "regression"),
            confidence = 0.75,
            sourceSessionId = sessionId,
            createdAt = now(),
        )
        return store.upsertWithSupersede(entry).entry
    }

    private fun draft(
        session: Session,
        kind: MemoryKind,
        title: String,
        summary: String,
        confidence: Double,
    ): MemoryEntry = MemoryEntry(
        id = "",
        repoKey = session.repoKey,
        kind = kind,
        title = title.trim(),
        summary = MemoryEntry.clampSummary(summary),
        relatedFiles = session.files.take(4),
        tags = tags(session, kind),
        confidence = confidence,
        sourceSessionId = session.sessionId,
        createdAt = now(),
    )

    private fun tags(session: Session, kind: MemoryKind): List<String> = buildList {
        add(kind.name.lowercase())
        if (session.files.isNotEmpty()) add("files")
        if (session.task.isNotBlank()) add("session")
    }

    private fun decisions(session: Session): List<String> {
        val out = ArrayList<String>()
        for (turn in session.messages) {
            if (!turn.role.equals("assistant", true)) continue
            for (sentence in turn.text.split(SENTENCE)) {
                val s = sentence.trim().replace(Regex("\\s+"), " ")
                if (s.length !in MIN_MEMO_CHARS..MAX_MEMO_CHARS) continue
                if (!DECISION_MARKER.containsMatchIn(s)) continue
                if (out.none { it.equals(s, true) }) out += s
                if (out.size >= MAX_DECISIONS) return out
            }
        }
        return out
    }

    /** Gürültü filtresi: kısa sohbet, yarım/hata turları ve mühendislik sinyali olmayan oturumlar kayıt üretmez. */
    private fun isSubstantive(session: Session): Boolean {
        if (session.repoKey.isBlank()) return false
        val turns = session.messages.filter { it.text.isNotBlank() }
        if (turns.isEmpty() && session.rootCause.isNullOrBlank() && session.rules.isEmpty()) return false
        if (turns.sumOf { it.text.length } < MIN_TOTAL_CHARS && session.rootCause.isNullOrBlank() && session.rules.isEmpty()) return false
        if (!session.succeeded && session.rootCause.isNullOrBlank()) return false
        if (session.rootCause.isNullOrBlank() && session.rules.isEmpty() && !hasEngineeringSignal(session, turns)) return false
        return true
    }

    private fun hasEngineeringSignal(session: Session, turns: List<Turn>): Boolean {
        if (session.files.isNotEmpty()) return true
        if (ENGINEERING.containsMatchIn(session.task)) return true
        return turns.any { ENGINEERING.containsMatchIn(it.text) }
    }
}

/** App-wide handle so the UI and the tool surface share one store instance. */
object MemoryRuntime {
    @Volatile
    private var instance: HybridMemoryStore? = null

    @Volatile
    private var embeddingInstance: OnDeviceEmbeddingManager? = null

    @Volatile
    private var multimodalInstance: MultimodalSemanticMemory? = null

    @Volatile
    private var decisionCacheInstance: com.suarez.coder.mesh.SemanticDecisionCache? = null

    @Volatile
    private var visualRegressionInstance: com.suarez.coder.qa.VisualRegressionMemory? = null

    @Volatile
    private var codeRetrieverInstance: com.suarez.coder.context.HybridCodeRetriever? = null

    @Volatile
    private var semanticHubInstance: SemanticMemoryHub? = null

    @Volatile
    private var semanticRouterInstance: com.suarez.coder.decision.OnDeviceSemanticRouter? = null

    @Volatile
    private var visionEmbedderInstance: OnDeviceVisionEmbedder? = null

    @Volatile
    private var vpsBridgeRef: MultimodalSemanticMemory.VpsMemoryBridge? = null

    @Volatile
    private var appContextRef: android.content.Context? = null

    fun registerAppContext(context: android.content.Context?) {
        val appCtx = context?.applicationContext ?: context
        if (appCtx != null) appContextRef = appCtx
    }

    fun createDriver(
        context: android.content.Context? = appContextRef,
    ): OnnxEmbeddingEngine {
        val appCtx = (context?.applicationContext ?: context) ?: appContextRef
        return OnnxEmbeddingEngine(context = appCtx)
    }

    fun store(context: android.content.Context? = null): HybridMemoryStore {
        instance?.let { return it }
        val dir = context?.let { File(it.filesDir, "memory") }
        val created = HybridMemoryStore(dir)
        instance = created
        return created
    }

    /** Test / advanced callers: install an explicit store. */
    fun install(store: HybridMemoryStore): HybridMemoryStore {
        instance = store
        return store
    }

    fun attachVpsBridge(bridge: MultimodalSemanticMemory.VpsMemoryBridge?) {
        vpsBridgeRef = bridge
        multimodalInstance = null
    }

    fun embeddingManager(context: android.content.Context? = null): OnDeviceEmbeddingManager {
        registerAppContext(context)
        embeddingInstance?.let { return it }
        val appCtx = (context?.applicationContext ?: context) ?: appContextRef
        val dir = appCtx?.let { OnDeviceEmbeddingManager.defaultDir(it.filesDir) }
            ?: File(System.getProperty("java.io.tmpdir", "."), "embeddinggemma2")
        val driver = createDriver(appCtx)
        val created = OnDeviceEmbeddingManager(
            modelsDir = dir,
            runtime = driver,
            context = appCtx,
        )
        val ortVision = OnDeviceVisionEmbedder.OrtVisionBackend(driver, appCtx)
        val vision = OnDeviceVisionEmbedder(
            embeddingManager = created,
            onnxEngine = driver,
            context = appCtx,
            backend = ortVision,
        )
        visionEmbedderInstance = vision
        created.attachVisionEmbedder(vision)
        created.registerVisionResetCallback { ortVision.reset() }
        created.registerSignatureChangeListener { sig ->
            runCatching { multimodalInstance?.syncSignature(sig) }
            runCatching { codeRetrieverInstance?.syncSignature(sig) }
            runCatching { semanticHubInstance?.syncSignature(sig) }
            runCatching { semanticRouterInstance?.invalidatePrototypes() }
        }
        embeddingInstance = created
        return created
    }

    fun installEmbeddingManager(manager: OnDeviceEmbeddingManager): OnDeviceEmbeddingManager {
        embeddingInstance = manager
        multimodalInstance = null
        codeRetrieverInstance = null
        semanticHubInstance = null
        semanticRouterInstance = null
        visionEmbedderInstance = null
        return manager
    }

    fun multimodal(context: android.content.Context? = null): MultimodalSemanticMemory {
        multimodalInstance?.let { return it }
        val file = context?.let { MultimodalSemanticMemory.defaultFile(it.filesDir) }
        val created = MultimodalSemanticMemory(
            storeFile = file,
            embeddingManager = embeddingManager(context),
            vpsBridge = vpsBridgeRef,
        )
        multimodalInstance = created
        return created
    }

    fun codeRetriever(context: android.content.Context? = null): com.suarez.coder.context.HybridCodeRetriever {
        codeRetrieverInstance?.let { return it }
        val appCtx = (context?.applicationContext ?: context) ?: appContextRef
        val file = appCtx?.let { com.suarez.coder.context.HybridCodeRetriever.defaultFile(it.filesDir) }
        val created = com.suarez.coder.context.HybridCodeRetriever(
            indexFile = file,
            embeddingManager = embeddingManager(appCtx),
        )
        codeRetrieverInstance = created
        return created
    }

    fun semanticMemoryHub(context: android.content.Context? = null): SemanticMemoryHub {
        semanticHubInstance?.let { return it }
        val appCtx = (context?.applicationContext ?: context) ?: appContextRef
        val file = appCtx?.let { SemanticMemoryHub.defaultFile(it.filesDir) }
        val created = SemanticMemoryHub(
            storeFile = file,
            embeddingManager = embeddingManager(appCtx),
        )
        semanticHubInstance = created
        return created
    }

    fun semanticRouter(context: android.content.Context? = null): com.suarez.coder.decision.OnDeviceSemanticRouter {
        semanticRouterInstance?.let { return it }
        val appCtx = (context?.applicationContext ?: context) ?: appContextRef
        val created = com.suarez.coder.decision.OnDeviceSemanticRouter(
            embeddingManager = embeddingManager(appCtx),
        )
        semanticRouterInstance = created
        return created
    }

    fun visionEmbedder(context: android.content.Context? = null): OnDeviceVisionEmbedder {
        visionEmbedderInstance?.let { return it }
        val mgr = embeddingManager(context)
        return visionEmbedderInstance ?: OnDeviceVisionEmbedder(
            embeddingManager = mgr,
            context = (context?.applicationContext ?: context) ?: appContextRef,
        ).also {
            visionEmbedderInstance = it
            mgr.attachVisionEmbedder(it)
        }
    }

    fun semanticDecisionCache(context: android.content.Context? = null): com.suarez.coder.mesh.SemanticDecisionCache {
        decisionCacheInstance?.let { return it }
        val file = context?.let { com.suarez.coder.mesh.SemanticDecisionCache.defaultFile(it.filesDir) }
        val created = com.suarez.coder.mesh.SemanticDecisionCache(
            storeFile = file,
            embeddingManager = embeddingManager(context),
        )
        decisionCacheInstance = created
        return created
    }

    fun visualRegressionMemory(context: android.content.Context? = null): com.suarez.coder.qa.VisualRegressionMemory {
        visualRegressionInstance?.let { return it }
        val file = context?.let { com.suarez.coder.qa.VisualRegressionMemory.defaultFile(it.filesDir) }
        val created = com.suarez.coder.qa.VisualRegressionMemory(
            storeFile = file,
            multimodalMemory = multimodal(context),
            embeddingManager = embeddingManager(context),
        )
        visualRegressionInstance = created
        return created
    }

    fun crystallizer(): SessionMemoryCrystallizer = SessionMemoryCrystallizer(store())
}
