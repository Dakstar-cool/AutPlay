package app.autplay.application.playback

/** The selected artist stays attached to a library queue, including on guest appearances. */
internal data class ArtistPlayback(val artistId: String, val name: String, val fromCatalog: Boolean) {
    fun source(): String = listOf(PREFIX, if (fromCatalog) "catalog" else "library", artistId, name).joinToString("|")

    companion object {
        private const val PREFIX = "artist-popular"

        fun from(context: ActiveQueueContext, mediaId: String?): ArtistPlayback? {
            val queue = context as? ActiveQueueContext.Loaded ?: return null
            if (mediaId == null || queue.currentEntryId != mediaId || queue.queueType != "LIBRARY") return null
            val parts = queue.sourceContextId?.split('|', limit = 4) ?: return null
            if (parts.size != 4 || parts[0] != PREFIX || parts[1] !in setOf("library", "catalog") ||
                parts[2].isBlank() || parts[3].isBlank()) return null
            return ArtistPlayback(parts[2], parts[3], parts[1] == "catalog")
        }
    }
}
