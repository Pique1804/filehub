package com.filehub.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import androidx.work.*
import com.filehub.backup.FreeSpace.Candidate
import com.filehub.backup.FreeSpace.Review
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Advisory only. A cached row can never authorize a deletion. */
internal class CleanupCache(ctx: Context) : SQLiteOpenHelper(ctx, "cleanup.db", null, 1), java.io.Closeable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE ready(scope TEXT, id TEXT, stamp TEXT, checked INTEGER, PRIMARY KEY(scope,id))")
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun load(scope: String, now: Long): Map<String, String> = buildMap {
        readableDatabase.rawQuery("SELECT id,stamp FROM ready WHERE scope=? AND checked BETWEEN ? AND ?",
            arrayOf(scope, (now - QuickCleanup.TTL).toString(), now.toString())).use { rows ->
            while (rows.moveToNext()) put(rows.getString(0), rows.getString(1))
        }
    }

    fun save(scope: String, ready: List<Candidate>, now: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM ready WHERE checked < ? OR checked > ?", arrayOf(now - QuickCleanup.TTL, now))
            for (file in ready) db.execSQL("INSERT OR REPLACE INTO ready VALUES(?,?,?,?)",
                arrayOf(scope, file.receipt.key, QuickCleanup.stamp(file), now))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun forget(scope: String, keys: Set<String>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (key in keys) db.execSQL("DELETE FROM ready WHERE scope=? AND id=?", arrayOf(scope, key))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }
}

internal object QuickCleanup {
    const val TTL = 23 * 60 * 60 * 1000L
    private val lock = Mutex()

    // Length prefixes keep untrusted names, paths and volume IDs unambiguous.
    fun stamp(c: Candidate): String = with(c.item) {
        listOf(backupKey, volumeVersion, generation, size, modified, dateAdded, name, album, favorite,
            c.receipt.remotePath, c.receipt.sha256).joinToString("") { "${it.toString().length}:$it" }
    }

    private fun inventory(ctx: Context, scope: String): List<Candidate> {
        val records = BackupLedger(ctx).use { it.all(scope) }
        return MediaScanner.cleanupScan(ctx).mapNotNull { item ->
            val receipt = records[item.backupKey] ?: return@mapNotNull null
            if (BackupLedger.matches(receipt, item)) Candidate(item, receipt) else null
        }
    }

    fun review(ctx: Context): Review {
        val p = Prefs(ctx)
        val scope = p.backupScope()
        val unavailable = Review(scope, 0, emptyList(), false, fast = true)
        return try {
            if (!p.isConfigured() || Net.cleanupVerificationServer(ctx) == null) return unavailable
            val ready = CleanupCache(ctx).use { it.load(scope, System.currentTimeMillis()) }
            val candidates = inventory(ctx, scope)
            if (scope != p.backupScope()) return unavailable
            val checked = candidates.filter { ready[it.receipt.key] == stamp(it) }
                .map { it.copy(independentCopy = BackupCopyState.Confirmed) }
            Review(scope, candidates.size, checked, true, fast = true)
        } catch (_: Exception) { unavailable }
    }

    suspend fun prepare(ctx: Context, scope: String, background: Boolean,
                        progress: (Int, Int) -> Unit = { _, _ -> }) = lock.withLock {
        val prefs = Prefs(ctx)
        val server = Net.cleanupVerificationServer(ctx) ?: return@withLock false
        fun current() = prefs.backupScope() == scope && server == Net.cleanupVerificationServer(ctx) &&
            (!background || prefs.auto)
        if (!current()) return@withLock false
        val source = prefs.source
        val albums = prefs.selectedAlbums
        val cache = CleanupCache(ctx)
        cache.use {
            val ready = cache.load(scope, System.currentTimeMillis())
            val pending = inventory(ctx, scope).filter {
                (!background || albums.isEmpty() || it.item.album in albums) &&
                    ready[it.receipt.key] != stamp(it)
            }
            val job = currentCoroutineContext()
            var done = 0
            progress(0, pending.size)
            for (batch in pending.chunked(ReceiptVerification.BATCH_SIZE)) {
                job.ensureActive()
                if (!current()) return@withLock false
                val start = System.currentTimeMillis()
                val keys = Api.cleanupKeys(source, batch.map { it.receipt }, server, false) ?: return@withLock false
                val good = batch.filter { file ->
                    job.ensureActive()
                    file.receipt.key in keys && file.receipt.sha256.equals(
                        BackupLedger.hashLocal(ctx, file.item) { job.ensureActive() }, ignoreCase = true)
                }
                // A concurrent edit makes the original generation unusable on the next scan.
                if (!current()) return@withLock false
                cache.save(scope, good, start)
                done += batch.size
                progress(done, pending.size)
            }
            true
        }
    }

    fun unchanged(before: List<Candidate>, after: List<Candidate>, options: FreeSpace.Protection, now: Long): Boolean {
        val latest = after.associateBy { it.receipt.key }
        return before.isNotEmpty() && before.all { old ->
            val current = latest[old.receipt.key] ?: return@all false
            old.independentCopy == BackupCopyState.Confirmed && old.item.generation > 0 &&
                old.item.volumeVersion.isNotBlank() && current.item.favorite != null &&
                options.keep(current.item, now) == null && stamp(current) == stamp(old)
        }
    }

    suspend fun confirm(ctx: Context, review: Review, chosen: Set<String>, options: FreeSpace.Protection): List<Uri> {
        val server = Net.cleanupVerificationServer(ctx) ?: return emptyList()
        val scope = review.scope
        val selected = review.exactSelection(chosen, options, System.currentTimeMillis() / 1000)
        if (selected.isEmpty()) return emptyList()
        return try {
            val source = Prefs(ctx).source
            if (!FreeSpace.sameScope(ctx, review)) return emptyList()
            val ready = CleanupCache(ctx).use { it.load(scope, System.currentTimeMillis()) }
            if (selected.any { ready[it.receipt.key] != stamp(it) }) return emptyList()
            val started = android.os.SystemClock.elapsedRealtime()
            val confirmed = Api.cleanupKeys(source, selected.map { it.receipt }, server, true)
            if (confirmed != chosen || !unchanged(selected, inventory(ctx, scope), options, System.currentTimeMillis() / 1000)) {
                CleanupCache(ctx).use { it.forget(scope, chosen) }
                return emptyList()
            }
            currentCoroutineContext().ensureActive()
            if (!FreeSpace.sameScope(ctx, review) || server != Net.cleanupVerificationServer(ctx) ||
                android.os.SystemClock.elapsedRealtime() - started > 30_000L) emptyList()
            else selected.map { it.item.uri }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { emptyList() }
    }
}

class CleanupWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val p = Prefs(ctx)
        val scope = p.backupScope()
        if (!p.auto || !p.isConfigured() || Build.VERSION.SDK_INT < 30) return@withContext Result.success()
        try {
            Net.withBackupSession(ctx, p.server, p.user, p.pass) {
                if (p.auto && p.backupScope() == scope && Api.backupHealth().fastCleanup) {
                    QuickCleanup.prepare(ctx, scope, true)
                }
                Unit
            }
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.failure() } // The next successful backup schedules a new pass.
    }

    companion object {
        const val NAME = "filehub-prepare-cleanup"
        fun schedule(ctx: Context) {
            if (Build.VERSION.SDK_INT < 30) return
            val request = OneTimeWorkRequestBuilder<CleanupWorker>().setConstraints(Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED).setRequiresCharging(true).build()).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, request)
        }
    }
}
