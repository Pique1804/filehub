package com.filehub.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import java.util.concurrent.TimeUnit

object Backup {
    const val ONESHOT="filehub-now"
    const val PERIODIC="filehub-auto"
    const val WORK_TAG="filehub-transfer"
    private val scheduler=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    @Synchronized fun generation(ctx: Context)=ctx.getSharedPreferences("filehub_queue",Context.MODE_PRIVATE).getLong("generation",0)
    enum class Request { Scheduled, Media, Manual }
    @Synchronized internal fun changed(ctx: Context, request: Request) {
        val next = generation(ctx) + 1
        val edit = ctx.getSharedPreferences("filehub_queue", Context.MODE_PRIVATE).edit().putLong("generation", next)
        if (request != Request.Scheduled) edit.putLong("urgent", next)
        if (request == Request.Manual) {
            edit.putLong("manual", next).putString("manualScope", Offline.digest(Prefs(ctx).backupScope()))
        }
        edit.commit()
    }

    // A new photo or tap may bypass an older backoff, never the failure of its own attempt.
    @Synchronized internal fun beginAttempt(ctx: Context) {
        ctx.getSharedPreferences("filehub_queue", Context.MODE_PRIVATE).edit().putLong("attempted", generation(ctx)).commit()
    }
    @Synchronized internal fun needsImmediateAttempt(ctx: Context): Boolean {
        val queue = ctx.getSharedPreferences("filehub_queue", Context.MODE_PRIVATE)
        return queue.getLong("urgent", 0) > maxOf(queue.getLong("attempted", 0), queue.getLong("completed", 0))
    }
    @Synchronized internal fun takeManualRetry(ctx: Context, scope: String, scan: Long): Boolean {
        val queue = ctx.getSharedPreferences("filehub_queue", Context.MODE_PRIVATE)
        val manual = queue.getLong("manual", 0)
        if (manual <= queue.getLong("completed", 0) || manual > scan ||
            queue.getString("manualScope", null) != Offline.digest(scope)) return false
        queue.edit().remove("manual").remove("manualScope").commit()
        return true
    }
    fun acknowledge(ctx: Context,generation: Long) {ctx.getSharedPreferences("filehub_queue",Context.MODE_PRIVATE).edit().putLong("completed",generation).commit()}
    fun hasPending(ctx: Context)=generation(ctx)>ctx.getSharedPreferences("filehub_queue",Context.MODE_PRIVATE).getLong("completed",0)
    fun workInfos(ctx: Context)=WorkManager.getInstance(ctx).let { wm ->
        combine(wm.getWorkInfosForUniqueWorkFlow(ONESHOT),wm.getWorkInfosForUniqueWorkFlow(PERIODIC)){a,b->a+b}
    }
    fun stop(ctx: Context) {
        val wm=WorkManager.getInstance(ctx);wm.cancelAllWorkByTag(WORK_TAG);wm.cancelUniqueWork("filehub-wakeup");wm.cancelUniqueWork("filehub-retry")
        acknowledge(ctx,generation(ctx))
    }
    private fun constraints(p: Prefs)=Constraints.Builder()
        .setRequiredNetworkType(if(p.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true).build()
    fun networkAllowed(ctx: Context): Boolean {
        if(!Prefs(ctx).wifiOnly)return true
        val cm=ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.getNetworkCapabilities(cm.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)==true
    }
    fun ensureScheduled(ctx: Context): Operation? {
        val prefs = Prefs(ctx)
        if (!Net.supportsBackgroundBackup(prefs.server)) {
            prefs.status = ctx.appResources().getString(R.string.backup_https_required)
            return null
        }
        val req=OneTimeWorkRequestBuilder<BackupWorker>().addTag(WORK_TAG)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,30,TimeUnit.SECONDS).setConstraints(constraints(prefs)).build()
        return WorkManager.getInstance(ctx).enqueueUniqueWork(ONESHOT,ExistingWorkPolicy.KEEP,req)
    }
    /** Events update a generation, rather than appending unbounded chains. */
    fun runNow(ctx: Context, request: Request = Request.Scheduled): Boolean {
        val server = Prefs(ctx).server
        if (!Net.supportsBackgroundBackup(server) || !Net.isTrustedBackupConnection(ctx, server)) {
            Prefs(ctx).status = ctx.appResources().getString(R.string.backup_https_required)
            ensureScheduled(ctx)
            return false
        }
        changed(ctx, request);ensureScheduled(ctx)
        val wake=OneTimeWorkRequestBuilder<BackupWakeWorker>().setInitialDelay(1,TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR,30,TimeUnit.SECONDS)
            .setConstraints(constraints(Prefs(ctx))).build()
        // A previous helper may itself be waiting after a long transfer. Only replace
        // the helper here, never the uploader.
        val policy = if (request == Request.Scheduled) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
        WorkManager.getInstance(ctx).enqueueUniqueWork("filehub-wakeup",policy,wake)
        return true
    }
    /** Configuration changes deliberately pause the current request once; TUS state survives. */
    fun settingsChanged(ctx: Context) {
        scheduler.launch {
            WorkManager.getInstance(ctx).cancelUniqueWork(ONESHOT).result.get()
            if(Prefs(ctx).auto || hasPending(ctx))runNow(ctx)
        }
    }
    fun retryLater(ctx: Context,delayMs: Long) {
        val req=OneTimeWorkRequestBuilder<BackupRetryWorker>().setInitialDelay(delayMs.coerceAtLeast(30000),TimeUnit.MILLISECONDS)
            .setConstraints(constraints(Prefs(ctx))).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork("filehub-retry",ExistingWorkPolicy.REPLACE,req)
    }
    fun retryFailed(ctx: Context) { runNow(ctx, Request.Manual) }
    fun setAuto(ctx: Context,on: Boolean) {
        val wm=WorkManager.getInstance(ctx)
        val p=Prefs(ctx)
        if (on && !Net.supportsBackgroundBackup(p.server)) {
            wm.cancelUniqueWork(PERIODIC)
            MediaWatchJob.cancel(ctx)
            p.status = ctx.appResources().getString(R.string.backup_https_required)
            return
        }
        if(on){
            val req=PeriodicWorkRequestBuilder<BackupTriggerWorker>(p.intervalMin.coerceAtLeast(15),TimeUnit.MINUTES).setConstraints(constraints(p)).build()
            wm.enqueueUniquePeriodicWork(PERIODIC,ExistingPeriodicWorkPolicy.UPDATE,req);MediaWatchJob.schedule(ctx)
        }else{wm.cancelUniqueWork(CleanupWorker.NAME);wm.cancelUniqueWork(PERIODIC);MediaWatchJob.cancel(ctx);stop(ctx)}
    }
}
