package com.filehub.backup

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class FileBatchTest {
    @After fun reset() { Net.clear() }

    private fun login(server: MockWebServer) {
        server.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=test; Path=/"))
        assertTrue(Api.login(server.url("/").toString(), "fixture", "fixture-password", replaceAccount = true))
        server.takeRequest(5, TimeUnit.SECONDS)!!
    }

    @Test fun delayedFirstDeleteDoesNotRetargetSecondAfterBackNavigation() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            login(server)
            val entries = mutableListOf(Entry("a.jpg", false, 1, 0), Entry("b.jpg", false, 2, 0))
            val batch = FileBatch.capture("disk", "selected", entries)!!
            val operation = async(Dispatchers.IO) { batch.execute { Api.delete(it.source, it.path) } }
            val first = server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!
            assertEquals("selected/a.jpg", first.queryParameter("path"))
            // Replace the visible listing with a different folder containing a namesake.
            entries.clear()
            entries.add(Entry("b.jpg", false, 5, 0))
            entries.add(Entry("unrelated", true, 0, 0))
            server.enqueue(MockResponse().setResponseCode(200))
            server.enqueue(MockResponse().setResponseCode(200))
            val second = server.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!
            assertEquals("disk", second.queryParameter("source"))
            assertEquals("selected/b.jpg", second.queryParameter("path"))
            assertEquals(2, operation.await())
        }
    }

    @Test fun anOldBatchCannotWriteThroughTheNewLogin() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            login(server)
            val batch = FileBatch.capture("disk", "", listOf(Entry("a.jpg", false, 1, 0)))!!
            login(server)
            server.enqueue(MockResponse().setResponseCode(200))
            assertEquals(0, batch.execute { Api.delete(it.source, it.path) })
            assertEquals(2, server.requestCount)
        }
    }
}
