package app.autplay.application.library

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class YandexArtistCandidate(val id: String, val name: String, val tracks: List<String>)

internal data class YandexArtistResults(val artists: List<YandexArtistCandidate>, val truncated: Boolean) {
    companion object {
        private val artistId = Regex("[1-9][0-9]{0,16}")
        private val hidden = Regex("""[\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")

        private fun label(value: String, limit: Int): String {
            require(value.isNotBlank() && value.codePointCount(0, value.length) <= limit)
            require(!hidden.containsMatchIn(value))
            return value.trim()
        }

        fun query(name: String): JsonObject {
            val text = label(name, 160)
            require("://" !in text && "//" !in text && !text.startsWith("www.", ignoreCase = true))
            return buildJsonObject { put("name", text) }
        }

        fun decode(root: JsonObject): YandexArtistResults {
            val rows = root.getValue("artists").jsonArray
            require(rows.size <= 10)
            val artists = rows.map { row ->
                val artist = row.jsonObject
                val id = artist.getValue("id").jsonPrimitive
                require(id.isString && artistId.matches(id.content))
                val name = artist.getValue("name").jsonPrimitive
                require(name.isString)
                val examples = artist.getValue("tracks").jsonArray
                require(examples.size in 1..3)
                YandexArtistCandidate(id.content, label(name.content, 160), examples.map { track ->
                    val title = track.jsonPrimitive
                    require(title.isString)
                    label(title.content, 500)
                })
            }
            require(artists.distinctBy { it.id }.size == artists.size)
            val truncated = root.getValue("truncated").jsonPrimitive
            require(!truncated.isString)
            return YandexArtistResults(artists, truncated.boolean)
        }
    }
}
