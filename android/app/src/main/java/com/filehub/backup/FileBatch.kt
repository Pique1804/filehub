package com.filehub.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.CoroutineContext

/** Snapshot both the selection and its recipient before opening any dialog or launching IO. */
internal class FileBatch private constructor(
    internal val targets: List<Target>,
    internal val session: CoroutineContext,
) {
    data class Target(val source: String, val path: String, val name: String)
    val size get() = targets.size

    suspend fun execute(operation: (Target) -> Boolean): Int = withContext(Dispatchers.IO + session) {
        targets.count { target ->
            ensureActive()
            operation(target)
        }
    }

    companion object {
        fun captureTargets(targets: List<Target>): FileBatch? {
            if (targets.isEmpty()) return null
            return FileBatch(targets.toList(), Net.captureSession() ?: return null)
        }

        fun capture(source: String, directory: String, entries: List<Entry>): FileBatch? {
            if (entries.isEmpty()) return null
            val session = Net.captureSession() ?: return null
            return FileBatch(entries.map {
                Target(source, if (directory.isEmpty()) it.name else "$directory/${it.name}", it.name)
            }, session)
        }
    }
}
