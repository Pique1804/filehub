package com.filehub.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Unpinning stops updates. Already saved files stay visible as individual downloads. */
internal data class FolderPin(
    val id: String,
    val source: String,
    val path: String,
    val limit: Long,
    val checked: Long = 0,
    val error: String = "",
    val retained: Int = 0,
) {
    fun contains(storage: String, child: String): Boolean =
        source == storage && child.startsWith("$path/")

    fun overlaps(storage: String, child: String): Boolean = source == storage &&
        (path == child || contains(storage, child) || path.startsWith("$child/"))

    fun encode(): String = JSONObject().put("source", source).put("path", path)
        .put("limit", limit).put("checked", checked).put("error", error)
        .put("retained", retained).toString()

    companion object {
        const val DefaultLimit = 512L * 1024 * 1024
        val limits = listOf(100L * 1024 * 1024, DefaultLimit, 2L * 1024 * 1024 * 1024)
        fun decode(id: String, json: String): FolderPin {
            val obj = JSONObject(json)
            return FolderPin(id, obj.getString("source"), obj.getString("path"),
                obj.getLong("limit"), obj.optLong("checked"), obj.optString("error"),
                obj.optInt("retained"))
        }
    }
}

internal object OfflineFolders {
    const val Account = "folders-account"
    const val Pin = "folders-id"
    private const val Prefix = "pin:"
    private const val Cache = "verified:"
    private const val Now = "folder-now:"
    private const val Cycle = "folder-hourly:"

    fun account(ctx: Context) = "offline-folders-" + Offline.digest(Prefs(ctx).accountScope())

    private fun store(ctx: Context, owner: String) =
        ctx.getSharedPreferences(owner, Context.MODE_PRIVATE)

    fun list(ctx: Context, owner: String): List<FolderPin> {
        if (account(ctx) != owner || !Prefs(ctx).isConfigured()) return emptyList()
        return store(ctx, owner).all.mapNotNull { (key, value) ->
            if (key.startsWith(Prefix) && value is String) {
                runCatching { FolderPin.decode(key.removePrefix(Prefix), value) }.getOrNull()
            } else null
        }.sortedBy { it.path }
    }

    fun find(ctx: Context, owner: String, id: String): FolderPin? {
        if (account(ctx) != owner || !Prefs(ctx).isConfigured()) return null
        return store(ctx, owner).getString(Prefix + id, null)?.let { FolderPin.decode(id, it) }
    }

    fun observe(ctx: Context, owner: String) =
        WorkManager.getInstance(ctx).getWorkInfosByTagFlow(owner)

    fun covered(ctx: Context, source: String, path: String) =
        list(ctx, account(ctx)).any { it.contains(source, path) }

    fun wifi(ctx: Context): Boolean {
        val manager = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Synchronized
    fun pin(ctx: Context, owner: String, source: String, path: String, limit: Long, replace: FolderPin? = null): Boolean {
        if (account(ctx) != owner || !Prefs(ctx).isConfigured() || limit !in FolderPin.limits ||
            !validFolderPath(path) || source.isBlank() || '\u001f' in source) return false
        val old = replace?.let { find(ctx, owner, it.id) ?: return false }
        if (old != null && (old.source != source || old.path != path)) return false
        if (list(ctx, owner).any { it.id != old?.id && it.overlaps(source, path) }) return false
        val pin = FolderPin(UUID.randomUUID().toString(), source, path, limit,
            checked = old?.checked ?: 0L, retained = old?.retained ?: 0)
        val edit = store(ctx, owner).edit().putString(Prefix + pin.id, pin.encode())
        if (old != null) {
            edit.putString(Cache + pin.id, store(ctx, owner).getString(Cache + old.id, null))
            edit.remove(Prefix + old.id).remove(Cache + old.id)
        }
        edit.apply()
        if (old != null) WorkManager.getInstance(ctx).cancelAllWorkByTag(old.id)
        schedule(ctx, owner, pin)
        refresh(ctx, owner, pin.id)
        return true
    }

    @Synchronized
    fun unpin(ctx: Context, owner: String, id: String) {
        if (find(ctx, owner, id) == null) return
        store(ctx, owner).edit().remove(Prefix + id).remove(Cache + id).apply()
        WorkManager.getInstance(ctx).cancelAllWorkByTag(id)
    }

    @Synchronized
    fun suspendAccount(ctx: Context) {
        val owner = account(ctx)
        if (list(ctx, owner).isNotEmpty()) WorkManager.getInstance(ctx).cancelAllWorkByTag(owner)
    }

    @Synchronized
    fun restore(ctx: Context) {
        val owner = account(ctx)
        list(ctx, owner).forEach { schedule(ctx, owner, it) }
    }

    private fun constraints() = Constraints.Builder()
        .setRequiredNetworkType(NetworkType.UNMETERED)
        .setRequiresStorageNotLow(true)
        .build()

    private fun schedule(ctx: Context, owner: String, pin: FolderPin) {
        val job = PeriodicWorkRequestBuilder<OfflineFolderWorker>(1, TimeUnit.HOURS)
            .setInputData(workDataOf(Account to owner, Pin to pin.id))
            .setInitialDelay(1, TimeUnit.HOURS)
            .setConstraints(constraints())
            .addTag(owner).addTag(pin.id).build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(Cycle + pin.id, ExistingPeriodicWorkPolicy.KEEP, job)
    }

    @Synchronized
    fun refresh(ctx: Context, owner: String, id: String) {
        if (find(ctx, owner, id) == null) return
        val job = OneTimeWorkRequestBuilder<OfflineFolderWorker>()
            .setInputData(workDataOf(Account to owner, Pin to id))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .setConstraints(constraints())
            .addTag(owner).addTag(id).addTag(Now + id).build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(Now + id, ExistingWorkPolicy.KEEP, job)
    }

    fun immediate(tags: Set<String>, id: String) = Now + id in tags

    fun cache(ctx: Context, owner: String, pin: FolderPin): JSONObject =
        runCatching { JSONObject(store(ctx, owner).getString(Cache + pin.id, "{}") ?: "{}") }
            .getOrElse { JSONObject() }

    // Only this critical section may replace a cached copy. A cancelled pin cannot
    // publish bytes later, even if the same folder is immediately pinned again.
    @Synchronized
    fun publish(ctx: Context, owner: String, scope: String, pin: FolderPin, path: String, temporary: File) {
        if (find(ctx, owner, pin.id) == null || !pin.contains(pin.source, path)) throw IOException("Pin changed")
        Offline.publish(ctx, scope, pin.source, path, temporary)
    }

    @Synchronized
    fun record(ctx: Context, owner: String, pin: FolderPin, cache: JSONObject? = null) {
        if (find(ctx, owner, pin.id) == null) return
        val edit = store(ctx, owner).edit().putString(Prefix + pin.id, pin.encode())
        if (cache != null) edit.putString(Cache + pin.id, cache.toString())
        edit.apply()
    }
}
