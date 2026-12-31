package com.filehub.backup

import android.app.Application
import android.content.Context
import androidx.annotation.MainThread
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface DeviceSave {
    data class Saved(val location: String) : DeviceSave
    data class Failed(val reason: String) : DeviceSave
}

internal data class SaveRow(val name: String, val result: DeviceSave?)
internal data class SaveStatus(
    val rows: List<SaveRow> = emptyList(),
    val saved: Int = 0,
    val failed: Int = 0,
    val active: Int = -1,
    val bytes: Long = 0,
    val length: Long = -1,
) {
    val running get() = active >= 0
    val current get() = rows.getOrNull(active)
}

/** Screen changes and backgrounding leave the activity's queue intact. No work is
 * persisted across sign-out or process death. Failed rows keep the original session. */
internal class DeviceDownloads(app: Application) : AndroidViewModel(app) {
    val queue = SaveQueue(app, viewModelScope)
    override fun onCleared() = queue.reset()
}

internal class SaveQueue(private val context: Context, private val scope: CoroutineScope) {
    private data class Work(val batch: FileBatch, val target: FileBatch.Target, var result: DeviceSave? = null)
    private val work = mutableListOf<Work>()
    private val progress = MutableStateFlow(SaveStatus())
    val status = progress.asStateFlow()
    private var worker: Job? = null
    @Volatile private var generation = 0

    @MainThread
    fun submit(batch: FileBatch) {
        if (worker?.isActive != true && work.all { it.result is DeviceSave.Saved }) work.clear()
        val known = work.associateByTo(mutableMapOf()) { it.target.source to it.target.path }
        for (target in batch.targets) {
            val key = target.source to target.path
            val existing = known[key]
            if (existing == null) {
                val item = Work(batch, target)
                known[key] = item
                work.add(item)
            } else if (existing.result is DeviceSave.Failed) {
                // Re-selecting a failed item retries that item only, in its original session.
                existing.result = null
            }
        }
        publish()
        start()
    }

    @MainThread
    fun single(source: String, path: String, name: String) {
        FileBatch.captureTargets(listOf(FileBatch.Target(source, path, name)))?.let(::submit)
    }

    @MainThread
    fun retryFailed() {
        if (worker?.isActive == true) return
        work.filter { it.result is DeviceSave.Failed }.forEach { it.result = null }
        publish()
        start()
    }

    @MainThread
    private fun publish() {
        val rows = work.map { SaveRow(it.target.name, it.result) }
        val saved = rows.count { it.result is DeviceSave.Saved }
        val failed = rows.count { it.result is DeviceSave.Failed }
        progress.update { it.copy(rows = rows, saved = saved, failed = failed) }
    }

    @MainThread
    private fun start() {
        if (worker?.isActive == true || work.none { it.result == null }) return
        val epoch = generation
        worker = scope.launch {
            try {
                while (epoch == generation) {
                    ensureActive()
                    val index = work.indexOfFirst { it.result == null }
                    if (index < 0) break
                    val item = work[index]
                    progress.update { it.copy(active = index, bytes = 0, length = -1) }
                    val result = withContext(Dispatchers.IO + item.batch.session) {
                        val target = item.target
                        Downloader.toDevice(context, target.source, target.path, target.name) { sent, total ->
                            ensureActive()
                            progress.update { old ->
                                if (old.active == index && epoch == generation) old.copy(bytes = sent, length = total)
                                else old
                            }
                        }
                    }
                    if (epoch != generation) break
                    item.result = result
                    publish()
                }
            } finally {
                if (epoch == generation) progress.update { it.copy(active = -1, bytes = 0, length = -1) }
            }
        }
    }

    @MainThread
    fun dismiss() {
        if (worker?.isActive != true) reset()
    }

    @MainThread
    fun reset() {
        generation++
        worker?.cancel()
        worker = null
        work.clear()
        progress.value = SaveStatus()
    }
}
