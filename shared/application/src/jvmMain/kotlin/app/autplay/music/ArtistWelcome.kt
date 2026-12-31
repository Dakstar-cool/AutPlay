package app.autplay.application.library

import kotlinx.serialization.json.*

data class ArtistWelcomeStatus(
    val pending: Boolean,
    val requiredCount: Int? = null,
    val importedArtistIds: List<String> = emptyList(),
) {
    companion object {
        const val DEFAULT_REQUIRED_COUNT = 10

        fun decode(root: JsonObject): ArtistWelcomeStatus = ArtistWelcomeStatus(
            pending = root.getValue("pending").jsonPrimitive.boolean,
            requiredCount = root["required_count"]?.jsonPrimitive?.intOrNull
                ?.takeIf { it in 0..DEFAULT_REQUIRED_COUNT },
            importedArtistIds = root["imported_artist_ids"]?.jsonArray
                ?.map { it.jsonPrimitive.content }?.distinct().orEmpty(),
        )
    }
}

data class WelcomeArtist(
    val id: String,
    val name: String,
    val track: String,
    val artistMbid: String? = null,
) {
    companion object {
        fun browse(parent: String?, query: String, seen: List<String>) = buildJsonObject {
            parent?.let { put("parent", it) }
            put("query", query)
            put("seen", JsonArray(seen.map(::JsonPrimitive)))
        }

        fun choices(selected: List<String>, requireMinimum: Boolean) = buildJsonObject {
            put("artists", JsonArray(selected.map(::JsonPrimitive)))
            if (requireMinimum) put("require_minimum", true)
        }

        fun decode(page: JsonObject): List<WelcomeArtist> = page.getValue("artists").jsonArray.map {
            val row = it.jsonObject
            WelcomeArtist(row.getValue("id").jsonPrimitive.content, row.getValue("name").jsonPrimitive.content,
                row.getValue("track").jsonPrimitive.content, row["artist_mbid"]?.jsonPrimitive?.contentOrNull)
        }
    }
}
