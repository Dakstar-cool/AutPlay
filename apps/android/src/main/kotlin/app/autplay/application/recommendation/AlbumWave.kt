package app.autplay.application.recommendation

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class AlbumWave(
    val title: String,
    val artist: String?,
) {
    internal fun encode(): String {
        val document = buildJsonObject {
            put("title", title.take(256))
            put("artist", artist?.take(256))
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(document.toString().encodeToByteArray())
    }

    companion object {
        internal fun decode(value: String): AlbumWave? = runCatching {
            val root = Json.parseToJsonElement(Base64.getUrlDecoder().decode(value).decodeToString()).jsonObject
            fun read(key: String) = root[key]?.jsonPrimitive?.contentOrNull
            AlbumWave(read("title")?.takeIf { it.isNotBlank() } ?: return null, read("artist"))
        }.getOrNull()
    }
}
