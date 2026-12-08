package app.autplay.application.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal data class RemotePlaylistPosition(val key: String, val version: Long) {
    fun encode(): String = buildJsonObject {
        put("position_key", key)
        put("server_row_version", version)
    }.toString()

    companion object {
        fun decode(payload: String?, version: Long? = null): RemotePlaylistPosition? {
            payload ?: return null
            val root = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
            val key = (root["position_key"] as? JsonPrimitive)?.takeIf { it.isString }
                ?.content?.takeIf { it.isNotBlank() && it.length <= 128 } ?: return null
            val revision = version ?: (root["server_row_version"] as? JsonPrimitive)?.longOrNull
            return revision?.takeIf { it > 0 }?.let { RemotePlaylistPosition(key, it) }
        }
    }
}

internal data class PlaylistOrderConflict(
    val id: String,
    val playlistName: String,
    val trackTitle: String?,
    val localPosition: String,
    val remotePosition: RemotePlaylistPosition,
    val localIndex: Int,
    val serverIndex: Int,
    val localNextId: String?,
    val localNextTitle: String?,
    val serverNextId: String?,
    val serverNextTitle: String?,
)

internal enum class PlaylistOrderChoice { Local, Server }
