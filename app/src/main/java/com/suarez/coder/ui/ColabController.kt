package com.suarez.coder.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.execution.ColabWish
import com.suarez.coder.execution.PersistentVpsRunnerClient
import com.suarez.coder.execution.RunnerColab
import com.suarez.coder.execution.colab
import com.suarez.coder.util.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Shows the Google Colab account that jobs on the runner use, and signs in to it and out of it. */
class ColabController(
    private val scope: CoroutineScope,
    /** Null while no runner is set up. */
    private val client: () -> PersistentVpsRunnerClient?,
) {
    /** Null until the runner has told. */
    var there by mutableStateOf<RunnerColab?>(null)
        private set

    /** Why nothing is known, for the user. */
    var problem by mutableStateOf<String?>(null)
        private set
    var isBusy by mutableStateOf(false)
        private set

    fun wish(wish: ColabWish) {
        isBusy = true
        scope.launch {
            send(wish)
            isBusy = false
        }
    }

    /** Asks once, for a screen that shows it beside other things. */
    suspend fun look() = send(ColabWish.Look)

    /** Keeps what is on screen true for as long as somebody looks at it. */
    suspend fun watch() {
        while (true) {
            if (!isBusy) look()
            delay(
                when (there?.state) {
                    RunnerColab.State.INSTALLING, RunnerColab.State.CHECKING -> SOON_MS
                    else -> LATER_MS
                },
            )
        }
    }

    private suspend fun send(wish: ColabWish) {
        val runner =
            client() ?: run {
                problem = "Sunucu bağlı değil. Ayarlar > Sunucu bölümünden bağlayabilirsin."
                return
            }
        val found = runCatchingCancellable { withContext(Dispatchers.IO) { runner.colab(wish) } }
        found.onSuccess {
            there = it
            problem = if (it == null) "Sunucudaki Tessera sürümü Colab'i henüz bilmiyor. Sunucuyu güncellemek gerekiyor." else null
        }
        found.onFailure { problem = "Sunucuya ulaşılamadı: ${it.message?.take(MAX_ERROR).orEmpty()}" }
    }

    private companion object {
        const val MAX_ERROR = 160
        const val SOON_MS = 1_000L
        const val LATER_MS = 15_000L
    }
}
