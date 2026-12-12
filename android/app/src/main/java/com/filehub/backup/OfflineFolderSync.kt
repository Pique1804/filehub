package com.filehub.backup

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.DigestInputStream
import java.security.MessageDigest

internal const val FolderMaxEntries = 1000
private const val Reserve = 64L * 1024 * 1024
private const val MaxJson = 4L * 1024 * 1024
private const val MaxDepth = 48

internal class FolderFailure(val reason: String) : IOException(reason)
internal data class FolderFile(val path: String, val size: Long, val revision: String)
internal data class FolderSyncResult(val verified: JSONObject, val retained: Int)

private fun validName(name: String): Boolean = name.isNotEmpty() && name != "." && name != ".." &&
    !name.startsWith(".filehub-") && name.none { it == '/' || it == '\\' || it.code < 32 }

internal fun validFolderPath(path: String) = path.length <= 4096 && path.split('/').all(::validName)

/** Count stale offline copies towards the budget too. A server rename or deletion
 * must never discard someone's downloaded documents or grow the cache unboundedly. */
internal fun checkFolderBudget(limit: Long, files: List<FolderFile>, saved: Map<String, Long>): Int {
    val existing = saved.toMutableMap()
    var remaining = limit
    fun consume(bytes: Long) {
        if (bytes < 0 || bytes > remaining) throw FolderFailure("limit")
        remaining -= bytes
    }
    for (file in files) {
        consume(file.size)
        existing.remove(file.path)
    }
    for (bytes in existing.values) consume(bytes)
    return existing.size
}

/** Read-only server traversal. Validate the full plan before downloading anything.
 * All paths come from single child names below the explicitly selected folder. */
internal class OfflineFolderSync(
    private val pin: FolderPin,
    private val base: String,
    client: OkHttpClient,
    private val checkCurrent: suspend () -> Unit,
) {
    private val client = client.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private suspend fun <T> request(api: String, path: String, read: suspend (ResponseBody) -> T): T = coroutineScope {
        checkCurrent()
        val source = URLEncoder.encode(pin.source, "UTF-8")
        val item = URLEncoder.encode(path, "UTF-8")
        val query = when (api) {
            "info" -> "&hash=1"
            "list" -> "&revisions=1"
            else -> ""
        }
        val call = client.newCall(Request.Builder().url("$base/api/$api?source=$source&path=$item$query").build())
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try {
            call.execute().use { response ->
                when (response.code) {
                    200 -> read(response.body ?: throw IOException("Missing response"))
                    401, 403, 404 -> throw FolderFailure("access")
                    else -> throw IOException("HTTP " + response.code)
                }
            }
        } finally {
            cancellation.cancel()
        }
    }

    private suspend fun json(api: String, path: String): JSONObject = request(api, path) { body ->
        if (body.contentLength() > MaxJson || body.source().request(MaxJson + 1)) throw FolderFailure("large")
        val data = JSONObject(body.string())
        if (data.getString("source") != pin.source || data.getString("path") != path) throw FolderFailure("changed")
        data
    }

    private suspend fun scan(): List<FolderFile> {
        if (!validFolderPath(pin.path)) throw FolderFailure("access")
        val folders = ArrayDeque<Pair<String, Int>>()
        folders.add(pin.path to 0)
        val files = mutableListOf<FolderFile>()
        val seen = mutableSetOf<String>()
        while (folders.isNotEmpty()) {
            val (dir, depth) = folders.removeFirst()
            val entries = json("list", dir).getJSONArray("entries")
            if (entries.length() > FolderMaxEntries - seen.size) throw FolderFailure("large")
            for (index in 0 until entries.length()) {
                val entry = entries.getJSONObject(index)
                val name = entry.getString("name")
                if (!validName(name)) throw FolderFailure("access")
                val path = "$dir/$name"
                if (!seen.add(path)) throw FolderFailure("changed")
                if (path.length > 4096 || depth >= MaxDepth) throw FolderFailure("large")
                if (entry.getBoolean("isDir")) folders.addLast(path to depth + 1)
                else files.add(FolderFile(path, entry.getLong("size"), entry.optString("revision")))
            }
        }
        return files
    }

    private suspend fun remoteHash(file: FolderFile): String {
        val info = json("info", file.path)
        val sha = info.optString("sha256")
        if (info.getBoolean("isDir") || info.getLong("size") != file.size ||
            file.revision.isNotBlank() && info.optString("revision") != file.revision ||
            !sha.matches(Regex("[a-f0-9]{64}"))) throw FolderFailure("changed")
        return sha
    }

    private suspend fun download(file: FolderFile, expected: String, temporary: File) {
        if (temporary.parentFile!!.usableSpace < file.size + Reserve) throw FolderFailure("space")
        val digest = MessageDigest.getInstance("SHA-256")
        request("download", file.path) { body ->
            val total = body.contentLength()
            if (total >= 0 && total != file.size) throw FolderFailure("changed")
            FileOutputStream(temporary).use { output ->
                DigestInputStream(body.byteStream(), digest).use { input ->
                    copyOfflineDownload(input, output, file.size) { received ->
                        if (received > file.size) throw FolderFailure("changed")
                        checkCurrent()
                    }
                }
                output.fd.sync()
            }
        }
        if (digest.digest().hexDigest() != expected) throw FolderFailure("changed")
    }

    private suspend fun localHash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                checkCurrent()
            }
        }
        return digest.digest().hexDigest()
    }

    private fun ByteArray.hexDigest() = joinToString("") { "%02x".format(it.toInt() and 255) }

    suspend fun sync(
        saved: Map<String, File>,
        previous: JSONObject,
        target: (String) -> File,
        publish: (String, File) -> Unit,
        progress: suspend (Int, Int) -> Unit,
    ): FolderSyncResult {
        val files = scan()
        val retained = checkFolderBudget(pin.limit, files, saved.mapValues { it.value.length() })
        val verified = JSONObject()
        for ((index, file) in files.withIndex()) {
            checkCurrent()
            val local = saved[file.path]?.takeIf { it.isFile && it.length() == file.size }
            val key = Offline.digest(file.path)
            val stamp = previous.optJSONObject(key)
            // The token is only a fast path for a previously checked private copy.
            // Older servers omit it and require a hash comparison on every refresh.
            val same = local != null && stamp != null && file.revision.isNotBlank() &&
                stamp.optString("revision") == file.revision && stamp.optLong("mtime") == local.lastModified()
            if (!same) {
                val sha = remoteHash(file)
                if (local == null || localHash(local) != sha) {
                    progress(index, files.size)
                    val destination = target(file.path)
                    destination.parentFile!!.mkdirs()
                    val temporary = destination.resolveSibling(destination.name + ".folder.part")
                    try {
                        download(file, sha, temporary)
                        checkCurrent()
                        publish(file.path, temporary)
                    } finally {
                        temporary.delete() // Private staging only, never a saved copy.
                    }
                }
            }
            val destination = target(file.path)
            if (!destination.isFile || destination.length() != file.size) throw FolderFailure("changed")
            verified.put(key, JSONObject().put("revision", file.revision).put("mtime", destination.lastModified()))
        }
        checkCurrent()
        return FolderSyncResult(verified, retained)
    }
}
