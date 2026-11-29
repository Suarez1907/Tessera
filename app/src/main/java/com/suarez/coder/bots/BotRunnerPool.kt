package com.suarez.coder.bots

import com.suarez.coder.data.SessionStore
import com.suarez.coder.llm.ChatMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared :free endpoint pacing. All bots using OpenRouter `:free` models share this single
 * limiter so 5 parallel bots do not trip the provider's 429 chain. Paid models are never delayed.
 */
class FreeModelRateLimiter(
    private val minIntervalMs: Long = 3_200L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val mutex = Mutex()
    private var lastRequestAt = 0L

    fun isFreeModel(model: String): Boolean = model.contains(":free", ignoreCase = true)

    /** Suspends until a free-model request slot opens. No-op for paid models. */
    suspend fun acquire(model: String) {
        if (!isFreeModel(model)) return
        mutex.withLock {
            val wait = minIntervalMs - (now() - lastRequestAt)
            if (wait > 0) delay(wait)
            lastRequestAt = now()
        }
    }

    /** Blocking variant for synchronous hooks (e.g. Agent.beforeCall). */
    fun acquireBlocking(model: String) {
        if (!isFreeModel(model)) return
        synchronized(this) {
            val wait = minIntervalMs - (now() - lastRequestAt)
            if (wait > 0) Thread.sleep(wait)
            lastRequestAt = now()
        }
    }
}

/** Appends messages to the mission's linked chat session and persists them on every call. */
class MissionChat(
    val linkedChatId: String,
    private val repo: String,
    private val sessionStore: SessionStore,
    seed: List<ChatMessage>,
    private val onUpdate: ((String, List<ChatMessage>) -> Unit)? = null,
) {
    val messages: MutableList<ChatMessage> = seed.toMutableList()

    @Synchronized
    fun append(message: ChatMessage) {
        messages.add(message)
        persist()
    }

    /** Replaces the session content with [all] (used when an external agent loop rewrote history). */
    @Synchronized
    fun syncFrom(all: List<ChatMessage>) {
        messages.clear()
        messages.addAll(all)
        persist()
    }

    private fun persist() {
        runCatching { sessionStore.save(linkedChatId, messages.toList(), repo, 0.0) }
        onUpdate?.invoke(linkedChatId, messages.toList())
    }
}

/**
 * Coroutine-based pool that runs bot missions in parallel (default 5, 1..8 via maxConcurrent).
 * Missions on different repos run concurrently; missions targeting the same repo+branch are
 * serialized (commit-conflict protection). Claimed missions are marked RUNNING immediately,
 * so a freshly launched mission never sits in QUEUED while a slot and the repo lock are free.
 */
class BotRunnerPool(
    private val scope: CoroutineScope,
    private val queueStore: BotQueueStore,
    private val profileStore: BotProfileStore,
    private val sessionStore: SessionStore,
    private val engine: BotSupervisorEngine = BotSupervisorEngine(profileStore = profileStore),
    private val maxConcurrent: () -> Int = { 5 },
    val rateLimiter: FreeModelRateLimiter = FreeModelRateLimiter(),
    private val ownerId: String = "pool-" + java.util.UUID.randomUUID().toString().take(8),
    private val onChatUpdated: ((String, List<ChatMessage>) -> Unit)? = null,
    private val worker: suspend (BotMission, BotProfile, MissionChat) -> Unit,
) {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val drainMutex = Mutex()

    fun keyOf(m: BotMission): String {
        val profile = profileStore.all().firstOrNull { it.id == m.botId }
        val repo = m.repo.ifBlank { profile?.defaultRepo.orEmpty() }.ifBlank { "?" }
        return repo + "@" + m.branchName
    }

    /** Kick the drain loop; safe to call repeatedly (enqueue, app start, completion). */
    fun kick() {
        scope.launch { drain() }
    }

    /** Claim and start as many missions as slots and repo locks allow. */
    suspend fun drain() = drainMutex.withLock {
        while (true) {
            val limit = maxConcurrent().coerceIn(1, 8)
            val mission = queueStore.claimParallel(ownerId, limit, ::keyOf) ?: break
            startMission(mission)
        }
    }

    private fun startMission(mission: BotMission) {
        val job = scope.launch {
            val profile = profileStore.all().firstOrNull { it.id == mission.botId }
            if (profile == null) {
                queueStore.update(mission.copy(status = BotMissionStatus.FAILED, ownerId = null, pauseReason = "Bot profili bulunamadı: ${mission.botId}"))
                jobs.remove(mission.missionId)
                drain()
                return@launch
            }
            val safe = profile.sanitized()
            val repo = mission.repo.ifBlank { safe.defaultRepo }
            val brief = engine.buildWorkerBrief(safe, mission.userIdea, repo)
            // Reuse the seeded session if the UI already created one, otherwise create it now.
            val existing = runCatching { sessionStore.load(mission.linkedChatId) }.getOrDefault(emptyList())
            val seed = existing.ifEmpty {
                listOf(ChatMessage.User(mission.userIdea), ChatMessage.Assistant(brief))
            }
            if (existing.isEmpty()) {
                runCatching { sessionStore.save(mission.linkedChatId, seed, repo, 0.0) }
            }
            val chat = MissionChat(
                linkedChatId = mission.linkedChatId,
                repo = repo,
                sessionStore = sessionStore,
                seed = seed,
                onUpdate = onChatUpdated,
            )
            val stamped = mission.copy(repo = repo)
            queueStore.update(stamped)
            try {
                worker(stamped, safe, chat)
                // If the worker did not settle the mission, let the Supervisor close it out.
                val latest = queueStore.get(mission.missionId)
                if (latest != null && latest.status == BotMissionStatus.RUNNING) {
                    val (done, outcome) = engine.decideNextStep(
                        safe,
                        latest,
                        BotSupervisorEngine.WorkerTurnSnapshot(
                            workerOutput = chat.messages.filterIsInstance<ChatMessage.Assistant>().lastOrNull()?.text.orEmpty(),
                            isWorkFinished = true,
                            ciGreen = true,
                        ),
                        freeOnlyMode = safe.workerModelPolicy == WorkerModelPolicy.FREE_ONLY,
                    )
                    chat.append(ChatMessage.Notice("Supervisor kararı: ${outcome::class.simpleName}"))
                    queueStore.update(done.copy(ownerId = null))
                } else if (latest != null && latest.ownerId != null) {
                    queueStore.update(latest.copy(ownerId = null))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                queueStore.stop(mission.missionId)
                throw e
            } catch (e: Exception) {
                chat.append(ChatMessage.Notice("Bot hatası: ${e.message ?: e::class.java.simpleName}", isError = true))
                queueStore.update(mission.copy(status = BotMissionStatus.FAILED, ownerId = null, pauseReason = e.message))
            } finally {
                jobs.remove(mission.missionId)
                drain()
            }
        }
        jobs[mission.missionId] = job
    }

    /** Running job count (for diagnostics/tests). */
    fun activeCount(): Int = jobs.values.count { it.isActive }
}
