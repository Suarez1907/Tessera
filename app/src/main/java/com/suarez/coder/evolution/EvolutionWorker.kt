package com.suarez.coder.evolution

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.suarez.coder.cost.PriorityTier
import java.util.concurrent.TimeUnit

/** Background evolution run: no UI, network only (Wi-Fi when asked), exits cleanly when disabled or over budget. */
class EvolutionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        runCatching { EvolutionEngine(applicationContext).run(force = false) }
        return Result.success()
    }

    companion object {
        val priorityTier: PriorityTier = PriorityTier.BACKGROUND_FLEX
        private const val NAME = "coder-evolution"

        /** Queued after a recorded session; KEEP so a burst of sessions becomes one run. */
        fun schedule(context: Context, wifiOnly: Boolean, delayMinutes: Long = 3) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<EvolutionWorker>()
                .setConstraints(constraints)
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .build()
            runCatching { WorkManager.getInstance(context).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, req) }
            runCatching { RemDreamWorker.schedule(context, com.suarez.coder.data.Settings(context).remDreamModeEnabled) }
        }
    }
}

/**
 * Weekly self-improvement loop (crash watch, GitHub scout, exams). Runs as a foreground job because an exam waits
 * for CI and can take longer than a normal background job is allowed to.
 */
/** "Değerlendirmeyi şimdi çalıştır": the fixed task set with the current version, in the foreground (it waits for CI). */
class EvalWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        runCatching { setForeground(WeeklyWorker.foreground(ctx, "Tessera değerlendirme seti çalışıyor")) }
        val settings = com.suarez.coder.data.Settings(ctx)
        val store = EvolutionEngine.storeFor(ctx)
        val left = { settings.examWeeklyBudget - store.spentSince(WeeklyCycle.weekStart(System.currentTimeMillis()), EvoTier.EXAM) }
        val msg = runCatching {
            EvalSuite(ctx, settings, store) { s -> runCatching { setForegroundAsync(WeeklyWorker.foreground(ctx, s)) } }.run(left)
        }.getOrElse { "Değerlendirme hatası: ${it.message?.take(120)}" }
        com.suarez.coder.ci.TaskNotifier.done(ctx, "Değerlendirme", "bitti", msg)
        return Result.success()
    }

    companion object {
        fun start(context: Context) {
            val req = androidx.work.OneTimeWorkRequestBuilder<EvalWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build()
            runCatching { WorkManager.getInstance(context).enqueueUniqueWork("coder-eval", androidx.work.ExistingWorkPolicy.KEEP, req) }
        }
    }
}

class WeeklyWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        runCatching { setForeground(foreground(applicationContext, "Tessera kendini sınıyor")) }
        runCatching {
            WeeklyCycle(applicationContext) { s -> runCatching { setForegroundAsync(foreground(applicationContext, s)) } }.run()
        }
        return Result.success()
    }

    companion object {
        private const val NAME = "coder-weekly"
        private const val CHANNEL = "coder_self"

        fun schedule(context: Context, wifiOnly: Boolean) {
            val req = androidx.work.PeriodicWorkRequestBuilder<WeeklyWorker>(7, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true).build())
                .setInitialDelay(1, TimeUnit.HOURS)
                .build()
            runCatching { WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, androidx.work.ExistingPeriodicWorkPolicy.KEEP, req) }
        }

        fun foreground(context: Context, text: String): androidx.work.ForegroundInfo {
            val nm = context.getSystemService(android.app.NotificationManager::class.java)
            if (android.os.Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "Kendini geliştirme", android.app.NotificationManager.IMPORTANCE_LOW))
            }
            val n = androidx.core.app.NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Tessera")
                .setContentText(text.take(120))
                .setOngoing(true)
                .build()
            return if (android.os.Build.VERSION.SDK_INT >= 29) androidx.work.ForegroundInfo(4207, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else androidx.work.ForegroundInfo(4207, n)
        }
    }
}


/**
 * Measured evolution in the background: while charging on Wi-Fi, runs rounds of VPS replays until the day's
 * measured-evolution budget is used (at most [MAX_ROUNDS] per run). Does nothing without a VPS or a budget.
 */
class LogEvolutionWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = com.suarez.coder.data.Settings(applicationContext)
        if (!settings.evoEnabled || settings.logEvoDailyBudgetUsd <= 0.0) return Result.success()
        val svc = LogEvolutionService(java.io.File(applicationContext.filesDir, "evolution"), settings)
        if (!svc.vpsReady()) return Result.success()
        runCatching { setForeground(WeeklyWorker.foreground(applicationContext, "Tessera ölçülen evrim turu çalıştırıyor")) }
        val rounds = if (settings.logEvoCompounding) svc.compoundingPlan().rounds else MAX_ROUNDS
        repeat(rounds) {
            val before = svc.curve.points().size
            val text = runCatching { svc.runRound() }.getOrElse { return Result.retry() }
            com.suarez.coder.agent.Agent.applyEvolvedConfig(applicationContext.filesDir)
            if (svc.curve.points().size == before) return Result.success() // budget or data exhausted: stop for today
            runCatching { setForeground(WeeklyWorker.foreground(applicationContext, text)) }
        }
        return Result.success()
    }

    companion object {
        const val MAX_ROUNDS = 6
        private const val NAME = "tessera-log-evolution"

        fun schedule(context: Context) {
            val req = androidx.work.PeriodicWorkRequestBuilder<LogEvolutionWorker>(12, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
                    .setRequiresCharging(true).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(2, TimeUnit.HOURS)
                .build()
            runCatching { WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, androidx.work.ExistingPeriodicWorkPolicy.KEEP, req) }
        }
    }
}
