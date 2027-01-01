package com.filehub.backup

import android.app.Application
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, application = Application::class, sdk = [28])
class CleanupPolicyTest {
    private val now = 1_700_000_000L
    private val week = 7 * 24 * 60 * 60L

    private fun item(id: Long, favorite: Boolean? = false, dateAdded: Long = now - 2 * week,
        modified: Long = now - 2 * week, album: String = "Camera"): MediaScanner.Item = MediaScanner.Item(
        id, "fixture-$id.jpg", Uri.parse("content://media/external/images/media/$id"), false,
        dateAdded, id * 1024, modified, album, favorite,
    )

    private fun candidate(item: MediaScanner.Item): FreeSpace.Candidate = FreeSpace.Candidate(
        item, BackupLedger.Receipt(item.backupKey, item.size, item.modified, item.name, "a".repeat(64), now),
    )

    @Test fun defaultProtectionKeepsRecentFavoritesAndUnknownFavoriteStatus() {
        val protection = FreeSpace.Protection()
        assertEquals(FreeSpace.Kept.Favorite, protection.keep(item(1, favorite = true), now))
        assertEquals(FreeSpace.Kept.FavoriteUnknown, protection.keep(item(2, favorite = null), now))
        assertEquals(FreeSpace.Kept.Recent, protection.keep(item(3, dateAdded = now - week), now))
        assertEquals(FreeSpace.Kept.Recent, protection.keep(item(4, modified = now - 1), now))
        assertNull(protection.keep(item(5, dateAdded = now - week - 1), now))
        assertNull(protection.copy(favorites = false, recent = false).keep(item(6, favorite = true, modified = now), now))
    }

    @Test fun exactSelectionOmitsKeptAlbumsAndRejectsStaleSelectedKeys() {
        val allowed = candidate(item(1))
        val album = candidate(item(2, album = "Keep"))
        val favorite = candidate(item(3, favorite = true))
        val unselected = candidate(item(4))
        val all = listOf(allowed, album, favorite, unselected)
        val protection = FreeSpace.Protection(albums = setOf("Keep"))
        val review = FreeSpace.Review("fixture-scope", 4, all, true)
        assertEquals(FreeSpace.Kept.Album, protection.keep(album.item, now))
        assertEquals(listOf(allowed, unselected), review.selectable(protection, now))
        assertEquals(listOf(allowed), review.exactSelection(setOf(allowed.receipt.key), protection, now))
        assertTrue(review.exactSelection(setOf(allowed.receipt.key, favorite.receipt.key), protection, now).isEmpty())
        assertTrue(review.exactSelection(setOf(allowed.receipt.key, "unknown"), protection, now).isEmpty())
        assertTrue(review.copy(available = false).exactSelection(setOf(allowed.receipt.key), protection, now).isEmpty())
    }

    @Test fun protectedFirstFiveHundredCannotHideNextEligiblePhoto() {
        val protected = (1L..500L).map { candidate(item(it, favorite = true)) }
        val next = candidate(item(501))
        val pending = FreeSpace.Review("fixture", 501, emptyList(), true, pending = protected + next)
        val options = FreeSpace.Protection()
        val first = pending.appendPage(pending.nextPage(), emptyMap())
        assertTrue(first.selectable(options, now).isEmpty())
        assertEquals(listOf(next), first.nextPage())
        val second = first.appendPage(first.nextPage(), emptyMap())
        assertTrue(second.pending.isEmpty())
        assertEquals(setOf(next.receipt.key), second.selectEligible(emptySet(), options, now))
        val unrestricted = options.copy(favorites = false)
        val all = second.selectEligible(setOf(next.receipt.key), unrestricted, now)
        assertEquals(500, all.size)
        assertTrue(next.receipt.key in all)
        assertTrue(second.exactSelection(second.verified.map { it.receipt.key }.toSet(), unrestricted, now).isEmpty())
    }

    @Test fun failedChecksAdvanceThePageAndNeverBecomeSelectable() {
        val candidates = (1L..501L).map { candidate(item(it)) }
        val pending = FreeSpace.Review("fixture", 501, emptyList(), true, pending = candidates)
        val first = pending.appendPage(emptyList(), mapOf(FreeSpace.Exclusion.RemoteCopyMissing to 500))
        assertEquals(listOf(candidates.last()), first.nextPage())
        assertTrue(first.selectable(FreeSpace.Protection(), now).isEmpty())
    }

    @Test fun manualUploadQueueSupportsUseOnAndroidNine() {
        ManualUploads(RuntimeEnvironment.getApplication()).use { queue ->
            assertTrue(queue.pending("fixture").isEmpty())
        }
    }

    @Test fun retriesFollowCurrentScanAndRevisionWithoutErasingHistory() {
        val ctx = RuntimeEnvironment.getApplication()
        val missing = item(11)
        val active = item(12)
        BackupLedger(ctx).use { ledger ->
            ledger.enqueue("fixture", missing)
            ledger.failed("fixture", missing, "fixture")
            ledger.resetRetries("fixture")
            assertNull(ledger.nextRetry("fixture", emptyList()))
            assertNull(ledger.nextRetry("fixture", listOf(active)))
            assertNull(ledger.nextRetry("fixture", listOf(missing.copy(modified = now))))
            assertNull(ledger.nextRetry("other", listOf(missing)))
            ledger.enqueue("fixture", active)
            ledger.failed("fixture", active, "fixture")
            assertTrue(ledger.nextRetry("fixture", listOf(active))!! > 0L)
            assertEquals(0L, ledger.nextRetry("fixture", listOf(missing, active))!!)
            assertEquals(2, ledger.history("fixture").size)
        }
    }

    private fun prepared(): FreeSpace.Candidate = candidate(item(1).copy(
        generation = 8, volumeVersion = "primary:v1")).copy(independentCopy = BackupCopyState.Confirmed)

    @Test fun quickSelectionRequiresExactGenerationAndSecondCopy() {
        val c = prepared()
        fun matches(current: FreeSpace.Candidate, old: FreeSpace.Candidate = c) =
            QuickCleanup.unchanged(listOf(old), listOf(current), FreeSpace.Protection(), now)
        assertTrue(matches(c))
        assertTrue(!matches(c.copy(item = c.item.copy(generation = 9))))
        assertTrue(!matches(c.copy(item = c.item.copy(volumeVersion = "primary:v2"))))
        assertTrue(!matches(c.copy(item = c.item.copy(favorite = true))))
        assertTrue(!matches(c.copy(receipt = c.receipt.copy(remotePath = "changed"))))
        assertTrue(!matches(c.copy(receipt = c.receipt.copy(sha256 = "b".repeat(64)))))
        assertTrue(!matches(c, c.copy(independentCopy = BackupCopyState.Unknown)))
        assertTrue(!QuickCleanup.unchanged(listOf(c), emptyList(), FreeSpace.Protection(), now))
    }

    @Test fun quickCachePersistsOnlyScopedFreshResults() {
        val ctx = RuntimeEnvironment.getApplication()
        val c = prepared()
        CleanupCache(ctx).use { it.save("one", listOf(c), now) }
        CleanupCache(ctx).use {
            assertEquals(QuickCleanup.stamp(c), it.load("one", now)[c.receipt.key])
            assertTrue(it.load("two", now).isEmpty())
            assertTrue(it.load("one", now - 1).isEmpty())
            assertTrue(it.load("one", now + QuickCleanup.TTL + 1).isEmpty())
            it.forget("one", setOf(c.receipt.key))
            assertTrue(it.load("one", now).isEmpty())
        }
    }
}
