package com.filehub.backup

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LibraryResponsesTest {
    private val server = MockWebServer()
    private val row = """{"name":"sun.jpg","path":"Album/sun.jpg","source":"disk","size":12}"""
    private val byName = """{"results":[$row]}"""
    private val byText = """{"results":[{"name":"sun.jpg","path":"Album/sun.jpg","source":"disk","excerpt":"sun"}]}"""
    private val visual = Api.VisualPhotoSearch(true, true)

    @Before fun login() {
        server.start()
        server.enqueue(MockResponse().setHeader("Set-Cookie", "fh_session=test; Path=/"))
        assertTrue(Api.login(server.url("/").toString(), "fixture", "fixture", replaceAccount = true))
        server.takeRequest()
    }

    @After fun close() {
        Net.clear()
        server.shutdown()
    }

    private fun ok(body: String) = server.enqueue(MockResponse().setBody(body))
    private fun unavailable() = server.enqueue(MockResponse().setResponseCode(503))

    @Test fun failedOrMalformedListingIsNotAnEmptyTrash() {
        unavailable()
        assertNull(Api.trashList("A"))
        ok("""{"message":"busy"}""")
        assertNull(Api.trashList("A"))
        ok("""{"items":[{"name":"missing id"}]}""")
        assertNull(Api.trashList("A"))
        ok("""{"items":[]}""")
        assertTrue(Api.trashList("A")!!.isEmpty())
    }

    @Test fun trashRequiresAcknowledgementAndPreservesSelection() {
        ok("""{"ok":false}""")
        assertFalse(Api.trashDelete("disk A", "trash id"))
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/trash/delete", request.requestUrl!!.encodedPath)
        assertEquals("disk A", request.requestUrl!!.queryParameter("source"))
        assertEquals("trash id", request.requestUrl!!.queryParameter("id"))
        unavailable()
        assertFalse(Api.trashRestore("disk A", "trash id"))
        ok("""{"ok":true,"path":"folder/file"}""")
        assertTrue(Api.trashRestore("disk A", "trash id"))
        ok("""{"ok":true}""")
        assertTrue(Api.trashEmpty("disk A"))
    }

    @Test fun oneConfirmationMustNeverIssueTwoTrashRequests() {
        server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "0"))
        ok("""{"ok":true}""")
        val requests = server.requestCount
        assertFalse(Api.trashEmpty("disk"))
        assertEquals(requests + 1, server.requestCount)
        assertEquals("/api/trash/empty", server.takeRequest().requestUrl!!.encodedPath)
    }

    @Test fun failedRecentAndMemoryLoadsStayDistinctFromEmptyResponses() {
        unavailable()
        assertNull(Api.recents())
        ok("""{"items":[]}""")
        assertNotNull(Api.recents())
        unavailable()
        assertNull(Api.onThisDay())
        ok("""{"photos":[]}""")
        assertTrue(Api.onThisDay()!!.isEmpty())
        ok("""{"photos":[$row,$row]}""")
        assertEquals(1, Api.onThisDay()!!.size)
    }

    @Test fun closingAnAccountDuringSearchLeavesNoFalseMatchesOrUncaughtErrors() = runBlocking {
        val session = Net.captureSession()!!
        val requests = server.requestCount
        Net.clear()
        assertNull(Api.visualPhotoSearchStatus())
        assertEquals(Api.FileSearchProblem.UNAVAILABLE, Api.searchFiles("sun", false).problem)
        kotlinx.coroutines.withContext(session) {
            assertEquals(Api.PhotoSearchProblem.UNAVAILABLE, Api.searchPhotos("sun", visual).problem)
        }
        assertEquals(requests, server.requestCount)
    }

    @Test fun malformedPhotoResponsesCannotBecomeBrokenViewerItems() = runBlocking {
        val badTime = row.replace("\"size\":12", "\"modTime\":9223372036854775807")
        ok("""{"photos":[$badTime]}""")
        assertNull(Api.onThisDay())
        ok("""{"photos":[{}]}""")
        assertFalse(Api.searchPhotosText("sun").available)
        ok("""{"photos":[{"name":"sun.jpg","path":"Album/sun.jpg","source":null}]}""")
        assertFalse(Api.searchSemantic("sun").available)
    }

    @Test fun eitherFileIndexCanFailIndependently() = runBlocking {
        unavailable()
        ok(byText)
        val content = Api.searchFiles("sun", false)
        assertEquals(Api.FileSearchProblem.NAMES, content.problem)
        assertEquals("sun", content.files.single().excerpt)
        ok(byName)
        unavailable()
        val names = Api.searchFiles("sun", false)
        assertEquals(Api.FileSearchProblem.CONTENT, names.problem)
        assertEquals(12L, names.files.single().size)
        unavailable()
        unavailable()
        assertEquals(Api.FileSearchProblem.UNAVAILABLE, Api.searchFiles("sun", false).problem)
        ok("""{"results":[]}""")
        ok("""{"results":[]}""")
        assertNull(Api.searchFiles("sun", false).problem)
        ok(byName)
        ok(byText)
        val hit = Api.searchFiles("sun", false).files.single()
        assertEquals(12L, hit.size)
        assertEquals("sun", hit.excerpt)
    }

    @Test fun filteredOrLiteralQueryCannotFallBackToUnfilteredResults() = runBlocking {
        // A trailing fixture makes an unexpected fallback fail promptly instead of waiting for a timeout.
        unavailable()
        unavailable()
        unavailable()
        ok(byText)
        assertEquals(Api.FileSearchProblem.UNAVAILABLE, Api.searchFiles("sun", true).problem)
        assertEquals(Api.FileSearchProblem.UNAVAILABLE, Api.searchFiles("архив 2024", false).problem)
        assertEquals(Api.PhotoSearchProblem.UNAVAILABLE, Api.searchPhotos("видео 2023", visual).problem)
        assertEquals(4, server.requestCount)
    }

    @Test fun semanticFallbackRequiresARealResponse() = runBlocking {
        unavailable()
        ok("""{"photos":[$row]}""")
        val partial = Api.searchPhotos("sun", visual)
        assertEquals(Api.PhotoSearchProblem.TEXT, partial.problem)
        assertEquals("sun.jpg", partial.scene!!.photos.single().name)
        assertEquals("/api/search/photos/text", server.takeRequest().requestUrl!!.encodedPath)
        assertEquals("/api/search/semantic", server.takeRequest().requestUrl!!.encodedPath)
        unavailable()
        unavailable()
        assertEquals(Api.PhotoSearchProblem.UNAVAILABLE, Api.searchPhotos("sun", visual).problem)
        ok("""{"photos":[$row]}""")
        unavailable()
        assertEquals(Api.PhotoSearchProblem.SCENE, Api.searchPhotos("sun", visual).problem)
    }

    @Test fun disabledVisualIndexAndServerFiltersSkipSemanticRequests() = runBlocking {
        val disabled = Api.VisualPhotoSearch(false, false)
        unavailable()
        ok("""{"photos":[]}""")
        ok("""{"photos":[$row],"intent":{"type":"image","year":2024}}""")
        ok("""{"photos":[]}""")
        assertEquals(Api.PhotoSearchProblem.UNAVAILABLE, Api.searchPhotos("sun", disabled).problem)
        assertNull(Api.searchPhotos("sun", disabled).problem)
        val filtered = Api.searchPhotos("фото 2024", visual)
        assertNull(filtered.problem)
        assertNull(filtered.scene)
        assertEquals(2024, filtered.text.intent!!.year)
        assertEquals(4, server.requestCount)
    }
}
