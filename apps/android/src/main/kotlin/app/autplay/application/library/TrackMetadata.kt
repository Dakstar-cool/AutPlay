package app.autplay.application.library

import app.autplay.application.artist.TrackNames
import app.autplay.application.artist.isPlaceholderArtist
import app.autplay.application.artist.trackNames
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.TrackMetadataEntity
import java.util.Locale
import kotlinx.serialization.json.*

data class TrackMetadata(val revision: Long, val state: String, val fields: JsonObject,
    val provenance: JsonObject, val candidates: List<JsonObject>, val artworkSha256: String?, val payload: JsonObject) {
    /** Explicit null stays empty; absence falls back to the original file description. */
    fun text(name: String, fallback: String? = null): String? = if (fields.containsKey(name))
        (fields[name] as? JsonPrimitive)?.contentOrNull else fallback

    fun genres(): List<String> = fields.tags("genres")
    fun moods(): List<String> = fields.tags("moods")

    companion object {
        fun decode(root: JsonObject): TrackMetadata {
            require(root.toString().toByteArray().size <= 140_000)
            val revision = root["revision"]?.jsonPrimitive?.longOrNull ?: error("METADATA_INVALID")
            require(revision >= 0)
            val state = root["state"]?.jsonPrimitive?.content ?: error("METADATA_INVALID")
            require(state in setOf("MISSING", "LOCAL", "QUEUED", "READY", "REVIEW", "NOT_FOUND", "RETRY", "FAILED"))
            val fields = root["fields"] as? JsonObject ?: JsonObject(emptyMap())
            require(fields.size <= 24)
            fields.values.forEach { require(it.toString().length <= 2000) }
            val sources = root["provenance"] as? JsonObject ?: JsonObject(emptyMap())
            val candidates = (root["candidates"] as? JsonArray).orEmpty().map { it.jsonObject }
            require(candidates.size <= 5)
            val sha = (root["artwork_sha256"] as? JsonPrimitive)?.contentOrNull
            require(sha == null || sha.matches(Regex("[a-f0-9]{64}")))
            return TrackMetadata(revision, state, fields, sources, candidates, sha, root)
        }
    }
}

