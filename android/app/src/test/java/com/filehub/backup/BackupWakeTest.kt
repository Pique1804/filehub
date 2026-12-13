package com.filehub.backup

import android.app.Application
import androidx.work.WorkInfo
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class BackupWakeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val now = 1_700_000_000_000L
    private val id = UUID.randomUUID()
    private fun job(state: WorkInfo.State = WorkInfo.State.ENQUEUED, attempts: Int = 7,
                    due: Long = now + 32 * 60_000, tag: String = Backup.WORK_TAG) =
        WorkInfo(id, state, setOf(tag), runAttemptCount = attempts, nextScheduleTimeMillis = due)

    private fun wake(vararg jobs: WorkInfo, stopAfterCancel: Boolean = false): List<String> = runBlocking {
        val calls = mutableListOf<String>()
        wakeBackup(ctx, jobs.toList(), now, cancel = {
            calls.add("cancel $it")
            if (stopAfterCancel) Backup.acknowledge(ctx, Backup.generation(ctx))
        }, enqueue = { calls.add("enqueue") })
        calls
    }

    @Test fun tapBypassesOldBackoffButNotTheRetryFromItsOwnAttempt() {
        Backup.changed(ctx, Backup.Request.Manual)
        assertEquals(listOf("cancel $id", "enqueue"), wake(job()))
        Backup.beginAttempt(ctx)
        assertTrue(wake(job()).isEmpty())
        Backup.changed(ctx, Backup.Request.Scheduled)
        assertTrue(wake(job()).isEmpty())
    }

    @Test fun photoBypassesOldBackoffWithoutResettingFileRetries() {
        Backup.changed(ctx, Backup.Request.Media)
        Backup.changed(ctx, Backup.Request.Scheduled)
        assertEquals(listOf("cancel $id", "enqueue"), wake(job()))
        assertFalse(Backup.takeManualRetry(ctx, Prefs(ctx).backupScope(), Backup.generation(ctx)))
    }

    @Test fun runningReadyAndConstrainedWorkIsNeverCancelled() {
        Backup.changed(ctx, Backup.Request.Manual)
        assertTrue(wake(job(WorkInfo.State.RUNNING)).isEmpty())
        assertTrue(wake(job(WorkInfo.State.BLOCKED)).isEmpty())
        assertTrue(wake(job(attempts = 0)).isEmpty())
        assertTrue(wake(job(due = now)).isEmpty())
        assertTrue(wake(job(due = Long.MAX_VALUE)).isEmpty())
        assertTrue(wake(job(tag = "other")).isEmpty())
        assertTrue(wake(job(), job(WorkInfo.State.RUNNING)).isEmpty())
    }

    @Test fun stopAndCompletionWinOverAnOutstandingWake() {
        Backup.changed(ctx, Backup.Request.Media)
        assertEquals(listOf("enqueue"), wake(job(WorkInfo.State.SUCCEEDED)))
        assertEquals(listOf("cancel $id"), wake(job(), stopAfterCancel = true))
        assertTrue(wake().isEmpty())
        assertTrue(wake(job()).isEmpty())
    }

    @Test fun manualRetryAppliesOnceToTheRequestedAccountAndScan() {
        val prefs = Prefs(ctx)
        prefs.user = "one"
        val scope = prefs.backupScope()
        val previous = Backup.generation(ctx)
        Backup.changed(ctx, Backup.Request.Manual)
        Backup.changed(ctx, Backup.Request.Media)
        val next = Backup.generation(ctx)
        prefs.user = "two"
        assertFalse(Backup.takeManualRetry(ctx, prefs.backupScope(), next))
        assertFalse(Backup.takeManualRetry(ctx, scope, previous))
        assertTrue(Backup.takeManualRetry(ctx, scope, next))
        assertFalse(Backup.takeManualRetry(ctx, scope, next))
    }
}
