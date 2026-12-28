package app.autplay.application.portableaccount

import app.autplay.data.local.PortableLocalListeningRow
import app.autplay.application.recommendation.WaveActivitySignal
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Only descriptive metadata crosses servers; arbitrary Journal payloads never enter this codec. */
data class PortableDataRecord(val recordId: String, val kind: String, val document: JsonObject) {
    override fun toString(): String = "PortableDataRecord(kind=$kind, metadata=<redacted>)"
    fun wire(): JsonObject = buildJsonObject {
        put("record_id", recordId); put("kind", kind); put("document", document)
    }
}

object PortableAccountDataCodec {
    const val PAGE_SIZE: Int = 32
    const val MAX_PAYLOAD_BYTES: Int = 524_288
    const val ZERO_ID: String = "00000000-0000-0000-0000-000000000000"
    const val ARTIST_PREFERENCES_SOURCE: String = "artist_preferences"
    internal const val ARTIST_PREFERENCE: String = "ARTIST_PREFERENCE"
    internal const val MOMENTS_SOURCE = "moments_v1"
    internal const val MOMENT_LIST = "MOMENT_LIST"
    internal const val MOMENT_ENTRY = "MOMENT_ENTRY"
    internal fun isMoment(kind: String): Boolean = kind == MOMENT_LIST || kind == MOMENT_ENTRY
    const val EXCLUSIONS_SOURCE = "artist_exclusions"
    internal const val ARTIST_EXCLUSION = "ARTIST_EXCLUSION"
    val sources: List<String> = listOf("records", "history", "preferences", "playlists", "playlist_entries", "tastes")
    // These sources have independent cursors and can be absent on older servers.
    internal fun accepts(source: String, kind: String): Boolean = when (source) {
        MOMENTS_SOURCE -> isMoment(kind)
        EXCLUSIONS_SOURCE -> kind == ARTIST_EXCLUSION
        ARTIST_PREFERENCES_SOURCE -> kind == ARTIST_PREFERENCE
        else -> source in sources && !isMoment(kind) && kind != ARTIST_EXCLUSION && kind != ARTIST_PREFERENCE
    }

    private val common = setOf("version", "updated_at_ms")

    fun uuid(value: String): String {
        require(UUID.fromString(value).toString() == value) { "ACCOUNT_DATA_INVALID" }
        return value
    }

