package com.filehub.backup

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [34])
class MediaStoreSaveTest {
    @After fun reset() { Net.clear() }

    @Test fun mediaStorePublishesAfterSuccessAndCleansOnlyFailedPendingRow() {
        val app = RuntimeEnvironment.getApplication()
        val resolver = shadowOf(app.contentResolver)
        val target = Uri.parse("content://media/external/downloads/42")
        val changes = mutableListOf<String>()
        val fakeProvider = object : ContentProvider() {
            override fun onCreate() = true
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                assertEquals(1, values!!.getAsInteger(MediaStore.Downloads.IS_PENDING))
                changes.add("pending")
                return target
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
                assertEquals(target, uri)
                assertEquals(0, values!!.getAsInteger(MediaStore.Downloads.IS_PENDING))
                changes.add("published")
                return 1
            }
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
                assertEquals(target, uri)
                changes.add("discard pending")
                return 1
            }
            override fun query(uri: Uri, columns: Array<out String>?, selection: String?,
                               args: Array<out String>?, order: String?): Cursor =
                MatrixCursor(arrayOf(MediaStore.Downloads.DISPLAY_NAME)).apply { addRow(arrayOf("test (1).bin")) }
        }
        ShadowContentResolver.registerProviderInternal("media", fakeProvider)
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=fixture; Path=/"))
            assertTrue(Api.login(server.url("/").toString(), "fixture", "fixture", replaceAccount=true))
            server.enqueue(MockResponse().setBody("1234"))
            val output = ByteArrayOutputStream()
            resolver.registerOutputStream(target, output)
            val ok = Downloader.toDevice(app,"disk","test.bin","test.bin")
            assertTrue((ok as DeviceSave.Saved).location.contains("test (1).bin"))
            assertEquals("1234", output.toString())
            assertEquals(listOf("pending","published"), changes)
            server.enqueue(MockResponse().setBody("4567"))
            resolver.registerOutputStream(target, object : OutputStream() {
                override fun write(b: Int) { throw IOException("ENOSPC") }
            })
            assertTrue(Downloader.toDevice(app,"disk","x.bin","x.bin") is DeviceSave.Failed)
            assertEquals(listOf("pending","published","pending","discard pending"), changes)
        }
    }
}