private fun JsonObject.tags(key: String): List<String> {
    val values = this[key] as? JsonArray ?: return emptyList()
    if (values.size > 12) return emptyList()
    return values.mapNotNull { value ->
        (value as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf {
            it.length in 1..100 && it.none { character -> character.code < 32 }
        }
    }.distinctBy { it.lowercase(Locale.ROOT) }
}

internal fun TrackMetadataEntity.decoded(): TrackMetadata = TrackMetadata.decode(Json.parseToJsonElement(payloadJson).jsonObject)

private fun JsonObject?.isSourceLabel(ignoreNormalizationVersion: Boolean = false): Boolean =
    this?.get("source")?.jsonPrimitive?.contentOrNull in setOf("EMBEDDED", "SOURCE_NATIVE", "FILENAME", "SOURCE_LABEL") &&
        this?.get("locked")?.jsonPrimitive?.booleanOrNull != true &&
        (ignoreNormalizationVersion || this?.get("normalization_version")?.jsonPrimitive?.contentOrNull != "display-v9")

internal fun TrackMetadata.protectsTags(key: String): Boolean {
    val proof = provenance[key] as? JsonObject ?: return false
    return (proof["source"] as? JsonPrimitive)?.contentOrNull == "USER" ||
        (proof["locked"] as? JsonPrimitive)?.booleanOrNull == true
}

internal fun TrackMetadata?.allowsRawArtistAlias(): Boolean {
    val proof = this?.provenance?.get("artist") as? JsonObject
    return proof?.get("locked")?.jsonPrimitive?.booleanOrNull != true &&
        proof?.get("source")?.jsonPrimitive?.contentOrNull != "USER"
}

internal fun TrackMetadata?.names(rawTitle: String?, rawArtist: String?, displayOnly: Boolean = true): TrackNames {
    val hasTitle = this?.fields?.containsKey("title") == true
    val hasArtist = this?.fields?.containsKey("artist") == true
    val artist = if (hasArtist) this.text("artist") else rawArtist
    val placeholderCredit = isPlaceholderArtist(artist)
    val titleProof = this?.provenance?.get("title") as? JsonObject
    val cleanTitle = titleProof.isSourceLabel(placeholderCredit)
    return trackNames(rawTitle, artist, this?.text("title"), hasTitle, hasArtist,
        cleanTitle,
        (this?.provenance?.get("artist") as? JsonObject).isSourceLabel(placeholderCredit),
        projectedSourceTitle = !cleanTitle && titleProof.isSourceLabel(ignoreNormalizationVersion = true),
        displayOnly = displayOnly)
}

/** The caller owns the Room transaction, including the FTS refresh. */
internal suspend fun AutPlayDatabase.projectMetadata(profile: String, track: String, root: JsonObject): Boolean {
    val parsed = runCatching { TrackMetadata.decode(root) }.getOrNull() ?: return false
    val ref = libraryDao().trackRef(track) ?: return false
    if (ref.serverProfileId != profile) return false
    val previous = trackMetadataDao().get(profile, track)
    if (previous != null && previous.revision > parsed.revision && parsed.state != "LOCAL") return true
    val prior = previous?.decoded()
    val olderLocalFields = prior?.fields.orEmpty().filterKeys { field ->
        (prior?.provenance?.get(field) as? JsonObject)?.get("source_id")?.jsonPrimitive?.contentOrNull == "local-file"
    }
    val localFields = if (parsed.state == "LOCAL") parsed.fields else
        (prior?.payload?.get("local_fields") as? JsonObject) ?: JsonObject(olderLocalFields)
    val localSources = if (parsed.state == "LOCAL") parsed.provenance else
        (prior?.payload?.get("local_provenance") as? JsonObject) ?: JsonObject(prior?.provenance.orEmpty().filterKeys { it in olderLocalFields })
    val server = if (parsed.state == "LOCAL" && prior != null && prior.revision > 0) prior else parsed
    val selectedEdition = server.provenance.values.any { value ->
        val evidence = value as? JsonObject
        evidence?.get("source")?.jsonPrimitive?.contentOrNull == "MUSICBRAINZ" && evidence["locked"]?.jsonPrimitive?.booleanOrNull == true
    }
    val serverFields = server.fields.filterKeys { key ->
        (server.provenance[key] as? JsonObject)?.get("source_id")?.jsonPrimitive?.contentOrNull != "local-file"
    }.toMutableMap()
    val moodProof = server.provenance["moods"] as? JsonObject
    val protectedMoods = server.protectsTags("moods")
    // Keep an explicit clear and its proof across local file re-reads, independently for each axis.
    if (protectedMoods && "moods" !in serverFields) serverFields["moods"] = JsonNull
    if (server.protectsTags("genres") && "genres" !in serverFields) serverFields["genres"] = JsonNull
    // Sona marks only inferred values. A local re-read can restore this revision's estimate
    // from beneath a file tag. Never carry the estimate over to another server revision.
    val inferredMoods = (server.payload["audio_moods_v1"] as? JsonArray)?.takeIf {
        !protectedMoods && it.isNotEmpty() && (it == serverFields["moods"] ||
            (server !== parsed && "moods" !in serverFields))
    }
    if (inferredMoods != null) serverFields["moods"] = inferredMoods
    val serverProofs = server.provenance.filterKeys { it in serverFields }.toMutableMap()
    if (parsed.state == "LOCAL" && server !== parsed) {
        // Restoring an estimate also drops the previous file's source, even for equal labels.
        // A current file tag adds its own proof below when it wins.
        if (inferredMoods != null && moodProof?.get("source_id")?.jsonPrimitive?.contentOrNull == "local-file") {
            serverProofs.remove("moods")
        }
        (server.payload["server_name_fields"] as? JsonObject)?.let(serverFields::putAll)
        (server.payload["server_name_provenance"] as? JsonObject)?.let(serverProofs::putAll)
    }
    val nameKeys = setOf("title", "artist")
    val chosenLocal = localFields.filterKeys { key ->
        if (key == "moods") return@filterKeys (inferredMoods != null || key !in serverFields) &&
            localFields.tags(key).isNotEmpty()
        if (key !in nameKeys) return@filterKeys key !in serverFields && (!selectedEdition || key == "composer")
        val proof = serverProofs[key] as? JsonObject
        key !in serverFields || (serverFields[key] != JsonNull &&
            proof?.get("source")?.jsonPrimitive?.contentOrNull in setOf("FILENAME", "SOURCE_LABEL", "SOURCE_NATIVE") &&
            proof?.get("locked")?.jsonPrimitive?.booleanOrNull != true)
    }
    val provenance = JsonObject(serverProofs + localSources.filterKeys { it in chosenLocal })
    val selected = serverFields + chosenLocal
    val effectiveArtist = if (selected.containsKey("artist")) (selected["artist"] as? JsonPrimitive)?.contentOrNull else ref.rawArtist
    val cleanTitle = (provenance["title"] as? JsonObject).isSourceLabel()
    val cleanArtist = (provenance["artist"] as? JsonObject).isSourceLabel()
    val names = trackNames(ref.rawTitle, effectiveArtist, (selected["title"] as? JsonPrimitive)?.contentOrNull,
        "title" in selected, "artist" in selected, cleanTitle, cleanArtist)
    val fields = JsonObject(selected.toMutableMap().apply {
        if (cleanTitle && selected["title"] != JsonNull) put("title", JsonPrimitive(names.title))
        if ((cleanArtist && selected["artist"] != JsonNull) ||
            ("artist" !in selected && cleanTitle && names.artist != effectiveArtist)) put("artist", JsonPrimitive(names.artist))
    })
    val localArt = if (parsed.state == "LOCAL") parsed.payload["artwork_sha256"] else prior?.payload?.get("local_artwork_sha256")
        ?: if (prior?.state == "LOCAL") prior.payload["artwork_sha256"] else null
    val priorLocalArt = (prior?.payload?.get("local_artwork_sha256") as? JsonPrimitive)?.contentOrNull
    val serverArt = server.artworkSha256?.takeUnless {
        it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 || (parsed.state == "LOCAL" && (server.state == "LOCAL" || it == priorLocalArt))
    }
    val localSha = (localArt as? JsonPrimitive)?.contentOrNull?.takeUnless { selectedEdition || it == MUZMO_PLACEHOLDER_ARTWORK_SHA256 }
    val catalogFallback = ((server.payload["artwork_source"] as? JsonObject)?.get("source") as? JsonPrimitive)?.contentOrNull == "PUBLIC_CATALOG"
    val art = if (catalogFallback) localSha ?: serverArt else serverArt ?: localSha
    val effective = JsonObject(server.payload + mapOf("fields" to fields, "provenance" to provenance,
        "server_name_fields" to JsonObject(serverFields.filterKeys { it in nameKeys }),
        "server_name_provenance" to JsonObject(serverProofs.filterKeys { it in nameKeys }),
        "local_fields" to localFields, "local_provenance" to localSources,
        "local_reader_version" to (if (parsed.state == "LOCAL") parsed.payload["local_reader_version"] ?: JsonNull else prior?.payload?.get("local_reader_version") ?: JsonNull),
        "artwork_sha256" to (art?.let(::JsonPrimitive) ?: JsonNull)) +
        (localArt?.let { mapOf("local_artwork_sha256" to it) } ?: emptyMap()))
    trackMetadataDao().upsert(TrackMetadataEntity(profile, track, server.revision, effective.toString(),
        art, System.currentTimeMillis()))
    return true
}

internal const val MUZMO_PLACEHOLDER_ARTWORK_SHA256 = "a542514cfea99bb5179e1bef8f02792648ac4e3d77e8cf9e082dc24b2ca0ed00"