    fun decode(value: JsonObject): PortableDataRecord {
        require(value.keys == setOf("record_id", "kind", "document")) { "ACCOUNT_DATA_INVALID" }
        val id = uuid(text(value, "record_id", 36))
        val kind = text(value, "kind", 40)
        val d = value["document"] as? JsonObject ?: invalid()
        require(canonicalAccountRequest(d).size <= 16_384) { "ACCOUNT_DATA_INVALID" }
        integer(d, "version", 1, 1)
        if (kind == ARTIST_EXCLUSION) {
            ArtistExclusionRule.decode(d)
            return PortableDataRecord(id, kind, d)
        }
        integer(d, "updated_at_ms", 0, 8_640_000_000_000_000)
        val keys = when (kind) {
            "LISTENING" -> {
                val aliases = (d["event_ids"] as? JsonArray)?.map { uuid(it.jsonPrimitive.content) } ?: invalid()
                require(aliases.size in 1..32 && aliases.distinct().size == aliases.size && id in aliases) { "ACCOUNT_DATA_INVALID" }
                track(d); metadata(d)
                val genres = d["genres"] as? JsonArray ?: invalid()
                require(genres.size <= 12) { "ACCOUNT_DATA_INVALID" }
                genres.forEach { checkedText(it, 100, false) }
                integer(d, "started_at_ms", 0, 8_640_000_000_000_000)
                integer(d, "played_ms", 0, 604_800_000)
                if (d["duration_ms"] != JsonNull) integer(d, "duration_ms", 1, 604_800_000)
                flag(d, "excluded_from_taste")
                require(Regex("[A-Z][A-Z0-9_]{0,99}").matches(text(d, "event_origin", 100))) { "ACCOUNT_DATA_INVALID" }
                require(Regex("[A-Z][A-Z0-9_]{0,49}").matches(text(d, "context", 50))) { "ACCOUNT_DATA_INVALID" }
                val fields = setOf("event_ids", "track_key", "title", "artist", "genres", "started_at_ms", "played_ms", "duration_ms", "excluded_from_taste", "event_origin", "context")
                if (WaveActivitySignal.KEY in d) {
                    if (WaveActivitySignal.read(d) == null) invalid()
                    fields + WaveActivitySignal.KEY
                } else fields
            }
            "PREFERENCE" -> {
                track(d); metadata(d); flag(d, "excluded_from_taste")
                val preference = text(d, "preference", 20)
                require(preference in setOf("NEUTRAL", "LIKED", "DISLIKED")) { "ACCOUNT_DATA_INVALID" }
                if (d["rating"] != JsonNull) integer(d, "rating", 1, 5)
                val fields = setOf("track_key", "title", "artist", "preference", "rating", "excluded_from_taste")
                if ("liked_at_ms" in d) {
                    require(preference == "LIKED") { "ACCOUNT_DATA_INVALID" }
                    integer(d, "liked_at_ms", 0, 8_640_000_000_000_000)
                    fields + "liked_at_ms"
                } else fields
            }
            ARTIST_PREFERENCE -> {
                val key = text(d, "artist_key", 2004)
                when {
                    key.startsWith("tag:") -> require(key.removePrefix("tag:").isNotBlank())
                    key.startsWith("mb:") -> uuid(key.removePrefix("mb:"))
                    else -> uuid(key)
                }
                checkedText(d["name"], 2000, true)
                flag(d, "liked")
                val fields = setOf("artist_key", "name", "liked")
                if ("artist_aliases" in d) {
                    require(key.startsWith("mb:"))
                    val aliases = artistAliases(d)
                    require(aliases.size in 1..PAGE_SIZE && aliases.distinct().size == aliases.size)
                    aliases.forEach { alias ->
                        val parts = alias.split('/', limit = 2)
                        require(parts.size == 2 && artistAlias(parts[0], parts[1]) == alias)
                    }
                    fields + "artist_aliases"
                } else fields
            }
            MOMENT_LIST -> {
                require(text(d, "name", 120).isNotBlank())
                require(text(d, "mode", 10) in setOf("SETS", "CONTINUOUS", "INTERVAL"))
                integer(d, "rest_seconds", 1, 3600)
                flag(d, "deleted")
                setOf("name", "mode", "rest_seconds", "deleted")
            }
            MOMENT_ENTRY -> {
                uuid(text(d, "playlist_id", 36))
                track(d)
                checkedText(d["title"], 2000, true)
                val start = integer(d, "start_ms", 0, 3_599_999)
                val end = integer(d, "end_ms", start + 1, 3_600_000)
                app.autplay.playback.MomentClip(text(d, "audio_version", 71), start, end)
                integer(d, "position", 1, 8_640_000_000_000_000)
                flag(d, "deleted")
                setOf("playlist_id", "track_key", "title", "audio_version", "start_ms", "end_ms", "position", "deleted")
            }
            "PLAYLIST" -> {
                text(d, "name", 500); checkedText(d["description"], 2000, true); flag(d, "deleted")
                setOf("name", "description", "deleted")
            }
            "PLAYLIST_ENTRY" -> {
                uuid(text(d, "playlist_id", 36)); track(d); metadata(d); text(d, "position_key", 128); flag(d, "deleted")
                setOf("playlist_id", "track_key", "title", "artist", "position_key", "deleted")
            }
            "TASTE" -> {
                track(d)
                require(text(d, "interaction", 20) in setOf("LIKE", "DISLIKE", "SKIP", "COMPLETE", "EXCLUDE")) { "ACCOUNT_DATA_INVALID" }
                integer(d, "weight", -1000, 1000)
                setOf("track_key", "interaction", "weight")
            }
            else -> invalid()
        }
        require(d.keys == keys + common) { "ACCOUNT_DATA_INVALID" }
        val normalized = if (kind == "LISTENING") JsonObject(d + mapOf(
            "event_ids" to JsonArray(d["event_ids"]!!.jsonArray.sortedBy { it.jsonPrimitive.content }),
            "genres" to JsonArray(d["genres"]!!.jsonArray.distinct().sortedWith { a, b -> compareUnicodeText(a.jsonPrimitive.content, b.jsonPrimitive.content) }),
        )) else if (kind == ARTIST_PREFERENCE && "artist_aliases" in d) {
            JsonObject(d + ("artist_aliases" to JsonArray(artistAliases(d).sorted().map(::JsonPrimitive))))
        } else d
        return PortableDataRecord(id, kind, normalized)
    }

