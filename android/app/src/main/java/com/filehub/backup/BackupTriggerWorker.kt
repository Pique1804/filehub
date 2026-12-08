package com.filehub.backup

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Periodic scheduling feeds the same persistent queue as new-media events. */
class BackupTriggerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {
        if (Prefs(applicationContext).auto) Backup.runNow(applicationContext)
        return Result.success()
    }
}

/** Closes the request/worker-completion race without creating transfer chains. */
class BackupWakeWorker(ctx: Context,params: WorkerParameters): CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Backup.hasPending(ctx)) return Result.success()
        // A queued job will read the latest generation when it starts. Wait
        // briefly only for a running job that might already be finishing.
        val ready = withTimeoutOrNull(10_000) {
            WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow(Backup.ONESHOT)
                .first { jobs -> jobs.none { it.state == WorkInfo.State.RUNNING } }
        }
        if (ready != null && ready.all { it.state.isFinished } && Backup.hasPending(ctx)) Backup.ensureScheduled(ctx)
        return Result.success()
    }
}
class BackupRetryWorker(ctx: Context,params: WorkerParameters): CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {Backup.runNow(applicationContext);return Result.success()}
}

class BackupBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Prefs(context).auto) Backup.setAuto(context, true)
    }
}
