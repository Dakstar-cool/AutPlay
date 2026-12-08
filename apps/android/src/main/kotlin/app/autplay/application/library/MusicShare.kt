package app.autplay.application.library

import app.autplay.data.network.readCancellable
import java.net.URI
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

private const val SHARE_PATH = "/api/v1/music-shares"
private const val MAX_METADATA_BYTES = 8 * 1024 * 1024 + 256

@ConsistentCopyVisibility
internal data class MusicShareLink private constructor(val web: HttpUrl, val token: String) {
    companion object {
        fun parse(input: String): MusicShareLink? {
            if (input.length !in 1..4096) return null
            val url = if (input.startsWith("autplay://music-share?")) {
                runCatching {
                    val uri = URI(input)
                    val query = requireNotNull(uri.rawQuery)
                    require(uri.rawFragment == null && query.startsWith("url=") && '&' !in query)
                    URLDecoder.decode(query.substringAfter('='), "UTF-8")
                }.getOrNull()
            } else input
            val web = url?.toHttpUrlOrNull() ?: return null
            val token = web.pathSegments.last().canonicalMusicUuid() ?: return null
            if (!web.isHttps || web.username.isNotEmpty() || web.password.isNotEmpty() ||
                web.query != null || web.fragment != null || web.encodedPath != "$SHARE_PATH/$token") return null
            return MusicShareLink(web, token)
        }

        fun fromPublished(baseUrl: String, token: String): MusicShareLink =
            requireNotNull(parse("$baseUrl/music-shares/$token"))
    }
}

internal fun String.canonicalMusicUuid(): String? =
    takeIf { length == 36 && runCatching { UUID.fromString(this).toString() == this }.getOrDefault(false) }

internal data class MusicShareTrack(
    val title: String,
    val artist: String?,
    val durationMs: Long?,
    val disc: Int?,
    val position: String?,
    val recordingId: String?,
)

internal data class MusicShare(
    val single: Boolean,
    val title: String,
    val artist: String?,
    val coverId: String?,
    val discogs: Boolean,
    val tracks: List<MusicShareTrack>,
)

private val musicShareHttp by lazy {
    OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()
}

internal suspend fun MusicShareLink.load(): MusicShare {
    // The link may come from a different Sona. The metadata request carries no Sona session.
    val url = web.newBuilder().addPathSegment("metadata").build()
    return musicShareHttp.newCall(Request.Builder().url(url).get().build()).readCancellable { response ->
        require(response.isSuccessful)
        val body = response.body
        require(body.contentLength() <= MAX_METADATA_BYTES)
        val source = body.source()
        require(!source.request(MAX_METADATA_BYTES + 1L))
        decodeMusicShare(Json.parseToJsonElement(source.readUtf8()).jsonObject, token)
    }
}

internal fun decodeMusicShare(root: JsonObject, token: String): MusicShare {
    fun JsonObject.text(key: String, limit: Int): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?.takeIf { it.isNotBlank() && it.length <= limit && '\u0000' !in it }
    require(root.text("format", 48) == "autplay-music-share-v1" &&
        root.text("token", 36) == token)
    val single = when (root.text("kind", 10)) {
        "SINGLE" -> true
        "ALBUM" -> false
        else -> error("Invalid music share")
    }
    val tracks = root.getValue("tracks").jsonArray
    require(tracks.size in 1..5000 && (!single || tracks.size == 1))
    val edition = root["edition"] as? JsonObject
    val discogs = edition?.text("source", 12) == "discogs"
    val cover = edition?.text("id", 36)?.let { id ->
        when (edition.text("source", 12)) {
            "discogs" -> id.takeIf { it.matches(Regex("[1-9][0-9]{0,15}")) }
            "musicbrainz" -> id.canonicalMusicUuid()
            else -> null
        }
    }
    return MusicShare(single, requireNotNull(root.text("name", 1000)), root.text("artist", 1000), cover, discogs,
        tracks.map { item ->
            val row = item.jsonObject
            MusicShareTrack(
                requireNotNull(row.text("title", 4096)),
                row.text("artist", 4096),
                row["duration_ms"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 },
                row["disc"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..999 },
                row.text("position", 64),
                row.text("recording_id", 36)?.canonicalMusicUuid(),
            )
        })
}