    fun listening(row: PortableLocalListeningRow): PortableDataRecord {
        val aliases = listOfNotNull(uuid(row.eventId), row.materializedEventId?.let(::uuid)).distinct().sorted()
        val fields = row.metadata?.let { runCatching { Json.parseToJsonElement(it).jsonObject["fields"] as? JsonObject }.getOrNull() }
        val genres = (fields?.get("genres") as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull?.takeIf { g -> g.isNotBlank() && g.codePointCount(0, g.length) <= 100 && g.none { c -> c.code < 32 } }
        }.distinct().sortedWith(::compareUnicodeText).take(12)
        return checked(aliases.first(), "LISTENING", buildJsonObject {
            put("version", 1); put("updated_at_ms", row.updatedAtMs); put("event_ids", JsonArray(aliases.map(::JsonPrimitive)))
            put("track_key", row.trackKey); putNullable("title", safeDescription(row.title, 2000)); putNullable("artist", safeDescription(row.artist, 2000))
            put("genres", JsonArray(genres.map(::JsonPrimitive))); put("started_at_ms", row.startedAtMs); put("played_ms", row.playedMs)
            put("duration_ms", row.durationMs?.let(::JsonPrimitive) ?: JsonNull); put("excluded_from_taste", row.excluded)
            put("event_origin", row.origin); put("context", row.context)
            WaveActivitySignal.fromLocal(row.origin, row.excluded, row.waveActivityId, row.waveSessionId,
                row.waveMetadataRevision, row.waveEndReason)?.let { put(WaveActivitySignal.KEY, it.wire()) }
        })
    }

    fun checked(id: String, kind: String, document: JsonObject): PortableDataRecord = decode(PortableDataRecord(id, kind, document).wire())
    fun canonical(document: JsonObject): String = canonicalAccountRequest(document).toString(Charsets.UTF_8)
    fun hash(document: JsonObject): String = MessageDigest.getInstance("SHA-256").digest(canonicalAccountRequest(document))
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    internal fun artistAlias(profileId: String?, artistId: String?): String? =
        runCatching { "${uuid(requireNotNull(profileId))}/${uuid(requireNotNull(artistId))}" }.getOrNull()

    internal fun artistAliases(document: JsonObject): List<String> =
        document["artist_aliases"]?.jsonArray?.map { checkedText(it, 73, false); it.jsonPrimitive.content }.orEmpty()

    internal fun withArtistAliases(record: PortableDataRecord, aliases: List<String>): PortableDataRecord =
        if (aliases.isEmpty()) record else record.copy(document = JsonObject(record.document +
            ("artist_aliases" to JsonArray(aliases.distinct().sorted().take(PAGE_SIZE).map(::JsonPrimitive)))))

    /** Same LWW ordering as the server, with deterministic identity alias unions. */
    fun merge(old: PortableDataRecord, incoming: PortableDataRecord): PortableDataRecord {
        require(old.kind == incoming.kind) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
        if (old.kind == ARTIST_EXCLUSION) {
            require(old.recordId == incoming.recordId) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
            val first = ArtistExclusionRule.decode(old.document)
            val second = ArtistExclusionRule.decode(incoming.document)
            return if (first.merge(second) == second) incoming else old
        }
        if (old.kind != "LISTENING") {
            val first = old.document["updated_at_ms"]!!.jsonPrimitive.long
            val second = incoming.document["updated_at_ms"]!!.jsonPrimitive.long
            fun stateHash(record: PortableDataRecord): String =
                if (record.kind == ARTIST_PREFERENCE) hash(JsonObject(record.document - "artist_aliases")) else hash(record.document)
            val winner = if (second > first || second == first && stateHash(incoming) > stateHash(old)) incoming else old
            // A legacy client can edit a taste setting without knowing when the track was liked.
            if (winner.kind == "PREFERENCE" && winner.document["preference"] == JsonPrimitive("LIKED") &&
                "liked_at_ms" !in winner.document) {
                val date = old.document["liked_at_ms"] ?: incoming.document["liked_at_ms"] ?: return winner
                return winner.copy(document = JsonObject(winner.document + ("liked_at_ms" to date)))
            }
            return if (old.kind == ARTIST_PREFERENCE) {
                withArtistAliases(winner, artistAliases(old.document) + artistAliases(incoming.document))
            } else winner
        }
        require(old.document["played_ms"] == incoming.document["played_ms"]) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
        val aliases = (old.document["event_ids"]!!.jsonArray + incoming.document["event_ids"]!!.jsonArray).map { it.jsonPrimitive.content }.distinct().sorted()
        require(aliases.size <= 32) { "ACCOUNT_DATA_LIMIT_REACHED" }
        val result = old.document.toMutableMap()
        result["event_ids"] = JsonArray(aliases.map(::JsonPrimitive))
        result["started_at_ms"] = JsonPrimitive(minOf(old.document["started_at_ms"]!!.jsonPrimitive.long, incoming.document["started_at_ms"]!!.jsonPrimitive.long))
        result["updated_at_ms"] = JsonPrimitive(maxOf(old.document["updated_at_ms"]!!.jsonPrimitive.long, incoming.document["updated_at_ms"]!!.jsonPrimitive.long))
        result["genres"] = JsonArray((old.document["genres"]!!.jsonArray + incoming.document["genres"]!!.jsonArray).map { it.jsonPrimitive.content }
            .distinct().sortedWith(::compareUnicodeText).take(12).map(::JsonPrimitive))
        result["track_key"] = JsonPrimitive(minOf(old.document["track_key"]!!.jsonPrimitive.content, incoming.document["track_key"]!!.jsonPrimitive.content))
        result["excluded_from_taste"] = JsonPrimitive(old.document["excluded_from_taste"]!!.jsonPrimitive.boolean || incoming.document["excluded_from_taste"]!!.jsonPrimitive.boolean)
        val waveKey = WaveActivitySignal.KEY
        if (result["excluded_from_taste"] == JsonPrimitive(true)) {
            result.remove(waveKey)
        } else {
            val waves = listOfNotNull(old.document[waveKey], incoming.document[waveKey]).distinct()
            require(waves.size <= 1) { "ACCOUNT_RECORD_IDENTITY_CONFLICT" }
            waves.singleOrNull()?.let { wave ->
                require(listOf(old, incoming).all { it.document.getValue("event_origin").jsonPrimitive.content in setOf("WAVE", "RECOMMENDED") }) {
                    "ACCOUNT_RECORD_IDENTITY_CONFLICT"
                }
                result[waveKey] = wave
            }
        }
        listOf("event_origin", "context").forEach { name ->
            result[name] = JsonPrimitive(minOf(old.document[name]!!.jsonPrimitive.content, incoming.document[name]!!.jsonPrimitive.content))
        }
        listOf("title", "artist", "duration_ms").forEach { name ->
            result[name] = listOf(old.document[name]!!, incoming.document[name]!!).filter { it != JsonNull }
                .minWithOrNull { a, b -> if (name == "duration_ms") a.jsonPrimitive.long.compareTo(b.jsonPrimitive.long)
                    else compareUnicodeText(a.jsonPrimitive.content, b.jsonPrimitive.content) } ?: JsonNull
        }
        return checked(aliases.first(), "LISTENING", JsonObject(result))
    }

