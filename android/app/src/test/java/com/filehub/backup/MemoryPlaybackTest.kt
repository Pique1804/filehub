package com.filehub.backup

import org.junit.Assert.*
import org.junit.Test

class MemoryPlaybackTest {
    private val first = Photo("first", "day/photo", "A", 10L, false)
    private val second = first.copy(source = "B", name = "second")
    private val third = first.copy(path = "day/other")

    @Test fun changingTheTimelineCannotRetargetOrInvalidateAnOpenViewer() {
        val feed = mutableListOf(first, second, third)
        val session = MemoryPlayback.open(feed, second)!!
        assertEquals(1, session.start)
        feed.reverse()
        feed.remove(second)
        feed.clear()
        assertEquals(listOf(first, second, third), session.photos)
        assertSame(second, session.photos[session.start])
        assertNull(MemoryPlayback.open(feed, second))
        assertNull(MemoryPlayback.open(listOf(first), second))
    }

    @Test fun pauseDoesNotChargeHeldOrBackgroundTime() {
        val clock = StoryClock()
        assertEquals(0f, clock.frame(0L))
        assertEquals(.5f, clock.frame(2_500_000_000L))
        clock.pause()
        assertEquals(.5f, clock.frame(90_000_000_000L))
        assertEquals(.9f, clock.frame(92_000_000_000L))
        assertEquals(1f, clock.frame(92_500_000_000L))
        assertEquals(1f, clock.frame(93_000_000_000L))
    }

    @Test fun progressIsIndependentOfRefreshRate() {
        for (hz in listOf(30, 60, 90, 120)) {
            val clock = StoryClock()
            for (f in 0 until 5 * hz) assertTrue(clock.frame(1_000_000_000L * f / hz) < 1f)
            assertEquals(1f, clock.frame(5_000_000_000L))
        }
    }

    @Test fun longSeriesAlwaysIncludesTheActivePhotoAndHasPositiveSegmentWidths() {
        assertTrue(storySegments(0, 0, 10).isEmpty())
        for (n in listOf(1, 4, 12, 13, 182, 200)) {
            for (cap in listOf(0, 1, 7, 12, 50)) {
                for (i in 0 until n) {
                    val range = storySegments(n, i, cap)
                    assertTrue(i in range)
                    assertTrue(range.first >= 0 && range.last < n)
                    assertTrue(range.count() in 1..cap.coerceIn(1, 12))
                }
            }
        }
    }
}
