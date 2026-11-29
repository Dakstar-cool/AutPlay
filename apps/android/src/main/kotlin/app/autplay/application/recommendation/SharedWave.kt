package app.autplay.application.recommendation

import java.net.URI
import java.time.Instant

data class SharedWave(
    val id: String,
    val friendAccountId: String,
    val owner: Boolean,
    val active: Boolean,
    val expiresAt: Instant,
)

data class SharedWaveTrack(val recordingId: String, val vault: Boolean)

internal object SharedWaveLink {
    const val API = "/social/wave-shares"
    private const val PUBLIC_PATH = "/api/v1$API/open/"
    private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

    fun isId(value: String): Boolean = uuid.matches(value)

    fun parse(raw: String): String? {
        if (raw.length !in 1..2048) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (uri.rawQuery != null || uri.rawFragment != null || uri.rawUserInfo != null) return null
        val path = uri.rawPath ?: return null
        val id = when (uri.scheme) {
            "autplay" -> if (uri.rawAuthority == "wave-share") path.removePrefix("/") else return null
            "https", "http" -> if (uri.host != null && path.startsWith(PUBLIC_PATH)) {
                path.removePrefix(PUBLIC_PATH)
            } else return null
            else -> return null
        }
        return id.takeIf(::isId)
    }
}