    fun safeDescription(value: String?, maximum: Int): String? = value?.filter { it.code >= 32 }?.let {
        if (it.codePointCount(0, it.length) > maximum) it.substring(0, it.offsetByCodePoints(0, maximum)) else it
    }?.takeIf { it.isNotBlank() }

    /** Python compares Unicode code points; unsigned UTF-8 comparison matches it, including emoji. */
    private fun compareUnicodeText(first: String, second: String): Int {
        val a = first.toByteArray(Charsets.UTF_8); val b = second.toByteArray(Charsets.UTF_8)
        for (index in 0 until minOf(a.size, b.size)) {
            val difference = (a[index].toInt() and 255) - (b[index].toInt() and 255)
            if (difference != 0) return difference
        }
        return a.size.compareTo(b.size)
    }
    private fun track(d: JsonObject) { uuid(text(d, "track_key", 36)) }
    private fun metadata(d: JsonObject) { checkedText(d["title"], 2000, true); checkedText(d["artist"], 2000, true) }
    private fun text(d: JsonObject, key: String, maximum: Int): String = checkedText(d[key], maximum, false)!!
    private fun checkedText(value: JsonElement?, maximum: Int, nullable: Boolean): String? {
        if (nullable && value == JsonNull) return null
        val primitive = value as? JsonPrimitive ?: invalid()
        require(primitive.isString && primitive.content.codePointCount(0, primitive.content.length) in 1..maximum && primitive.content.none { it.code < 32 }) { "ACCOUNT_DATA_INVALID" }
        return primitive.content
    }
    private fun integer(d: JsonObject, key: String, min: Long, max: Long): Long {
        val p = d[key] as? JsonPrimitive ?: invalid()
        require(!p.isString) { "ACCOUNT_DATA_INVALID" }
        val value = p.longOrNull ?: invalid()
        require(value in min..max) { "ACCOUNT_DATA_INVALID" }; return value
    }
    private fun flag(d: JsonObject, key: String) {
        val value = d[key] as? JsonPrimitive
        require(value != null && !value.isString && value.booleanOrNull != null) { "ACCOUNT_DATA_INVALID" }
    }
    private fun invalid(): Nothing = throw IllegalArgumentException("ACCOUNT_DATA_INVALID")
}

internal fun JsonObjectBuilder.putNullable(key: String, value: String?) { put(key, value?.let(::JsonPrimitive) ?: JsonNull) }
