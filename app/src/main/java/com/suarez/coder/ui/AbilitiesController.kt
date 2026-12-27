package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.execution.AbilitiesToShare
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.execution.RunnerAbilities
import com.suarez.coder.execution.abilities
import com.suarez.coder.execution.askService
import com.suarez.coder.execution.removeTool
import com.suarez.coder.execution.share
import com.suarez.coder.execution.skillLibrary
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows what jobs on the runner can use, and keeps the user's skills and services there the same as here. */
class AbilitiesController(
    private val scope: CoroutineScope,
    /** Null while no runner is set up. */
    private val client: () -> PersistentVpsRunnerClient?,
    private val own: () -> AbilitiesToShare,
) {
    /** Null until the runner has told. */
    var there by mutableStateOf<RunnerAbilities?>(null)
        private set

    /** Why nothing is known, or what did not work, for the user. */
    var problem by mutableStateOf<String?>(null)
        private set
    var isBusy by mutableStateOf(false)
        private set

    /** The skills that jobs can search. Null until somebody has asked to see them. */
    var library by mutableStateOf<List<RunnerAbilities.LibrarySkill>?>(null)
        private set

    fun openLibrary() {
        val runner = client() ?: return
        if (library.isNullOrEmpty()) scope.launch { library = runCatchingCancellable { withContext(Dispatchers.IO) { runner.skillLibrary() } }.getOrDefault(emptyList()) }
    }

    /** Sends the runner what is kept here when it [has] something else. Null is a runner that cannot take any. */
    suspend fun shareIfNew(has: String?) {
        if (has == null) return
        val mine = own()
        if (mine.stamp != has) runCatchingCancellable { client()?.share(mine) }
    }

    fun refresh() = work { }

    /** After a change here: sends it, and shows what the runner makes of it. */
    fun changed() = work { it.share(own()) }

    fun remove(tool: String) = work { it.removeTool(tool) }

    fun askAgain(service: String) = work { it.askService(service) }

    private fun work(what: suspend (PersistentVpsRunnerClient) -> Unit) {
        val runner =
            client() ?: run {
                problem = "Sunucu bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin."
                return
            }
        isBusy = true
        scope.launch {
            val found =
                runCatchingCancellable {
                    withContext(Dispatchers.IO) {
                        what(runner)
                        runner.abilities()
                    }
                }
            found.onSuccess {
                there = it
                problem = if (it == null) "Sunucudaki Tessera sürümü bunu henüz bilmiyor. Sunucuyu güncellemek gerekiyor." else null
            }
            found.onFailure { problem = "Sunucuya ulaşılamadı: ${it.message?.take(MAX_ERROR).orEmpty()}" }
            isBusy = false
        }
    }

    private companion object {
        const val MAX_ERROR = 160
    }
}
