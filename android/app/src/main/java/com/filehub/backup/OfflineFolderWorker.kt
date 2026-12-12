package com.filehub.backup

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class OfflineFolderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private val serial = Mutex()
        private const val NotificationId = 45
        internal const val Done = "folder-done"
        internal const val Total = "folder-total"
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        serial.withLock { update() }
    }

    private suspend fun update(): Result {
        val ctx = applicationContext
        val owner = inputData.getString(OfflineFolders.Account) ?: return Result.failure()
        val id = inputData.getString(OfflineFolders.Pin) ?: return Result.failure()
        val pin = OfflineFolders.find(ctx, owner, id) ?: return Result.success()
        val prefs = Prefs(ctx)
        val scope = prefs.accountScope()
        val server = prefs.server
        val user = prefs.user
        val pass = prefs.pass
        var lastCheck = 0L
        suspend fun checkCurrent(force: Boolean = false) {
            currentCoroutineContext().ensureActive()
            val now = SystemClock.elapsedRealtime()
            if (!force && now - lastCheck < 750) return
            lastCheck = now
            if (OfflineFolders.find(ctx, owner, id) == null || scope != prefs.accountScope()) {
                throw FolderFailure("access")
            }
            if (!OfflineFolders.wifi(ctx)) throw FolderFailure("wifi")
            if (!Net.isTrustedBackupConnection(ctx, server)) throw FolderFailure("network")
        }
        try {
            checkCurrent(true)
            val snapshot = Net.withBackupSession(ctx, server, user, pass) {
                val sync = OfflineFolderSync(pin, Net.base(), Net.client) { checkCurrent() }
                val existing = Offline.savedFiles(ctx).filterKeys { pin.contains(it.first, it.second) }
                    .mapKeys { it.key.second }
                var lastProgress = 0L
                sync.sync(
                    saved = existing,
                    previous = OfflineFolders.cache(ctx, owner, pin),
                    target = { path -> Offline.fileFor(ctx, scope, pin.source, path) },
                    publish = { path, temporary -> OfflineFolders.publish(ctx, owner, scope, pin, path, temporary) },
                ) { done, total ->
                    val now = SystemClock.elapsedRealtime()
                    if (lastProgress == 0L || now - lastProgress >= 1000) {
                        setProgress(workDataOf(Done to done, Total to total))
                        trySetFileHubForeground(notification(done, total))
                        lastProgress = now
                    }
                }
            } ?: throw FolderFailure("connection")
            checkCurrent(true)
            OfflineFolders.record(ctx, owner, pin.copy(checked = System.currentTimeMillis(),
                error = "", retained = snapshot.retained), snapshot.verified)
            return Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val reason = (failure as? FolderFailure)?.reason ?: "connection"
            OfflineFolders.record(ctx, owner, pin.copy(error = reason))
            // The hourly request remains active after the bounded immediate retries.
            return if (runAttemptCount < 2 && reason in setOf("wifi", "changed", "connection")) Result.retry()
                else Result.failure()
        }
    }

    private fun notification(done: Int, total: Int): ForegroundInfo {
        val ctx = applicationContext
        val open = PendingIntent.getActivity(ctx, NotificationId, Intent(ctx, MainActivity::class.java)
            .setAction(OfflineDownload.OpenAction).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = ctx.appResources()
        val notification = NotificationCompat.Builder(ctx, OfflineDownload.Channel)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(text.getString(R.string.offline_folder_title))
            .setContentText(text.getString(R.string.offline_folder_progress, done, total))
            .setContentIntent(open).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setOngoing(true).setProgress(total, done, false).build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(NotificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else ForegroundInfo(NotificationId, notification)
    }
}
