package app.autplay.application.portableaccount

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Version 1 intentionally carries neither timestamps nor local artist/track identifiers. */
internal data class ArtistExclusionRule(val artistId: String, val counter: Long, val excluded: Boolean) {
    init {
        require(artistId.startsWith("mb:") && counter in 1..MAX_COUNTER) { "ACCOUNT_DATA_INVALID" }
        val id = artistId.removePrefix("mb:")
        require(UUID.fromString(id).toString() == id && id != UUID(0, 0).toString()) { "ACCOUNT_DATA_INVALID" }
    }

    fun recordId(account: String) = portableUuidV5(account, "artist-exclusion:$artistId")

    fun merge(other: ArtistExclusionRule): ArtistExclusionRule {
        require(artistId == other.artistId) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
        return if (other.counter > counter || other.counter == counter && other.excluded) other else this
    }

    fun document() = buildJsonObject {
        put("version", 1)
        put("artist_id", artistId)
        put("counter", counter)
        put("excluded", excluded)
    }

    companion object {
        const val MAX_COUNTER = 9_007_199_254_740_991L

        fun decode(document: JsonObject): ArtistExclusionRule {
            fun primitive(key: String) = document[key] as? JsonPrimitive
            val rule = ArtistExclusionRule(
                primitive("artist_id")?.content ?: invalid(),
                primitive("counter")?.longOrNull ?: invalid(),
                primitive("excluded")?.booleanOrNull ?: invalid(),
            )
            // Equality also rejects quoted numbers/booleans, extra keys and unknown versions.
            require(rule.document() == document) { "ACCOUNT_DATA_INVALID" }
            return rule
        }

        private fun invalid(): Nothing = throw IllegalArgumentException("ACCOUNT_DATA_INVALID")
    }
}

/** RFC 4122 UUIDv5, with a different name namespace for each portable record type. */
internal fun portableUuidV5(account: String, name: String): String {
    val namespace = UUID.fromString(account)
    val bytes = ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array()
    val digest = MessageDigest.getInstance("SHA-1").digest(bytes + name.toByteArray(Charsets.UTF_8))
    digest[6] = ((digest[6].toInt() and 15) or 80).toByte()
    digest[8] = ((digest[8].toInt() and 63) or 128).toByte()
    val buffer = ByteBuffer.wrap(digest)
    return UUID(buffer.long, buffer.long).toString()
}
