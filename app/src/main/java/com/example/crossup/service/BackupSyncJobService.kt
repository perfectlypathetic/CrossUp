package com.example.crossup.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.example.crossup.AppScope
import com.example.crossup.GameLog
import com.example.crossup.ai.CloudSync
import com.example.crossup.ai.GitHubSync
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Arka planda seçilen periyotla (6s / 12s / Günlük / Haftalık) çift yönlü GitHub ve
 * bulut yedeğini çalıştıran Android [JobService]. Ek bağımlılık gerektirmez.
 */
class BackupSyncJobService : JobService() {
    @Volatile
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        activeJob = AppScope.launch {
            var retry = false
            runCatching {
                GitHubSync.syncIfDue(ctx)
                if (CloudSync.uri(ctx) != null) {
                    CloudSync.sync(ctx)
                }
            }.onFailure { err ->
                GameLog.w("BackupJob", "periyodik yedekleme hatası: ${err.message}")
                retry = true
            }
            jobFinished(params, retry)
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeJob?.cancel()
        activeJob = null
        return true
    }
}

/**
 * [BackupSyncJobService] zamanlayıcısı.
 */
object BackupSyncScheduler {
    private const val TAG = "BackupJob"
    private const val JOB_ID = 4401

    fun scheduleIfNeeded(ctx: Context, forceReschedule: Boolean = false) {
        val app = ctx.applicationContext
        val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        if (!GitHubSync.isEnabled(app) && CloudSync.uri(app) == null) {
            js.cancel(JOB_ID)
            return
        }
        if (!forceReschedule && js.getPendingJob(JOB_ID) != null) return
        val intervalMs = GitHubSync.getBackupInterval(app).hours * 3_600_000L
        val job = JobInfo.Builder(JOB_ID, ComponentName(app, BackupSyncJobService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setRequiresBatteryNotLow(true)
            .setPeriodic(intervalMs)
            .setPersisted(true)
            .build()
        val res = js.schedule(job)
        GameLog.i(
            TAG,
            "periyodik yedek zamanlandı: aralık=${GitHubSync.getBackupInterval(app).labelTr}, sonuç=$res"
        )
    }
}
