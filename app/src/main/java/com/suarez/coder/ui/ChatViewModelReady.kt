package com.suarez.coder.ui

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * What is known about the runner before a message goes there. It is found out while the user still types, so that sending
 * waits for nothing but the job itself.
 */
internal class RunnerReadiness(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var url = ""
    private var seenAtMs = Long.MIN_VALUE / 2
    private var askedAtMs = Long.MIN_VALUE / 2

    /** The default branch of each repository that GitHub was asked about. */
    val defaultBranches = ConcurrentHashMap<String, String>()

    /** True when the runner at [address] answered a moment ago. One that is gone since then shows when the job is sent. */
    @Synchronized
    fun isThere(address: String): Boolean = address == url && clock() - seenAtMs < FRESH_MS

    /** True once for a stretch of typing. */
    @Synchronized
    fun shouldAsk(address: String): Boolean {
        if (address.isBlank() || address == url && clock() - askedAtMs < ASK_AGAIN_MS) return false
        if (address != url) seenAtMs = Long.MIN_VALUE / 2
        url = address
        askedAtMs = clock()
        return true
    }

    @Synchronized
    fun answered(address: String) {
        if (address == url) seenAtMs = clock()
    }

    private companion object {
        const val FRESH_MS = 60_000L
        const val ASK_AGAIN_MS = 40_000L
    }
}

internal val ChatViewModel.runnerAddress: String get() = settings.sandboxUrl.trim().trimEnd('/')

/** Has the runner fetch the repository and open its connection to the model, and learns that the runner is there. */
internal fun ChatViewModel.getRunnerReady() {
    val address = runnerAddress
    if (!runnerReadiness.shouldAsk(address)) return
    val target = targetForSession(currentSessionId)
    val a = agent
    viewModelScope.launch(Dispatchers.IO) {
        val repo = runnerRepo(a, target)
        if (repo.isBlank()) return@launch
        val base = resolveVpsBaseBranch(a, repo, target.branch)
        val there = buildPersistentRunnerClient(address).warmUp(repo, base, settings.githubToken) ?: return@launch
        runnerReadiness.answered(address)
        abilitiesCtl.shareIfNew(there.abilities)
    }
}
