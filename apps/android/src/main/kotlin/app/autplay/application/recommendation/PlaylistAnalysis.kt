package app.autplay.application.recommendation

import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import app.autplay.BuildConfig
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.PlaylistAnalysisTitle
import app.autplay.data.local.entity.PlaylistEntity
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** M04 is restricted to QA, including the offline cache. Local title matching is independent. */
internal object PlaylistAnalysis {
    val enabled = BuildConfig.DEBUG && BuildConfig.APPLICATION_ID in
        setOf("app.autplay.qa", "app.autplay.qa.musicshare")
    private const val MAX_AGE = 3L * 24 * 60 * 60 * 1000
    private const val MAX_SIZE = 1024
    private val fields = setOf("owner_user_id", "playlist_id", "signature", "expires_ms", "topics")

    data class Scope(val profile: String, val user: String, val key: String)
    private data class RequestPage(val owner: Scope, val lists: Map<String, PlaylistEntity>)

    fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).toHexString()

    suspend fun scope(db: AutPlayDatabase, profile: String, binding: ClientEventBinding?): Scope? {
        if (!enabled || binding == null || binding.serverProfileId.value != profile) return null
        val cursor = db.syncDao().cursor(profile) ?: return null
        if (binding.deviceId.value != cursor.deviceId ||
            (binding.journalEpoch != null && binding.journalEpoch.value != cursor.journalEpoch)) return null
        val lineage = db.journalDao().lineageById(cursor.journalLineageId) ?: return null
        if (lineage.userId != binding.userId.value || lineage.deviceId != cursor.deviceId ||
            lineage.journalEpoch != cursor.journalEpoch) return null
        return Scope(profile, lineage.userId,
            digest(listOf(profile, lineage.userId, cursor.deviceId, cursor.journalEpoch).joinToString("|")))
    }

    private fun expires(data: JsonObject): Long =
        data.getValue("expires_ms").jsonPrimitive.also { require(!it.isString) }.long

    fun topics(list: PlaylistEntity, refs: List<String?>, now: Long, scope: Scope): Map<String, Double> {
        val raw = list.waveAnalysisJson ?: return emptyMap()
        if (list.serverProfileId != scope.profile || list.serverPlaylistId == null ||
            list.playlistType != "MANUAL" || list.deletedAtMs != null ||
            refs.isEmpty() || null in refs || raw.length > MAX_SIZE) return emptyMap()
        return runCatching {
            val data = Json.parseToJsonElement(raw).jsonObject
            if (data["local_scope"] != JsonPrimitive(scope.key) ||
                data["owner_user_id"] != JsonPrimitive(scope.user) ||
                data["playlist_id"] != JsonPrimitive(list.serverPlaylistId)) return emptyMap()
            val until = expires(data)
            if (until <= now || until > now + MAX_AGE) return emptyMap()
            val signature = digest(list.name + "\n" + refs.filterNotNull().toSortedSet().joinToString("\n"))
            if (data["signature"] != JsonPrimitive(signature)) return emptyMap()
            val votes = data.getValue("topics").jsonObject
            require(votes.size <= 3)
            votes.mapValues { (id, value) ->
                require(id in PlaylistThemes.neighbors && PlaylistThemes.supported(id))
                require(!value.jsonPrimitive.isString)
                value.jsonPrimitive.double.also { require(it > 0 && it <= .85) }
            }
        }.getOrDefault(emptyMap())
    }

    fun snapshot(
        list: PlaylistEntity, refs: List<String?>, now: Long, scope: Scope, response: JsonObject,
    ): String? {
        val item = response[list.serverPlaylistId ?: return null] as? JsonObject ?: return null
        val raw = JsonObject(item.filterKeys(fields::contains) + ("local_scope" to JsonPrimitive(scope.key))).toString()
        return raw.takeIf { topics(list.copy(waveAnalysisJson = it), refs, now, scope).isNotEmpty() }
    }

    fun weights(
        index: PlaylistThemes.Index, list: PlaylistEntity, refs: List<String?>, now: Long, scope: Scope?,
    ): Map<String, Double> = matches(index, list, refs, now, scope).weights

    fun matches(
        index: PlaylistThemes.Index, list: PlaylistEntity, refs: List<String?>, now: Long, scope: Scope?,
    ): PlaylistThemes.Matches {
        if (list.deletedAtMs != null || list.playlistType != "MANUAL") return PlaylistThemes.Matches(emptyMap(), emptySet())
        val inferred = scope?.let { topics(list, refs, now, it) }.orEmpty()
        // A server snapshot does not confer permission to parse an imported name locally.
        return index.matches(if (list.ownerNamed) list.name else "", inferred)
    }

    fun titles(db: AutPlayDatabase, profile: String) = db.playlistDao().observeAnalysisTitles(profile)
        .distinctUntilChanged()

    /** Expire visible cards even if the device stays offline and Room sees no other writes. */
    suspend fun expire(db: AutPlayDatabase, profile: String) = withContext(Dispatchers.IO) {
        if (!enabled) return@withContext
        val dao = db.playlistDao()
        dao.observeAnalysisCache(profile).distinctUntilChanged().collectLatest { rows ->
            val now = System.currentTimeMillis()
            val byExpiry = rows.groupBy { raw ->
                runCatching {
                    require(raw.length <= MAX_SIZE)
                    expires(Json.parseToJsonElement(raw).jsonObject).takeIf { it <= now + MAX_AGE }
                }.getOrNull() ?: now
            }
            for ((until, snapshots) in byExpiry.toSortedMap()) {
                delay(until.coerceAtLeast(0L) - System.currentTimeMillis())
                // Compare exact snapshots so a refresh that won the race is never erased.
                for (page in snapshots.chunked(100)) dao.discardAnalysis(profile, page)
            }
        }
    }

    suspend fun refresh(
        db: AutPlayDatabase, binding: ClientEventBinding, titles: List<PlaylistAnalysisTitle>,
        fetch: suspend (JsonObject, Boolean) -> JsonObject,
    ) = withContext(Dispatchers.IO) {
        val profile = binding.serverProfileId.value
        val dao = db.playlistDao()
        // A synchronized title may be an import. Only look up an existing confirmation.
        val groups = titles.filter { it.profile == profile }.groupBy { it.ownerNamed }
        for ((named, rows) in groups) for (page in rows.chunked(100)) {
            val request: RequestPage? = db.withReadTransaction {
                val confirmed = scope(db, profile, binding) ?: return@withReadTransaction null
                val lists = dao.analysisLists(profile, page.map { it.serverId })
                RequestPage(confirmed, lists.associateBy { requireNotNull(it.serverPlaylistId) })
            }
            val (owner, current) = request ?: return@withContext
            val proof = buildJsonObject {
                for ((id, title) in page) {
                    val list = current[id] ?: continue
                    if (list.name == title && list.ownerNamed == named) put(id, digest(title))
                }
            }
            if (proof.isEmpty()) continue
            val response = fetch(proof, !named)
            db.withWriteTransaction {
                if (scope(db, profile, binding) != owner) return@withWriteTransaction
                val lists = dao.analysisLists(profile, proof.keys.toList())
                val ids = lists.filter { it.serverPlaylistId?.let(response::containsKey) == true }
                    .map { it.localPlaylistId }
                val refs = if (ids.isEmpty()) emptyMap() else dao.serverMembers(profile, ids)
                    .groupBy({ it.playlistId }, { it.serverRef })
                val now = System.currentTimeMillis()
                for (list in lists) {
                    val id = list.serverPlaylistId ?: continue
                    val before = current[id] ?: continue
                    if (list.ownerNamed != named || list.name != before.name ||
                        list.localPlaylistId != before.localPlaylistId) continue
                    val snapshot = snapshot(list, refs[list.localPlaylistId].orEmpty(), now, owner, response)
                    dao.saveAnalysis(profile, id, list.name, snapshot)
                }
            }
        }
    }
}
