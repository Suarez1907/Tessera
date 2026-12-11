package com.suarez.coder.ui

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suarez.coder.data.Settings
import com.suarez.coder.evolution.EvalRun
import com.suarez.coder.evolution.EvalSuite
import com.suarez.coder.evolution.EvalWorker
import com.suarez.coder.evolution.EvolutionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Release evaluation: a fixed task set re-solved on every version, compared run to run. */
class EvalController(
    private val app: Application,
    private val scope: CoroutineScope,
    private val settings: Settings,
    private val evoStore: EvolutionStore,
    private val onStatus: (String) -> Unit,
) {
    var runs by mutableStateOf<List<EvalRun>>(emptyList())
        private set
    var suiteSize by mutableStateOf(0)
        private set

    fun refresh() {
        scope.launch(Dispatchers.IO) {
            val suite = EvalSuite(app, settings, evoStore)
            val r = suite.evals.runs()
            val size = suite.evals.suite().size
            withContext(Dispatchers.Main) {
                runs = r
                suiteSize = size
            }
        }
    }

    fun runNow() {
        EvalWorker.start(app)
        onStatus("Değerlendirme arka planda başladı; bitince bildirim gelir.")
    }

    fun rebuildSuite() {
        scope.launch(Dispatchers.IO) {
            EvalSuite(app, settings, evoStore).ensureSuite(refresh = true)
            refresh()
        }
    }
}
