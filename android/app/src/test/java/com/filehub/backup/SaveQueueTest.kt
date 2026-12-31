package com.filehub.backup

import android.app.Application
import android.content.ContextWrapper
import android.os.Looper
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SaveQueueTest {
    @After fun reset() { Net.clear() }

    private fun login(server: MockWebServer) {
        server.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=fixture; Path=/"))
        assertTrue(Api.login(server.url("/").toString(), "fixture", "fixture-password", replaceAccount = true))
        server.takeRequest()
    }

    private fun context(dir: File, full: Boolean = false) = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getExternalFilesDir(type: String?): File {
            if (full) throw IOException("ENOSPC")
            return dir
        }
    }

    private fun folder(): File = File(RuntimeEnvironment.getApplication().cacheDir, "save-" + System.nanoTime()).apply { mkdirs() }
    private suspend fun SaveQueue.finished(size: Int) = withTimeout(12_000) {
        status.first { it.rows.size == size && it.saved + it.failed == size && !it.running }
    }

    @Test fun oneOfThreeFailsAndRetryTouchesOnlyThatFile() = runBlocking {
        val dir = folder()
        val queue = SaveQueue(context(dir), this)
        MockWebServer().use { server ->
            server.start()
            login(server)
            val files = listOf("a.bin","b.bin","c.bin").map { Entry(it, false, 4, 0) }
            val batch = FileBatch.capture("disk","synthetic",files)!!
            server.enqueue(MockResponse().setBody("1111"))
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After","60"))
            server.enqueue(MockResponse().setBody("3333"))
            queue.submit(batch)
            val first = queue.finished(3)
            assertEquals(2, first.saved)
            assertEquals(1, first.failed)
            assertTrue(first.rows[1].result is DeviceSave.Failed)
            assertTrue(first.rows.filter { it.result is DeviceSave.Saved }.all {
                (it.result as DeviceSave.Saved).location.contains(dir.absolutePath)
            })
            assertEquals(setOf("1111","3333"), dir.listFiles().orEmpty().map { it.readText() }.toSet())
            val before = dir.listFiles().orEmpty().map { it.absolutePath }
            val paths = (1..3).map { server.takeRequest().path }
            assertEquals(4, server.requestCount)
            server.enqueue(MockResponse().setBody("2222"))
            queue.retryFailed()
            val retried = queue.finished(3)
            assertEquals(3, retried.saved)
            assertEquals(0, retried.failed)
            assertEquals(paths[1], server.takeRequest().path)
            assertEquals(5, server.requestCount)
            assertEquals(3, dir.listFiles().orEmpty().size)
            assertTrue(before.all { File(it).exists() })
            queue.retryFailed()
            assertEquals(5, server.requestCount)
            println("FILEHUB_QUEUE selected=3 saved=2 failed=1 retry_requests=1 final_saved=3")
        }
    }

    @Test fun repeatedSelectionDeduplicatesBySourceAndPathAndRetriesOnlySelectedFailure() = runBlocking {
        val dir = folder()
        val queue = SaveQueue(context(dir), this)
        MockWebServer().use { server ->
            server.start()
            login(server)
            val targets = listOf(
                FileBatch.Target("first", "a", "a"),
                FileBatch.Target("first", "a", "a-renamed"),
                FileBatch.Target("second", "a", "a"),
            )
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(503))
            queue.submit(FileBatch.captureTargets(targets)!!)
            assertEquals(2, queue.finished(2).failed)
            assertEquals("first", server.takeRequest().requestUrl!!.queryParameter("source"))
            assertEquals("second", server.takeRequest().requestUrl!!.queryParameter("source"))
            server.enqueue(MockResponse().setBody("second"))
            queue.single("second", "a", "a")
            val result = queue.finished(2)
            assertEquals(1, result.saved)
            assertEquals(1, result.failed)
            assertEquals("second", server.takeRequest().requestUrl!!.queryParameter("source"))
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun interruptedResponseAndDiskFullDoNotPublishSuccess() {
        val dir = folder()
        MockWebServer().use { server ->
            server.start()
            login(server)
            server.enqueue(MockResponse().setBody("1234"))
            val full = Downloader.toDevice(context(dir, true), "disk", "a", "a")
            assertEquals(DeviceSave.Failed(context(dir).appResources().getString(R.string.save_no_space)), full)
            server.enqueue(MockResponse().setBody("b".repeat(262144)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            assertTrue(Downloader.toDevice(context(dir), "disk", "b", "b") is DeviceSave.Failed)
            server.enqueue(MockResponse().setResponseCode(206).setBody("part"))
            assertTrue(Downloader.toDevice(context(dir), "disk", "c","c") is DeviceSave.Failed)
            assertEquals(0, dir.listFiles().orEmpty().size)
        }
    }

    @Test fun galleryQueueContinuesWithoutCollectorsAndReportsProgress() = runBlocking {
        val dir = folder()
        val queue = SaveQueue(context(dir), this)
        MockWebServer().use { server ->
            server.start()
            login(server)
            server.enqueue(MockResponse().setBody("z".repeat(192 * 1024)).throttleBody(32768, 80, TimeUnit.MILLISECONDS))
            server.enqueue(MockResponse().setChunkedBody("fixture", 3))
            val photos = listOf("photo.jpg", "second.jpg").map { FileBatch.Target("photos", "album/" + it, it) }
            queue.submit(FileBatch.captureTargets(photos)!!)
            val intermediate = withTimeout(5_000) { queue.status.first { it.bytes in 1 until it.length && it.running } }
            assertEquals("photo.jpg", intermediate.current?.name)
            delay(600) // No screen collecting the state while the operation finishes.
            val done = queue.finished(2)
            assertEquals(2, done.saved)
            assertEquals(2, dir.listFiles().orEmpty().size)
            queue.dismiss()
            assertTrue(queue.status.value.rows.isEmpty())
        }
    }

    @Test fun resettingAQueueDiscardsPartialDataAndDoesNotStartLaterRows() = runBlocking {
        val dir = folder()
        val queue = SaveQueue(context(dir), this)
        MockWebServer().use { server ->
            server.start()
            login(server)
            server.enqueue(MockResponse().setBody("q".repeat(256 * 1024)).throttleBody(32768, 80, TimeUnit.MILLISECONDS))
            val files = listOf("first", "second").map { FileBatch.Target("files", it, it) }
            queue.submit(FileBatch.captureTargets(files)!!)
            withTimeout(5_000) { queue.status.first { it.bytes in 1 until it.length && it.running } }
            queue.reset()
            assertTrue(queue.status.value.rows.isEmpty())
            withTimeout(5_000) { while (!dir.listFiles().isNullOrEmpty()) delay(40) }
            assertEquals(2, server.requestCount)
            assertEquals(SaveStatus(), queue.status.value)
        }
    }

    @Test fun stoppedActivityResumesWithTheSameCompletedQueue() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val main = shadowOf(Looper.getMainLooper())
        val queue = ViewModelProvider(controller.get())[DeviceDownloads::class.java].queue
        MockWebServer().use { server ->
            server.start()
            login(server)
            server.enqueue(MockResponse().setBody("sample").setBodyDelay(500, TimeUnit.MILLISECONDS))
            queue.single("disk", "selected/test.bin", "test.bin")
            main.idle()
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            controller.pause().stop()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            while (queue.status.value.saved == 0 && System.nanoTime() < deadline) {
                main.idle()
                Thread.sleep(20)
            }
            assertEquals(1, queue.status.value.saved)
            controller.restart().start().resume().visible()
            val restored = ViewModelProvider(controller.get())[DeviceDownloads::class.java].queue
            assertSame(queue, restored)
            assertEquals(1, restored.status.value.saved)
            assertEquals(0, restored.status.value.failed)
            assertEquals(2, server.requestCount)
        }
        controller.pause().stop().destroy()
        assertTrue(queue.status.value.rows.isEmpty())
    }

    @Test fun retryCannotUseAnotherAccountAfterSessionChange() = runBlocking {
        val dir = folder()
        val queue = SaveQueue(context(dir), this)
        MockWebServer().use { server ->
            server.start()
            login(server)
            server.enqueue(MockResponse().setResponseCode(503))
            queue.single("disk", "path", "name")
            assertEquals(1, queue.finished(1).failed)
            Net.clear()
            login(server)
            server.enqueue(MockResponse().setBody("wrong"))
            queue.retryFailed()
            assertEquals(1, queue.finished(1).failed)
            assertEquals(3, server.requestCount)
            assertEquals(0, dir.listFiles().orEmpty().size)
        }
    }
}
