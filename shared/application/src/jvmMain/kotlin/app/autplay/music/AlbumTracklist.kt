package app.autplay.application.server

import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.util.UUID

data class AlbumEditionChoice(val source: String, val id: String, val label: String)
data class AlbumPosition(val position: String, val disc: Int?, val title: String, val artist: String?,
    val durationMs: Long?, val recording: String?, val inVault: Boolean?, val recordingMbid: String? = null)
data class AlbumTracklist(val edition: AlbumEditionChoice?, val tracks: List<AlbumPosition>,
    val choices: List<AlbumEditionChoice> = emptyList())

private val discogsIdPattern = Regex("""(?:https://(?:www\.)?discogs\.com/(?:[a-z]{2}/)?release/)?([1-9][0-9]{0,15})(?:-[^/\s?#]*)?/?""")
fun discogsReleaseId(input: String): String? = discogsIdPattern.matchEntire(input.trim())?.groupValues?.get(1)

fun decodeAlbumTracklist(root: JsonObject): AlbumTracklist {
    fun JsonObject.text(key: String) = this[key]?.jsonPrimitive?.contentOrNull
    fun edition(row: JsonObject): AlbumEditionChoice {
        val source = requireNotNull(row.text("source"))
        val id = requireNotNull(row.text("id"))
        require(when (source) {
            "discogs" -> id.matches(Regex("[1-9][0-9]{0,15}"))
            "musicbrainz" -> runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
            else -> false
        })
        return AlbumEditionChoice(source, id, row.text("label").orEmpty())
    }
    root["choices"]?.let { choices ->
        require(choices.jsonArray.size <= 25)
        return AlbumTracklist(null, emptyList(), choices.jsonArray.map { edition(it.jsonObject) })
    }
    val rows = root.getValue("tracks").jsonArray
    require(rows.size in 1..5000)
    return AlbumTracklist(edition(root), rows.map { item ->
        val row = item.jsonObject
        AlbumPosition(row.text("position").orEmpty(), row["disc"]?.jsonPrimitive?.intOrNull,
            requireNotNull(row.text("title")), row.text("artist"), row["duration_ms"]?.jsonPrimitive?.longOrNull,
            row.text("recording"), row["in_vault"]?.jsonPrimitive?.booleanOrNull, row.text("mbid"))
    })
}

/** Cache only within the current account. Provider IDs survive changes to the display label. */
fun albumTracklistKey(mbid: String?, discogsId: String?, title: String?, artist: String?, year: String?): String {
    val parts = when {
        discogsId != null -> listOf("discogs", discogsId)
        mbid != null -> listOf("musicbrainz", mbid)
        else -> listOf("lookup", title, artist, year)
    }
    val encoded = JsonArray(parts.map { it?.let(::JsonPrimitive) ?: JsonNull }).toString()
    return MessageDigest.getInstance("SHA-256").digest(encoded.encodeToByteArray()).joinToString("") { "%02x".format(it) }
}

const val CATALOG_PAGE_FRESH_MS = 3_600_000L
data class SavedCatalogDocument(val document: JsonObject, val savedAt: Long)

suspend fun readAlbumTracklist(
    saved: SavedCatalogDocument?, force: Boolean, now: Long,
    show: (AlbumTracklist) -> Unit,
    fetch: suspend () -> JsonObject,
    store: suspend (JsonObject) -> Unit,
) {
    val cached = saved?.let { runCatching { decodeAlbumTracklist(it.document) }.getOrNull() }
    if (cached != null) {
        show(cached)
        val lifetime = if (cached.tracks.isEmpty()) 60_000L else CATALOG_PAGE_FRESH_MS
        if (!force && now - saved.savedAt in 0 until lifetime) return
    }
    val document = fetch()
    val page = decodeAlbumTracklist(document)
    try {
        store(document)
    } finally {
        show(page)
    }
}
