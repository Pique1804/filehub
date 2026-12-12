package com.filehub.backup

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineFolderTest {
    @get:Rule val folder = TemporaryFolder()
    private val pin = FolderPin("test", "HDD", "Travel", FolderPin.DefaultLimit)
    private val source = "Travel/Docs/ticket.pdf"
    private val file get() = folder.root.resolve("ticket.pdf")

    private fun MockWebServer.reply(data: String) = enqueue(MockResponse().setBody(data))

    private fun MockWebServer.list(revision: String, size: Long = 4) {
        reply("""{"source":"HDD","path":"Travel","entries":[{"name":"Docs","isDir":true}]}""")
        reply("""{"source":"HDD","path":"Travel/Docs","entries":[{"name":"ticket.pdf","size":$size,"revision":"$revision","isDir":false}]}""")
    }

    private fun MockWebServer.info(revision: String, contents: String) {
        val hash = MessageDigest.getInstance("SHA-256").digest(contents.toByteArray()).joinToString("") {
            "%02x".format(it.toInt() and 255)
        }
        reply("""{"source":"HDD","path":"$source","size":4,"sha256":"$hash","isDir":false,"revision":"$revision"}""")
    }

    private fun update(
        server: MockWebServer,
        previous: JSONObject = JSONObject(),
        checkCurrent: suspend () -> Unit = {},
    ): FolderSyncResult = runBlocking {
        val engine = OfflineFolderSync(pin, server.url("/").toString().trimEnd('/'),
            OkHttpClient.Builder().readTimeout(3, TimeUnit.SECONDS).build(), checkCurrent)
        engine.sync(
            if (file.isFile) mapOf(source to file) else emptyMap(), previous,
            target = { path -> assertEquals(source, path); file },
            publish = { path, temporary ->
                assertEquals(source, path)
                Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            },
            progress = { _, _ -> },
        )
    }

    @Test fun recursiveUpdateAndExactCacheHitWithNewRevisionAtSameSize() {
        MockWebServer().use { server ->
            server.start()
            server.list("v1")
            server.info("v1", "1234")
            server.reply("1234")
            val first = update(server)
            assertEquals("1234", file.readText())
            assertEquals("1", server.takeRequest().requestUrl!!.queryParameter("revisions"))
            assertEquals("Travel/Docs", server.takeRequest().requestUrl!!.queryParameter("path"))
            assertEquals("1", server.takeRequest().requestUrl!!.queryParameter("hash"))
            assertEquals(source, server.takeRequest().requestUrl!!.queryParameter("path"))

            server.list("v1")
            val second = update(server, first.verified)
            assertEquals(6, server.requestCount)
            server.list("v2")
            server.info("v2", "5678")
            server.reply("5678")
            update(server, second.verified)
            assertEquals("5678", file.readText())
            assertEquals(10, server.requestCount)
        }
    }

    @Test fun legacyServerHashFallbackAndRemovedRemoteRemainOffline() {
        MockWebServer().use { server ->
            server.start()
            file.writeText("1234")
            server.list("")
            server.info("", "1234")
            val result = update(server)
            assertEquals(3, server.requestCount)
            server.reply("""{"source":"HDD","path":"Travel","entries":[]}""")
            assertEquals(1, update(server, result.verified).retained)
            assertEquals("1234", file.readText())
        }
    }

    @Test fun changedAndIncompleteResponsesNeverReplaceLastGoodCopy() {
        MockWebServer().use { server ->
            server.start()
            file.writeText("GOOD")
            for (bad in listOf("FAKE", "AB", "TOOLONG")) {
                server.list("v2")
                server.info("v2", "1234")
                server.reply(bad)
                assertEquals("changed", assertThrows(FolderFailure::class.java) { update(server) }.reason)
                assertEquals("GOOD", file.readText())
                assertEquals(listOf(file), folder.root.listFiles()!!.toList())
            }
            server.list("v2")
            server.info("v3", "1234")
            assertEquals("changed", assertThrows(FolderFailure::class.java) { update(server) }.reason)
            assertEquals("GOOD", file.readText())
        }
    }

    @Test fun entryOutsideSelectedFolderAndUnavailableFolderCannotBeReportedAsSuccess() {
        MockWebServer().use { server ->
            server.start()
            for (name in listOf("..", "nested/ticket", ".filehub-trash")) {
                server.reply("""{"source":"HDD","path":"Travel","entries":[{"name":"$name","isDir":true}]}""")
                assertEquals("access", assertThrows(FolderFailure::class.java) { update(server) }.reason)
            }
            server.enqueue(MockResponse().setResponseCode(403))
            assertEquals("access", assertThrows(FolderFailure::class.java) { update(server) }.reason)
            assertFalse(file.exists())
        }
    }

    @Test fun limitsApplyBeforeAnyDownloadAndIncludeRetainedFiles() {
        MockWebServer().use { server ->
            server.start()
            server.list("v1", pin.limit + 1)
            assertEquals("limit", assertThrows(FolderFailure::class.java) { update(server) }.reason)
            assertEquals(2, server.requestCount)
        }
        val planned = listOf(FolderFile(source, 5, ""))
        assertEquals(1, checkFolderBudget(8, planned, mapOf(source to 4L, "old" to 3L)))
        assertThrows(FolderFailure::class.java) { checkFolderBudget(7, planned, mapOf("old" to 3L)) }
        assertThrows(FolderFailure::class.java) { checkFolderBudget(7, planned, mapOf("old" to Long.MAX_VALUE)) }
    }

    @Test fun stoppingDuringDownloadPreservesEarlierVersion() {
        MockWebServer().use { server ->
            server.start()
            file.writeText("GOOD")
            server.list("v2")
            server.info("v2", "NEXT")
            server.reply("NEXT")
            assertThrows(CancellationException::class.java) {
                update(server) { if (server.requestCount == 4) throw CancellationException() }
            }
            assertEquals("GOOD", file.readText())
        }
    }

    @Test fun profileAndSubtreeBoundaries() {
        assertTrue(pin.contains("HDD", source))
        assertFalse(pin.contains("HDD", "Travel_2/Docs/ticket.pdf"))
        assertFalse(pin.contains("USB", source))
        assertTrue(pin.overlaps("HDD", "Travel"))
        assertTrue(pin.overlaps("HDD", "Travel/Docs"))
        assertTrue(pin.copy(path = "Travel/Docs").overlaps("HDD", "Travel"))
        assertFalse(validFolderPath("Travel/../Docs"))
        assertFalse(validFolderPath("/Travel"))
        assertFalse(validFolderPath("Travel//Docs"))
        assertEquals(pin, FolderPin.decode(pin.id, pin.encode()))
    }
}
