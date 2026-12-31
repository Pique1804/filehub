package com.filehub.backup

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

object Downloader {
    private class IncompleteDownload : IOException()

    private fun copy(body: ResponseBody, out: OutputStream, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val total = body.contentLength()
        var count = 0L
        var last = 0L
        progress(0, total)
        body.byteStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                count += n
                val now = System.nanoTime()
                if (now - last >= 100_000_000L) {
                    progress(count, total)
                    last = now
                }
            }
        }
        if (total >= 0 && count != total) throw IncompleteDownload()
        out.flush()
        progress(count, total)
    }

    private fun noSpace(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(12).any {
            it is android.system.ErrnoException && it.errno == android.system.OsConstants.ENOSPC ||
                it.message.orEmpty().contains("ENOSPC", ignoreCase = true) ||
                it.message.orEmpty().contains("no space left", ignoreCase = true)
        }

    internal fun toDevice(
        ctx: Context, source: String, path: String, name: String,
        progress: (Long, Long) -> Unit = { _, _ -> },
    ): DeviceSave {
        val text = ctx.appResources()
        fun failed(id: Int) = DeviceSave.Failed(text.getString(id))
        return try {
            Net.client.newCall(Request.Builder().url(Api.downloadUrl(source, path)).build()).execute().use { resp ->
                if (resp.code == 206) throw IncompleteDownload()
                if (!resp.isSuccessful) return DeviceSave.Failed(text.getString(R.string.transfer_ui_download_http_error, resp.code))
                if (resp.code != 200) return failed(R.string.transfer_ui_empty_response)
                val body = resp.body ?: return failed(R.string.transfer_ui_empty_response)
                val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                if (safeName.isBlank() || safeName == "." || safeName == "..") return failed(R.string.transfer_ui_download_create_failed)
                if (Build.VERSION.SDK_INT >= 29) {
                    val resolver = ctx.contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }) ?: return failed(R.string.transfer_ui_download_create_failed)
                    try {
                        val out = resolver.openOutputStream(uri) ?: throw IOException()
                        out.use { copy(body, it, progress) }
                        check(resolver.update(uri, ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }, null, null) > 0)
                    } catch (e: Exception) {
                        runCatching { resolver.delete(uri, null, null) }
                        throw e
                    }
                    // MediaStore may have renamed a duplicate. A successful publish stays
                    // successful even if the device does not allow reading the final name.
                    val actual = runCatching {
                        resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }
                    }.getOrNull()
                    DeviceSave.Saved(text.getString(R.string.transfer_ui_download_saved_downloads, actual ?: safeName))
                } else {
                    val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                        ?: return failed(R.string.transfer_ui_download_no_folder)
                    val out = File.createTempFile("filehub-", "-$safeName", dir)
                    try {
                        FileOutputStream(out).use { copy(body, it, progress); it.fd.sync() }
                    } catch (e: Exception) {
                        out.delete()
                        throw e
                    }
                    DeviceSave.Saved(text.getString(R.string.transfer_ui_download_saved_path, out.absolutePath))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            when {
                noSpace(e) -> failed(R.string.save_no_space)
                e is IncompleteDownload || e is java.io.EOFException || e is java.net.ProtocolException ->
                    failed(R.string.transfer_ui_download_incomplete)
                else -> failed(R.string.transfer_ui_download_failed)
            }
        }
    }

    fun cacheFile(ctx: Context,source: String,path: String,name: String):Uri?=try {
        val id=MessageDigest.getInstance("SHA-256").digest((Prefs(ctx).accountScope()+"|"+source+"|"+path).toByteArray()).joinToString(""){"%02x".format(it)}
        val dir=File(ctx.cacheDir,"open/$id").apply {mkdirs()}
        val destination=File(dir,name.substringAfterLast('/').substringAfterLast('\\'))
        val staged=File.createTempFile(".download-",".tmp",dir)
        try{
            Net.client.newCall(Request.Builder().url(Api.downloadUrl(source,path)).build()).execute().use {resp->
                if(!resp.isSuccessful)throw IOException("HTTP ${resp.code}")
                FileOutputStream(staged).use {copy(resp.body ?: throw IOException("Пустой ответ"),it);it.fd.sync()}
            }
            if(!staged.renameTo(destination))throw IOException("Не удалось сохранить файл")
        }finally{staged.delete()}
        FileProvider.getUriForFile(ctx,"${ctx.packageName}.fileprovider",destination)
    }catch(e: Exception){null}
}
