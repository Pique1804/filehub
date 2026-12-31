package com.filehub.backup

/** Refreshing the timeline must never change the meaning of the index in an open viewer. */
internal class MemoryPlayback private constructor(val photos: List<Photo>, val start: Int) {
    companion object {
        fun open(items: List<Photo>, selected: Photo): MemoryPlayback? {
            val photos = items.toList()
            val start = photos.indexOfFirst { it.source == selected.source && it.path == selected.path }
            return if (start >= 0) MemoryPlayback(photos, start) else null
        }
    }
}

/** Time comes from the monotonic frame clock, independent of system animation speed.
 * Starting a new run forgets its previous timestamp but keeps the elapsed display time. */
internal class StoryClock {
    private var last: Long? = null
    private var elapsed = 0L

    fun pause() { last = null }

    fun frame(nanos: Long): Float {
        val previous = last
        if (previous != null && nanos > previous) {
            elapsed = (elapsed + (nanos - previous)).coerceAtMost(DURATION)
        }
        last = nanos
        return elapsed.toFloat() / DURATION
    }

    private companion object { const val DURATION = 5_000_000_000L }
}

/** Show one group at a time so long days still have readable progress segments. */
internal fun storySegments(size: Int, index: Int, capacity: Int): IntRange {
    if (size <= 0) return IntRange.EMPTY
    val slots = capacity.coerceIn(1, 12)
    val first = index.coerceIn(0, size - 1) / slots * slots
    return first until minOf(first + slots, size)
}
