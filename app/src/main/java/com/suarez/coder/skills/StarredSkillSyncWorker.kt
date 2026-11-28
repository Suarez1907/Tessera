package com.suarez.coder.skills

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.suarez.coder.data.Settings
import com.suarez.coder.tools.GitHub
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Periodic (6h, CONNECTED) and on-demand WorkManager worker that syncs skills from the user's
 * GitHub starred repositories via [StarredSkillWatcher].
 */
class StarredSkillSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val settings = Settings(applicationContext)
        val force = inputData.getBoolean(KEY_FORCE, false)
        if (!force && !settings.autoSyncStarredSkills) return Result.success()
        if (settings.githubToken.isBlank()) return Result.success()
        val github = GitHub({ settings.githubToken })
        val repo = SkillRepository(File(applicationContext.filesDir, "skills"), { null }, { _, _ -> null })
        runCatching { StarredSkillWatcher.create(settings, github, repo).sync(force = force) }
        return Result.success()
    }

    companion object {
        private const val PERIODIC_NAME = "coder-starred-skills-sync"
        private const val ONE_TIME_NAME = "coder-starred-skills-sync-now"
        const val KEY_FORCE = "force"

        fun schedule(context: Context, enabled: Boolean) {
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
            if (!enabled) {
                wm.cancelUniqueWork(PERIODIC_NAME)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<StarredSkillSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun syncNow(context: Context) {
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<StarredSkillSyncWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FORCE to true))
                .build()
            wm.enqueueUniqueWork(ONE_TIME_NAME, ExistingWorkPolicy.REPLACE, req)
        }
    }
}
