package com.filehub.backup

import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Periodic scheduling feeds the same persistent queue as new-media events. */
class BackupTriggerWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {
        if (Prefs(applicationContext).auto) Backup.runNow(applicationContext)
        return Result.success()
    }
}

/** Only retire a delayed retry by its exact id. A second request can never replace a new transfer. */
internal suspend fun wakeBackup(
    ctx: Context, jobs: List<WorkInfo>, now: Long,
    cancel: suspend (UUID) -> Unit, enqueue: suspend () -> Unit,
) {
    if (!Backup.hasPending(ctx)) return
    val active = jobs.filterNot { it.state.isFinished }
    if (active.isNotEmpty()) {
        val job = active.singleOrNull() ?: return
        if (job.state != WorkInfo.State.ENQUEUED || Backup.WORK_TAG !in job.tags || job.runAttemptCount == 0 ||
            job.nextScheduleTimeMillis !in (now + 1_000) until Long.MAX_VALUE || !Backup.needsImmediateAttempt(ctx)) return
        cancel(job.id)
    }
    if (Backup.hasPending(ctx)) enqueue()
}

class BackupWakeWorker(ctx: Context,params: WorkerParameters): CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!Backup.hasPending(ctx)) return Result.success()
        val wm = WorkManager.getInstance(ctx)
        val ready = withTimeoutOrNull(10_000) {
            wm.getWorkInfosForUniqueWorkFlow(Backup.ONESHOT)
                .first { jobs -> jobs.none { it.state == WorkInfo.State.RUNNING } }
        } ?: return if (Backup.needsImmediateAttempt(ctx)) Result.retry() else Result.success()
        wakeBackup(ctx, ready, System.currentTimeMillis(),
            cancel = { wm.cancelWorkById(it).await() },
            enqueue = { Backup.ensureScheduled(ctx)?.await() })
        return Result.success()
    }
}
class BackupRetryWorker(ctx: Context,params: WorkerParameters): CoroutineWorker(ctx,params) {
    override suspend fun doWork(): Result {Backup.runNow(applicationContext);return Result.success()}
}

class BackupBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!Prefs(context).auto) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> Backup.setAuto(context, true)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Backup.setAuto(context, true)
                if (Backup.hasPending(context)) Backup.runNow(context, Backup.Request.Media)
            }
        }
    }
}
