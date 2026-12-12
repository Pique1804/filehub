package com.filehub.backup

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** All calls belong to the account that started them. Never follow a redirected POST. */
internal suspend fun profileRequest(path: String, data: JSONObject? = null, timeout: Long = 30): JSONObject {
    val session = Net.captureProfileSession() ?: throw IOException("No session")
    return withContext(Dispatchers.IO + session) {
        val request = Request.Builder().url(Net.url(path))
        if (data != null) request.post(data.toString().toRequestBody("application/json".toMediaType()))
        Net.client.newBuilder().followRedirects(false).callTimeout(timeout, TimeUnit.SECONDS).build()
            .newCall(request.build()).execute().use {
                if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
                JSONObject(it.body?.string().orEmpty().ifBlank { "{}" })
            }
    }
}

internal data class DeviceCounts(val total: Int = -1, val confirmed: Int = -1, val errors: Int = -1) {
    val pending get() = if (total < 0 || confirmed < 0) -1 else total - confirmed
}

internal object DeviceReports {
    private val lock = Mutex()

    fun canRead(ctx: Context): Boolean {
        val permissions = when {
            Build.VERSION.SDK_INT >= 34 -> listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_VISUAL_USER_SELECTED")
            Build.VERSION.SDK_INT >= 33 -> listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO")
            else -> listOf("READ_EXTERNAL_STORAGE")
        }
        return permissions.any {
            ContextCompat.checkSelfPermission(ctx, "android.permission.$it") == PackageManager.PERMISSION_GRANTED
        }
    }

    fun count(items: List<MediaScanner.Item>, receipts: Map<String, BackupLedger.Receipt>, retry: Set<String>): DeviceCounts {
        var confirmed = 0
        var errors = 0
        for (item in items) {
            if (BackupLedger.matches(receipts[item.backupKey], item)) confirmed++
            else if (item.backupKey in retry) errors++
        }
        return DeviceCounts(items.size, confirmed, errors)
    }

    fun sample(states: List<BackupCopyState>): Pair<Int, Int>? {
        val checked = states.filter { it != BackupCopyState.Unknown && it != BackupCopyState.Unavailable }
        return if (checked.isEmpty()) null else checked.count { it == BackupCopyState.Confirmed } to checked.size
    }

    suspend fun measure(ctx: Context, scope: String, albums: Set<String>) = withContext(Dispatchers.IO) {
        runCatching {
            if (!canRead(ctx)) return@runCatching DeviceCounts()
            val items = MediaScanner.scan(ctx, albums, chronological = false)
            BackupLedger(ctx).use { ledger ->
                count(items, ledger.all(scope), ledger.retryDeadlines(scope, items).keys)
            }
        }.getOrDefault(DeviceCounts())
    }

    @Synchronized
    fun id(ctx: Context, account: String): String {
        val store = ctx.getSharedPreferences("filehub_devices", Context.MODE_PRIVATE)
        val key = Offline.digest(account)
        return store.getString(key, null) ?: UUID.randomUUID().toString().also {
            store.edit().putString(key, it).apply()
        }
    }

    /** Aggregate only. A second-copy sample is scoped to the destination and albums checked. */
    suspend fun report(ctx: Context, scope: String, albums: Set<String>, counts: DeviceCounts? = null,
                       sample: Pair<Int, Int>? = null, synced: Boolean = false): Boolean {
        val session = Net.captureProfileSession() ?: return false
        return try {
            withContext(Dispatchers.IO + session) {
                lock.withLock {
                    val prefs = Prefs(ctx)
                    val account = prefs.accountScope()
                    if (!prefs.deviceReports || scope != prefs.backupScope() || prefs.selectedAlbums != albums ||
                        Net.user != prefs.user || Net.base() != Net.normalizedServer(prefs.server)) return@withLock false
                    val key = Offline.digest(scope + "\u001e" + albums.sorted().joinToString("\u001f"))
                    val cache = ctx.getSharedPreferences("filehub_device_counts", Context.MODE_PRIVATE)
                    val now = System.currentTimeMillis() / 1000
                    val data = JSONObject(cache.getString(key, null) ?: "{}")
                    if (counts != null) {
                        data.put("total", counts.total).put("confirmed", counts.confirmed)
                            .put("pending", counts.pending).put("errors", counts.errors)
                            .put("checkedAt", if (counts.total >= 0) now else 0L)
                    }
                    if (sample != null) {
                        data.put("second", sample.first).put("secondChecked", sample.second).put("secondAt", now)
                    }
                    if (synced) data.put("lastSync", now)
                    cache.edit().putString(key, data.toString()).apply()
                    if (!Net.isTrustedBackupConnection(ctx, prefs.server)) return@withLock false
                    for (field in listOf("total", "confirmed", "pending", "errors", "second", "secondChecked")) {
                        if (!data.has(field)) data.put(field, -1)
                    }
                    for (field in listOf("lastSync", "secondAt", "checkedAt")) if (!data.has(field)) data.put(field, 0)
                    data.put("id", id(ctx, account)).put("auto", prefs.auto)
                        .put("name", Build.MODEL.orEmpty().trim().take(72).ifBlank { "Android" })
                    if (!prefs.deviceReports || scope != prefs.backupScope() || prefs.selectedAlbums != albums ||
                        Net.user != prefs.user || Net.base() != Net.normalizedServer(prefs.server)) return@withLock false
                    profileRequest("/api/devices/report", data, 5)
                    true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // An older server or unavailable network must never turn a completed backup into a failure.
            false
        }
    }
}
