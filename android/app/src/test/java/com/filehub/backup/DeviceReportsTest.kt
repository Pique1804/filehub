package com.filehub.backup

import android.app.Application
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class DeviceReportsTest {
    private fun item(id: Long) = MediaScanner.Item(id, "photo-$id.jpg", Uri.parse("content://media/$id"),
        false, 1, 1200, 3, "Camera")

    @Test fun accountIdentifierIsStableAndPrivatePerProfile() {
        val ctx = RuntimeEnvironment.getApplication()
        val id = DeviceReports.id(ctx, "server-user")
        assertEquals(id, UUID.fromString(id).toString())
        assertEquals(id, DeviceReports.id(ctx, "server-user"))
        assertNotEquals(id, DeviceReports.id(ctx, "server-other-user"))
        assertNotEquals(id, DeviceReports.id(ctx, "other-server-user"))
    }

    @Test fun reportsRequireConsentForEachAccountAndServer() {
        val prefs = Prefs(RuntimeEnvironment.getApplication())
        prefs.server = "https://a.example"
        prefs.user = "one"
        assertFalse(prefs.deviceReports)
        prefs.deviceReports = true
        assertTrue(prefs.deviceReports)
        prefs.user = "two"
        assertFalse(prefs.deviceReports)
        prefs.server = "https://b.example"
        prefs.user = "one"
        assertFalse(prefs.deviceReports)
        prefs.server = "https://a.example"
        assertTrue(prefs.deviceReports)
        prefs.deviceReports = false
        assertFalse(prefs.deviceReports)
    }

    @Test fun onlyValidMatchingReceiptsCountAndRetriesRemainPending() {
        val items = (1L..4L).map { item(it) }
        val receipts = items.take(3).associate {
            it.backupKey to BackupLedger.Receipt(it.backupKey, it.size, if (it.id == 2L) 5 else it.modified,
                it.name, "a".repeat(64), 100, valid = it.id != 3L)
        }
        val result = DeviceReports.count(items, receipts, setOf(items.first().backupKey, items.last().backupKey, "missing"))
        assertEquals(DeviceCounts(total = 4, confirmed = 1, errors = 1), result)
        assertEquals(3, result.pending)
        assertEquals(-1, DeviceCounts().pending)
    }

    @Test fun retriesApplyOnlyToThatDestinationAndRevision() {
        BackupLedger(RuntimeEnvironment.getApplication()).use { db ->
            val media = item(11)
            db.enqueue("a", media)
            db.failed("a", media, "retry")
            assertEquals(setOf(media.backupKey), db.retryDeadlines("a", listOf(media)).keys)
            assertTrue(db.retryDeadlines("a", listOf(media.copy(modified = 42))).isEmpty())
            assertTrue(db.retryDeadlines("b", listOf(media)).isEmpty())
        }
    }

    @Test fun secondCopyEvidenceDescribesOnlyCheckedFiles() {
        assertNull(DeviceReports.sample(listOf(BackupCopyState.Unknown, BackupCopyState.Unavailable)))
        assertEquals(1 to 3, DeviceReports.sample(listOf(BackupCopyState.Confirmed, BackupCopyState.SameVolume,
            BackupCopyState.Unknown, BackupCopyState.Unavailable, BackupCopyState.Unconfirmed)))
    }
}
