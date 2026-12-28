package app.autplay.playback

/** Entry IDs distinguish a manually queued copy from an automated copy of the same song. */
internal object ArtistQueueOrder {
    fun upcoming(order: List<String>, current: String, repeatAll: Boolean): List<String> {
        val index = order.indexOf(current)
        if (index < 0) return emptyList()
        val tail = order.subList(index + 1, order.size)
        // ONE and ONCE must not hide the rest of the queue. ALL wraps exactly once.
        return if (repeatAll) tail + order.subList(0, index) else tail
    }

    fun shuffled(entries: List<String>, first: Int, next: (Int) -> Int): List<String> {
        var index = first
        return List(entries.size) {
            val id = entries[index]
            index = next(index)
            id
        }
    }

    /** A seed generates a different permutation at a different length. Remap the surviving IDs. */
    fun afterRemoval(original: List<String>, shuffled: List<String>, retained: List<String>): IntArray? {
        val positions = retained.withIndex().associate { it.value to it.index }
        if (original.filter { it in positions } != retained) return null
        return shuffled.mapNotNull(positions::get).toIntArray().takeIf { it.size == retained.size }
    }
}
