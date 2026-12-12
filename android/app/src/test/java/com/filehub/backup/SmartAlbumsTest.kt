package com.filehub.backup

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SmartAlbumsTest {
    @After fun clearSession() { Net.clear() }

    @Test fun requiresRulesAndValidDateRangeBeforeSave() {
        val empty = SmartRule(name = "Trip")
        assertFalse(empty.canSave)
        assertFalse(empty.copy(query = "   ").canPreview)
        assertTrue(empty.copy(query = "Beach").canSave)
        assertTrue(empty.copy(from = "2024-02-29", to = "2024-02-29").canSave)
        assertFalse(empty.copy(from = "2024-02-29", to = "2024-02-28").canSave)
        assertFalse(empty.copy(to = "2025-02-29").canPreview)
        assertFalse(empty.copy(kind = "invalid").canPreview)
        val unnamed = SmartRule(kind = "video")
        assertTrue(unnamed.canPreview)
        assertFalse(unnamed.canSave)
    }

    @Test fun locationIsOptionalButAlwaysCompleteAndBounded() {
        val base = SmartRule(id = 3, name = "Here", query = " DSC ", lat = 0.0, lon = 17.0, radius = "0,1")
        assertTrue(base.canSave)
        assertTrue(base.copy(radius = "20000").canSave)
        assertFalse(base.copy(radius = "NaN").canSave)
        assertFalse(base.copy(radius = "0.099").canSave)
        assertFalse(base.copy(lon = null).canSave)
        assertFalse(base.copy(lat = 91.0).canSave)
        val roundtrip = SmartRule.parse(base.json())
        assertEquals("DSC", roundtrip.query)
        assertEquals(3L, roundtrip.id)
        assertEquals("0.1", roundtrip.radius)
        val cleared = base.copy(lat = null, lon = null).json()
        assertFalse(cleared.has("lat"))
        assertFalse(cleared.has("radiusKm"))
    }

    @Test fun profileRequestDoesNotAcquireTheNextAccount() {
        val a = MockWebServer()
        val b = MockWebServer()
        a.start()
        b.start()
        try {
            a.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=a; Path=/"))
            b.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=b; Path=/"))
            b.enqueue(MockResponse().setBody("{}"))
            assertTrue(Api.login(a.url("/").toString(), "first", "test", replaceAccount = true))
            val session = checkNotNull(Net.captureProfileSession())
            assertTrue(Api.login(b.url("/").toString(), "second", "test", replaceAccount = true))
            assertThrows(IOException::class.java) {
                runBlocking {
                    withContext(session) { profileRequest("/api/devices/report", JSONObject().put("id", "sample-id")) }
                }
            }
            assertEquals(1, a.requestCount)
            assertEquals(1, b.requestCount)
        } finally {
            a.shutdown()
            b.shutdown()
        }
    }

    @Test fun previewPaginationSaveAndDeleteUseThePrivateRuleEndpoints() {
        val mock = MockWebServer()
        mock.start()
        try {
            mock.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=a; Path=/"))
            assertTrue(Api.login(mock.url("/").toString(), "sample", "test", replaceAccount = true))
            mock.takeRequest()
            val photo = """{"name":"a.jpg","path":"Album/a.jpg","source":"disk","modTime":100}"""
            mock.enqueue(MockResponse().setBody("""{"count":23,"photos":[$photo]}"""))
            mock.enqueue(MockResponse().setBody("""{"id":7}"""))
            mock.enqueue(MockResponse().setBody("""{"count":241,"photos":[$photo],"hasMore":false}"""))
            mock.enqueue(MockResponse().setBody("""{"ok":true}"""))
            val rule = SmartRule(name = "Example", kind = "photo")
            runBlocking {
                val preview = SmartAlbums.preview(rule)
                assertEquals(23, preview.total)
                assertEquals("a.jpg", preview.photos.single().name)
                val id = SmartAlbums.save(rule)
                assertEquals(7L, id)
                assertFalse(SmartAlbums.photos(id, 240).more)
                SmartAlbums.delete(id)
            }
            assertEquals("/api/smart-albums/preview", mock.takeRequest().path)
            val save = mock.takeRequest()
            assertEquals("/api/smart-albums/save", save.path)
            assertEquals("photo", JSONObject(save.body.readUtf8()).getString("kind"))
            assertEquals("/api/smart-albums/photos?id=7&offset=240&limit=240", mock.takeRequest().path)
            assertEquals("/api/smart-albums/delete", mock.takeRequest().path)
        } finally { mock.shutdown() }
    }
}
