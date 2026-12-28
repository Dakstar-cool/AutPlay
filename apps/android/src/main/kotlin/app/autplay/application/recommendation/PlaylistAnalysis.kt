package app.autplay.application.recommendation

import androidx.room3.withWriteTransaction
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.PlaylistEntity
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** A server vote is valid only for the title and set of tracks analyzed that night. */
internal object PlaylistAnalysis {
    private const val MAX_AGE = 3L * 24 * 60 * 60 * 1000

    fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).toHexString()

    fun topics(list: PlaylistEntity, refs: List<String?>, now: Long): Map<String, Double> {
        val raw = list.waveAnalysisJson ?: return emptyMap()
        if (!list.ownerNamed || list.serverPlaylistId == null || refs.isEmpty() || null in refs ||
            raw.length > 1024) return emptyMap()
        return runCatching {
            val data = Json.parseToJsonElement(raw).jsonObject
            val expires = data.getValue("expires_ms").jsonPrimitive.long
            if (expires <= now || expires > now + MAX_AGE) return emptyMap()
            val signature = digest(list.name + "\n" + refs.filterNotNull().toSortedSet().joinToString("\n"))
            if (signature != data.getValue("signature").jsonPrimitive.content) return emptyMap()
            val votes = data.getValue("topics").jsonObject
            require(votes.size <= 3)
            votes.mapValues { (id, value) ->
                require(id in PlaylistThemes.neighbors && PlaylistThemes.supported(id))
                value.jsonPrimitive.double.also { require(it > 0 && it <= .85) }
            }
        }.getOrDefault(emptyMap())
    }

    fun titles(db: AutPlayDatabase, profile: String) = db.playlistDao().observeAnalysisTitles(profile)
        .map { rows -> rows.associate { it.serverId to it.title } }.distinctUntilChanged()

    suspend fun refresh(
        db: AutPlayDatabase, profile: String, titles: Map<String, String>,
        fetch: suspend (JsonObject) -> JsonObject,
    ) = withContext(Dispatchers.IO) {
        for (page in titles.entries.chunked(100)) {
            val proof = buildJsonObject { for ((id, title) in page) put(id, digest(title)) }
            val response = fetch(proof)
            db.withWriteTransaction {
                for ((id, title) in page) {
                    val snapshot = (response[id] as? JsonObject)?.toString()?.takeIf { it.length <= 1024 }
                    db.playlistDao().saveAnalysis(profile, id, title, snapshot)
                }
            }
        }
    }
}
