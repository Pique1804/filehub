package com.filehub.backup

import android.content.Context
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking

/** Start a new uploader with the URL and digest persisted before process death. */
object PhotoRecovery {
    @JvmStatic fun main(args: Array<String>) {
        val file = File(args[0])
        val item = MediaScanner.Item(2, "кадр.1.jpg", file.path, false, file.length(), file.lastModified())
        val ctx = Context()
        val ledger = BackupLedger()
        val digest = hex(MessageDigest.getInstance("SHA-256").digest(file.readBytes()))
        if (args[1].isNotEmpty()) {
            ledger.saved = BackupLedger.Transfer(Net.url(args[1]), args[2].ifEmpty { null })
        }
        try {
            val result = runBlocking {
                ResumableUploader.upload(ctx, Prefs(), item, ledger, "test", {}, { _, _ -> }, {},
                    targetFolder = args[3])
            }
            check(result.path == args[4]) { "Confirmed wrong destination ${result.path}" }
            check(result.size == item.size && result.sha256 == digest) { "Confirmed old bytes" }
            println("PASS photo reads=${ctx.contentResolver.opens}")
        } finally {
            Net.client.dispatcher.executorService.shutdown()
            Net.client.connectionPool.evictAll()
        }
    }
}
